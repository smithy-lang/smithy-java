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
import io.netty.handler.codec.DecoderResultProvider;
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
 *
 * <p>Requests on one connection are handled one at a time, in order, and every response, including the
 * transport's own rejections, leaves in request order. While a request is being handled the channel stops reading;
 * requests that had already been decoded wait in a small bounded queue.
 */
final class HttpRequestHandler extends ChannelInboundHandlerAdapter {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(HttpRequestHandler.class);
    private static final int PREALLOCATION_CAP = 64 * 1024;
    /** Most complete requests that may wait behind the one being handled. */
    private static final int MAX_PENDING = 16;

    /** A response the transport itself must send, in its turn, before closing the connection. */
    private record Rejection(HttpResponseStatus status) {}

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
    private final ArrayDeque<Object> pending = new ArrayDeque<>(2);
    private long pendingBytes;

    HttpRequestHandler(NettyServer server, ExchangeHandler handler, Executor executor, ServerConfig config) {
        this.server = server;
        this.handler = handler;
        this.executor = executor;
        this.maxBodyBytes = config.maxRequestBodyBytes();
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        try {
            if (discarding) {
                return;
            }
            // Every part of a message can carry a framing failure, not only its head.
            if (msg instanceof DecoderResultProvider decoded && decoded.decoderResult().isFailure()) {
                reject(ctx, HttpResponseStatus.BAD_REQUEST);
                return;
            }
            if (msg instanceof HttpRequest request) {
                long length = HttpUtil.getContentLength(request, -1L);
                if (length > maxBodyBytes) {
                    reject(ctx, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
                    return;
                }
                // An interim response may only be sent when no earlier response is still owed.
                if (HttpUtil.is100ContinueExpected(request) && !running && pending.isEmpty()) {
                    ctx.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE));
                }
                head = request;
                body = new byte[(int) Math.min(Math.max(length, 0), PREALLOCATION_CAP)];
                bodyLength = 0;
            }
            if (msg instanceof HttpContent content) {
                if (head == null) {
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
                    if (!running) {
                        start(ctx, exchange);
                    } else if (pending.size() >= MAX_PENDING || pendingBytes + bodyLength > maxBodyBytes) {
                        // More pipelined requests than the connection may hold in memory.
                        LOGGER.debug("Closing a connection with too many pipelined requests");
                        discarding = true;
                        ctx.close();
                    } else {
                        pendingBytes += bodyLength;
                        pending.add(exchange);
                    }
                }
            }
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    private void start(ChannelHandlerContext ctx, NettyExchange exchange) {
        running = true;
        // Nothing more is read from the socket until this request is done.
        ctx.channel().config().setAutoRead(false);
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

    /** Called on the event loop when an exchange's response has been written or has failed. */
    void exchangeDone(ChannelHandlerContext ctx, boolean keepAlive) {
        if (!keepAlive || server.draining) {
            ctx.close();
            return;
        }
        var next = pending.poll();
        if (next instanceof NettyExchange exchange) {
            pendingBytes -= exchange.contentLength();
            start(ctx, exchange);
        } else if (next instanceof Rejection rejection) {
            writeRejection(ctx, rejection.status());
        } else {
            running = false;
            ctx.channel().config().setAutoRead(true);
        }
    }

    boolean draining() {
        return server.draining;
    }

    /**
     * Refuses the request being read and stops reading. The refusal is sent after the responses to the requests
     * ahead of it, never before them.
     */
    private void reject(ChannelHandlerContext ctx, HttpResponseStatus status) {
        discarding = true;
        head = null;
        body = null;
        if (running || !pending.isEmpty()) {
            pending.add(new Rejection(status));
        } else {
            writeRejection(ctx, status);
        }
    }

    private void writeRejection(ChannelHandlerContext ctx, HttpResponseStatus status) {
        var response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, Unpooled.EMPTY_BUFFER);
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, 0);
        response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
        if (event instanceof IdleStateEvent) {
            // Idle between requests, or a response the peer has stopped reading. A handler that is still working
            // has nothing waiting to be written and is left alone.
            var outbound = ctx.channel().unsafe().outboundBuffer();
            if (!running || (outbound != null && !outbound.isEmpty())) {
                ctx.close();
            }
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
