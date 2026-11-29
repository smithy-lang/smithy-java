/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.netty;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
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

    NettyExchange(HttpRequestHandler owner, ChannelHandlerContext ctx, HttpRequest request, byte[] body, int length) {
        this.owner = owner;
        this.ctx = ctx;
        this.request = request;
        this.body = body;
        this.bodyLength = length;
        String uri = request.uri();
        int scheme = uri.startsWith("/") ? -1 : uri.indexOf("://");
        if (scheme >= 0) {
            int slash = uri.indexOf('/', scheme + 3);
            uri = slash < 0 ? "/" : uri.substring(slash);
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
    public SocketAddress localAddress() {
        return ctx.channel().localAddress();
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
        commit();
        boolean hasBody = !HttpMethod.HEAD.equals(request.method()) && status != 204 && status != 304;
        int length = responseBody == null ? 0 : responseBody.remaining();
        var content = hasBody && length > 0 ? Unpooled.wrappedBuffer(responseBody.duplicate()) : Unpooled.EMPTY_BUFFER;
        var response = new DefaultFullHttpResponse(
                io.netty.handler.codec.http.HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(status),
                content);
        var target = response.headers();
        responseHeaders.forEachEntry(target, COPY_HEADER);
        target.remove(HttpHeaderNames.TRANSFER_ENCODING);
        if (status != 204 && status != 304) {
            target.set(HttpHeaderNames.CONTENT_LENGTH, length);
        }
        boolean keep = keepAlive && !owner.draining();
        if (!keep) {
            target.set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        } else if (request.protocolVersion().minorVersion() == 0) {
            target.set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
        }
        ctx.writeAndFlush(response).addListener(f -> owner.exchangeDone(ctx, keep && f.isSuccess()));
    }

    @Override
    public void respond(int status, HttpHeaders responseHeaders, DataStream responseBody) {
        commit();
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
        boolean ok = false;
        try (InputStream stream = responseBody.asInputStream()) {
            ctx.write(response);
            if (hasBody) {
                while (true) {
                    byte[] chunk = new byte[16 * 1024];
                    int n = stream.read(chunk);
                    if (n < 0) {
                        break;
                    }
                    if (n > 0) {
                        // Wait for each chunk so a slow reader holds the producer back.
                        ctx.writeAndFlush(new DefaultHttpContent(Unpooled.wrappedBuffer(chunk, 0, n))).sync();
                    }
                }
            }
            ok = true;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new IOException("Interrupted while writing the response", e));
        } finally {
            boolean reuse = keep && ok;
            if (ok) {
                ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT)
                        .addListener(f -> owner.exchangeDone(ctx, reuse && f.isSuccess()));
            } else {
                ctx.channel().eventLoop().execute(() -> owner.exchangeDone(ctx, false));
            }
        }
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

    private void commit() {
        if (committed) {
            throw new IllegalStateException("Response already committed");
        }
        committed = true;
    }
}
