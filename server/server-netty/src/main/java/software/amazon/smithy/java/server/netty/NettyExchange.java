/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.netty;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.LastHttpContent;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import javax.net.ssl.SSLSession;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.server.ConnectionInfo;
import software.amazon.smithy.java.server.core.ServerExchange;
import software.amazon.smithy.java.server.core.ServerHttpException;

/**
 * One request on a Netty channel. The request is complete before the exchange exists; responding hands the
 * response to the event loop.
 */
final class NettyExchange implements ServerExchange, ConnectionInfo {

    private static final HttpHeaders.HeaderWithValueConsumer<io.netty.handler.codec.http.HttpHeaders> COPY_HEADER =
            (target, name, value) -> target.add(name, value);

    private final HttpRequestHandler owner;
    private final ChannelHandlerContext ctx;
    private final HttpRequest request;
    private final byte[] body;
    private final int bodyLength;
    private final String path;
    private final String rawQuery;
    private final boolean keepAlive;
    private NettyHttpHeaders headers;
    private volatile boolean committed;
    private ChannelFuture lastWrite;
    private boolean aborted;

    NettyExchange(HttpRequestHandler owner, ChannelHandlerContext ctx, HttpRequest request, byte[] body, int length) {
        this.owner = owner;
        this.ctx = ctx;
        this.request = request;
        this.body = body;
        this.bodyLength = length;
        String uri = request.uri();
        int scheme = uri.startsWith("/") ? -1 : uri.indexOf("://");
        if (scheme >= 0) {
            // absolute-form: the authority ends at the first '/' or '?', and a missing path is "/".
            int end = scheme + 3;
            while (end < uri.length() && uri.charAt(end) != '/' && uri.charAt(end) != '?') {
                end++;
            }
            uri = end < uri.length() && uri.charAt(end) == '/' ? uri.substring(end) : "/" + uri.substring(end);
        }
        int query = uri.indexOf('?');
        this.path = query < 0 ? uri : uri.substring(0, query);
        this.rawQuery = query < 0 ? null : uri.substring(query + 1);
        this.keepAlive = HttpUtil.isKeepAlive(request);
    }

    @Override
    public String method() {
        return request.method().name();
    }

    @Override
    public String path() {
        return path;
    }

    @Override
    public String rawQuery() {
        return rawQuery;
    }

    @Override
    public HttpHeaders headers() {
        var result = headers;
        if (result == null) {
            result = new NettyHttpHeaders(request.headers());
            headers = result;
        }
        return result;
    }

    @Override
    public HttpVersion version() {
        return request.protocolVersion().minorVersion() == 0 ? HttpVersion.HTTP_1_0 : HttpVersion.HTTP_1_1;
    }

    @Override
    public ConnectionInfo connection() {
        return this;
    }

    @Override
    public SocketAddress remoteAddress() {
        return ctx.channel().remoteAddress();
    }

    @Override
    public String remoteAddressText() {
        return owner.remoteAddressText(ctx);
    }

    @Override
    public SocketAddress localAddress() {
        return ctx.channel().localAddress();
    }

    @Override
    public SSLSession tlsSession() {
        var tls = ctx.pipeline().get(io.netty.handler.ssl.SslHandler.class);
        return tls == null ? null : tls.engine().getSession();
    }

    @Override
    public long contentLength() {
        return bodyLength;
    }

    @Override
    public ByteBuffer readBody(long maxBytes) {
        if (bodyLength > maxBytes) {
            throw new ServerHttpException(413, "Request body too large");
        }
        return ByteBuffer.wrap(body, 0, bodyLength);
    }

    @Override
    public InputStream bodyStream() {
        return new ByteArrayInputStream(body, 0, bodyLength);
    }

    @Override
    public boolean isCommitted() {
        return committed;
    }

    @Override
    public boolean isCancelled() {
        return !ctx.channel().isActive();
    }

    @Override
    public void respond(int status, HttpHeaders responseHeaders, ByteBuffer responseBody) {
        if (committed) {
            throw new IllegalStateException("Response already committed");
        }
        // Everything that can fail is built before the response is committed.
        boolean hasBody = !HttpMethod.HEAD.equals(request.method()) && status != 204 && status != 304;
        int length = responseBody == null ? 0 : responseBody.remaining();
        var nettyStatus = HttpResponseStatus.valueOf(status);
        ByteBuf content = Unpooled.EMPTY_BUFFER;
        if (hasBody && length > 0) {
            // Copied: the caller may reuse its buffer as soon as this returns, and the write happens later.
            content = ctx.alloc().buffer(length);
            content.writeBytes(responseBody.duplicate());
        }
        boolean keep = keepAlive && !owner.draining();
        DefaultFullHttpResponse response;
        try {
            response = new DefaultFullHttpResponse(
                    io.netty.handler.codec.http.HttpVersion.HTTP_1_1,
                    nettyStatus,
                    content);
            var target = response.headers();
            responseHeaders.forEachEntry(target, COPY_HEADER);
            target.remove(HttpHeaderNames.TRANSFER_ENCODING);
            if (status != 204 && status != 304) {
                target.set(HttpHeaderNames.CONTENT_LENGTH, length);
            }
            if (!keep) {
                target.set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
            } else if (request.protocolVersion().minorVersion() == 0) {
                target.set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
            }
        } catch (RuntimeException e) {
            content.release();
            throw e;
        }
        committed = true;
        var write = ctx.writeAndFlush(response);
        lastWrite = write;
        write.addListener(f -> owner.exchangeDone(ctx, keep && f.isSuccess()));
    }

