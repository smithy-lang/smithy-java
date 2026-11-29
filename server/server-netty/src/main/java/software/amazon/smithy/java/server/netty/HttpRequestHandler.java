/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.netty;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.ReferenceCountUtil;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.Executor;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.core.ExchangeHandler;

/**
 * Collects each request and its body on the event loop, then runs the pipeline for it on a virtual thread.
 * Requests on one connection are handled one at a time, in order, so responses cannot overtake each other.
 */
final class HttpRequestHandler extends ChannelInboundHandlerAdapter {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(HttpRequestHandler.class);
    private static final int PREALLOCATION_CAP = 64 * 1024;

    private final NettyServer server;
    private final ExchangeHandler handler;
    private final Executor executor;
    private final long maxBodyBytes;

    // Event-loop state.
    private HttpRequest head;
    private byte[] body;
    private int bodyLength;
    private boolean discarding;
    private boolean running;
    private final ArrayDeque<NettyExchange> pending = new ArrayDeque<>(2);

    HttpRequestHandler(NettyServer server, ExchangeHandler handler, Executor executor, ServerConfig config) {
        this.server = server;
        this.handler = handler;
        this.executor = executor;
        this.maxBodyBytes = config.maxRequestBodyBytes();
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        try {
            if (msg instanceof HttpRequest request) {
                if (request.decoderResult().isFailure()) {
                    reject(ctx, HttpResponseStatus.BAD_REQUEST);
                    return;
                }
                long length = HttpUtil.getContentLength(request, -1L);
                if (length > maxBodyBytes) {
                    reject(ctx, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
                    return;
                }
                if (HttpUtil.is100ContinueExpected(request)) {
                    ctx.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE));
                }
                head = request;
                body = new byte[(int) Math.min(Math.max(length, 0), PREALLOCATION_CAP)];
                bodyLength = 0;
            }
            if (msg instanceof HttpContent content) {
                if (head == null || discarding) {
                    return;
                }
                ByteBuf buf = content.content();
                int readable = buf.readableBytes();
                if (readable > 0) {
                    if ((long) bodyLength + readable > maxBodyBytes) {
                        reject(ctx, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
                        return;
                    }
                    if (bodyLength + readable > body.length) {
                        body = Arrays.copyOf(body, Math.max(bodyLength + readable, body.length * 2));
                    }
                    buf.readBytes(body, bodyLength, readable);
                    bodyLength += readable;
                }
                if (content instanceof LastHttpContent) {
                    // The array belongs to the request from here on: it is never reused.
                    var exchange = new NettyExchange(this, ctx, head, body, bodyLength);
                    head = null;
                    body = null;
                    if (running) {
                        pending.add(exchange);
                    } else {
                        running = true;
                        dispatch(exchange);
                    }
                }
            }
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    private void dispatch(NettyExchange exchange) {
        executor.execute(() -> {
            try {
                handler.handle(exchange);
            } catch (Throwable t) {
                LOGGER.error("Request handling failed", t);
            }
            if (!exchange.isCommitted()) {
                exchange.fail();
            }
        });
    }

    /** Called on the event loop when an exchange's response has been written. */
    void exchangeDone(ChannelHandlerContext ctx, boolean keepAlive) {
        if (!keepAlive || server.draining) {
            ctx.close();
            return;
        }
        var next = pending.poll();
        if (next != null) {
            dispatch(next);
        } else {
            running = false;
        }
    }

    boolean draining() {
        return server.draining;
    }

    private void reject(ChannelHandlerContext ctx, HttpResponseStatus status) {
        discarding = true;
        var response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, Unpooled.EMPTY_BUFFER);
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, 0);
        response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
        if (event instanceof IdleStateEvent && !running) {
            ctx.close();
        } else {
            ctx.fireUserEventTriggered(event);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        LOGGER.debug("Connection failed", cause);
        ctx.close();
    }
}
