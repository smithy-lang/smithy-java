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
import io.netty.handler.codec.http.HttpRequestDecoder;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.ReferenceCountUtil;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import software.amazon.smithy.java.http.api.Http1Syntax;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.core.BodyGrowth;
import software.amazon.smithy.java.server.core.ExchangeHandler;
import software.amazon.smithy.java.server.core.ServerExchange;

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

    /**
     * The peer's address as text for the requests' metrics, made when the first request asks and kept for the
     * connection; empty if the channel has none. Requests run one at a time, each on a thread of its own.
     */
    private volatile String remoteAddressText;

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
    /** The length the request being read declared, or -1 if it declared none. */
    private long bodyDeclared;
    private boolean discarding;
    private boolean running;
    private final ArrayDeque<Object> pending = new ArrayDeque<>(2);
    private long pendingBytes;
    private boolean continueOwed;
    private final RequestDecoder decoder;
    private ScheduledFuture<?> headTimer;
    private final long headTimeoutMillis;

    HttpRequestHandler(
            NettyServer server,
            ExchangeHandler handler,
            Executor executor,
            ServerConfig config,
            RequestDecoder decoder
    ) {
        this.decoder = decoder;
        this.server = server;
        this.handler = handler;
        this.executor = executor;
        // Every body is buffered here, so the limit is also what an array can hold.
        this.maxBodyBytes = BodyGrowth.limit(config.maxRequestBodyBytes());
        this.headTimeoutMillis = Math.max(1, config.headerReadTimeout().toMillis());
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
                if (!validTarget(request.uri())) {
                    reject(ctx, HttpResponseStatus.BAD_REQUEST);
                    return;
                }
                cancelHeadTimer();
                // An interim response may only be sent when no earlier response is still owed. Otherwise it is
                // remembered and sent when the responses ahead of it are done.
                if (HttpUtil.is100ContinueExpected(request)) {
                    if (!running && pending.isEmpty()) {
                        sendContinue(ctx);
                    } else {
                        continueOwed = true;
                    }
                }
                head = request;
                // A large declared length is not trusted until the bytes arrive: the first array is small.
                body = new byte[(int) Math.min(Math.max(length, 0), PREALLOCATION_CAP)];
                bodyLength = 0;
                bodyDeclared = length;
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
                        // Sized from what has arrived. A body that says how long it is grows towards that; one
                        // that does not, or that has sent more than it said, doubles.
                        int needed = bodyLength + readable;
                        int target;
                        if (bodyDeclared > needed) {
                            target = BodyGrowth.next(needed, bodyDeclared);
                        } else if (bodyDeclared == needed) {
                            target = needed;
                        } else {
                            target = BodyGrowth.grow(body.length, needed, maxBodyBytes);
                        }
                        body = Arrays.copyOf(body, target);
                    }
                    buf.readBytes(body, bodyLength, readable);
                    bodyLength += readable;
                }
                if (content instanceof LastHttpContent) {
                    // The client sent the body without waiting: no interim response is owed any more.
                    continueOwed = false;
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
            if (continueOwed && head != null) {
                continueOwed = false;
                sendContinue(ctx);
            }
            ctx.channel().config().setAutoRead(true);
            // Bytes of the next head may already be waiting in the decoder.
            armHeadDeadline(ctx);
        }
    }

    private static void sendContinue(ChannelHandlerContext ctx) {
        ctx.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE));
    }

    /**
     * The request target as the built-in engine accepts it: no controls, spaces, non-ASCII or fragment, and an
     * absolute form only with an http or https scheme and a plain authority.
     */
    static boolean validTarget(String uri) {
        int length = uri.length();
        if (length == 0) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            char c = uri.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == '#') {
                return false;
            }
        }
        if (uri.charAt(0) == '/' || uri.equals("*")) {
            return true;
        }
        int authority;
        if (uri.regionMatches(true, 0, "http://", 0, 7)) {
            authority = 7;
        } else if (uri.regionMatches(true, 0, "https://", 0, 8)) {
            authority = 8;
        } else {
            return false;
        }
        int end = authority;
        while (end < length && uri.charAt(end) != '/' && uri.charAt(end) != '?') {
            end++;
        }
        byte[] bytes = uri.substring(authority, end).getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        return Http1Syntax.isValidAuthority(bytes, 0, bytes.length);
    }

    // ---- head deadline

    /**
     * The request decoder, tracking whether it is part-way through a request head. That is the case when it holds
     * bytes it has not decoded, and also when it has consumed bytes (complete header lines, say) without yet
     * producing the request: the count of unread bytes alone would miss the second.
     */
    static final class RequestDecoder extends HttpRequestDecoder {
        private boolean inBody;
        private boolean headConsumed;

        RequestDecoder(int maxInitialLineLength, int maxHeaderSize) {
            super(maxInitialLineLength, maxHeaderSize, 8192);
        }

        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf buffer, List<Object> out)
                throws Exception {
            int before = buffer.readableBytes();
            int produced = out.size();
            super.decode(ctx, buffer, out);
            for (int i = produced; i < out.size(); i++) {
                Object message = out.get(i);
                if (message instanceof HttpRequest) {
                    inBody = true;
                    headConsumed = false;
                }
                if (message instanceof LastHttpContent) {
                    inBody = false;
                }
            }
            if (!inBody && out.size() == produced && buffer.readableBytes() < before) {
                headConsumed = true;
            }
        }

        /** Whether a request head has started to arrive and is not complete. */
        boolean headIncomplete() {
            return !inBody && (headConsumed || actualReadableBytes() > 0);
        }
    }

    /**
     * Starts the head deadline if the decoder is part-way through a request head. Checked whenever a read finishes and whenever reads resume, so a
     * partial head that arrived behind a complete request is timed too. While an earlier request is being
     * handled the channel is not reading, and the client is not charged for that time. A head that arrives whole
     * never starts a timer.
     */
    private void armHeadDeadline(ChannelHandlerContext ctx) {
        if (headTimer != null || running
                || discarding
                || head != null
                || !ctx.channel().isActive()
                || !decoder.headIncomplete()) {
            return;
        }
        headTimer = ctx.executor().schedule(() -> {
            headTimer = null;
            if (head == null && !running && !discarding && decoder.headIncomplete()) {
                LOGGER.debug("Closing a connection whose request head did not arrive in time");
                ctx.close();
            }
        }, headTimeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) {
        armHeadDeadline(ctx);
        ctx.fireChannelReadComplete();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        cancelHeadTimer();
        ctx.fireChannelInactive();
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        cancelHeadTimer();
    }

    private void cancelHeadTimer() {
        var timer = headTimer;
        if (timer != null) {
            headTimer = null;
            timer.cancel(false);
        }
    }

    /** The peer's address as text, or null if the channel has none. See {@link #remoteAddressText}. */
    String remoteAddressText(ChannelHandlerContext ctx) {
        String text = remoteAddressText;
        if (text == null) {
            var address = ctx.channel().remoteAddress();
            text = address == null ? "" : ServerExchange.addressText(address);
            remoteAddressText = text;
        }
        return text.isEmpty() ? null : text;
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
        cancelHeadTimer();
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