    @Override
    public void respond(int status, HttpHeaders responseHeaders, DataStream responseBody) {
        if (committed) {
            throw new IllegalStateException("Response already committed");
        }
        boolean hasBody = !HttpMethod.HEAD.equals(request.method()) && status != 204 && status != 304;
        long length = responseBody.contentLength();
        boolean http10 = request.protocolVersion().minorVersion() == 0;
        var response = new DefaultHttpResponse(
                io.netty.handler.codec.http.HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(status));
        var target = response.headers();
        responseHeaders.forEachEntry(target, COPY_HEADER);
        target.remove(HttpHeaderNames.TRANSFER_ENCODING);
        target.remove(HttpHeaderNames.CONTENT_LENGTH);
        boolean keep = keepAlive && !owner.draining() && !(length < 0 && http10);
        if (length >= 0) {
            target.set(HttpHeaderNames.CONTENT_LENGTH, length);
        } else if (!http10) {
            target.set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
        }
        if (!keep) {
            target.set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        }
        if (!hasBody) {
            // No body follows (HEAD, 204, 304), so no body framing may either: a chunked terminator here would
            // be read as the start of the next response.
            target.remove(HttpHeaderNames.TRANSFER_ENCODING);
            var headOnly = new DefaultFullHttpResponse(
                    io.netty.handler.codec.http.HttpVersion.HTTP_1_1,
                    response.status(),
                    Unpooled.EMPTY_BUFFER,
                    target,
                    EmptyHttpHeaders.INSTANCE);
            committed = true;
            var write = ctx.writeAndFlush(headOnly);
            lastWrite = write;
            write.addListener(f -> owner.exchangeDone(ctx, keep && f.isSuccess()));
            // The response is on its way whatever happens to the body nobody will read.
            try {
                responseBody.close();
            } catch (RuntimeException e) {
                // Nothing to do: the stream was never used.
            }
            return;
        }
        committed = true;
        boolean ok = false;
        try (InputStream stream = responseBody.asInputStream()) {
            ctx.write(response);
            long written = 0;
            if (hasBody) {
                while (true) {
                    byte[] chunk = new byte[16 * 1024];
                    int n = stream.read(chunk);
                    if (n < 0) {
                        break;
                    }
                    if (n > 0) {
                        written += n;
                        if (length >= 0 && written > length) {
                            // Never send a byte past the declared length: the peer would read it as the next
                            // response.
                            throw new IOException("Response body is longer than its declared " + length + " bytes");
                        }
                        // Wait for each chunk so a slow reader holds the producer back.
                        ctx.writeAndFlush(new DefaultHttpContent(Unpooled.wrappedBuffer(chunk, 0, n))).sync();
                    }
                }
                if (length >= 0 && written != length) {
                    throw new IOException("Response body was " + written + " bytes, declared " + length);
                }
            }
            ok = true;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new IOException("Interrupted while writing the response", e));
        } finally {
            if (ok) {
                var write = ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
                lastWrite = write;
                write.addListener(f -> owner.exchangeDone(ctx, keep && f.isSuccess()));
            } else {
                // The framing is broken: the connection cannot carry another response.
                aborted = true;
                ctx.channel().eventLoop().execute(() -> owner.exchangeDone(ctx, false));
            }
        }
    }

    @Override
    public boolean terminate(boolean awaitTransmission) {
        if (aborted) {
            return false;
        }
        var write = lastWrite;
        if (write == null) {
            return false;
        }
        if (!awaitTransmission) {
            return true;
        }
        return write.awaitUninterruptibly().isSuccess();
    }

    /** The pipeline returned without responding: answer 500 and close. */
    void fail() {
        committed = true;
        var response = new DefaultFullHttpResponse(
                io.netty.handler.codec.http.HttpVersion.HTTP_1_1,
                HttpResponseStatus.INTERNAL_SERVER_ERROR,
                Unpooled.EMPTY_BUFFER);
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, 0);
        response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        ctx.writeAndFlush(response).addListener(f -> owner.exchangeDone(ctx, false));
    }
}
