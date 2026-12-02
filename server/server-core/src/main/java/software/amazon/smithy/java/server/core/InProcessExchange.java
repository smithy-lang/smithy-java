/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.server.ConnectionInfo;

/**
 * An exchange over an in-memory HTTP request, with no sockets: for tests, and for adapters that already hold a
 * complete request, such as Lambda.
 *
 * <pre>{@code
 * HttpResponse response = InProcessExchange.call(pipeline, request);
 * }</pre>
 *
 * <p>A streamed response body is handed to the caller unread, unlike on a network engine, which writes it out
 * before the exchange ends. So here the exchange ends, the completion hooks run and the request's metrics record
 * is closed when the response is handed over, before the caller has read any of the stream.
 */
public final class InProcessExchange implements ServerExchange {

    private final HttpRequest request;
    private final String path;
    private final String rawQuery;
    private HttpResponse response;

    public InProcessExchange(HttpRequest request) {
        this.request = request;
        var uri = request.uri();
        var p = uri.getPath();
        this.path = p == null || p.isEmpty() ? "/" : p;
        this.rawQuery = uri.getQuery();
    }

    /** Runs a request through the pipeline on the calling thread and returns the response. */
    public static HttpResponse call(ExchangeHandler handler, HttpRequest request) {
        var exchange = new InProcessExchange(request);
        handler.handle(exchange);
        if (exchange.response == null) {
            throw new IllegalStateException("The handler did not respond");
        }
        return exchange.response;
    }

    /** The committed response, or null. */
    public HttpResponse response() {
        return response;
    }

    @Override
    public String method() {
        return request.method();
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
        return request.headers();
    }

    @Override
    public HttpVersion version() {
        return request.httpVersion() == null ? HttpVersion.HTTP_1_1 : request.httpVersion();
    }

    @Override
    public ConnectionInfo connection() {
        return ConnectionInfo.UNKNOWN;
    }

    @Override
    public long contentLength() {
        var body = request.body();
        return body == null ? 0 : body.contentLength();
    }

    @Override
    public ByteBuffer readBody(long maxBytes) {
        var body = request.body();
        if (body == null) {
            return ByteBuffer.allocate(0);
        }
        // Compared as a long, with what an array can hold.
        int limit = BodyGrowth.limit(maxBytes);
        if (body.contentLength() > limit) {
            throw new ServerHttpException(413, "Request body too large");
        }
        if (body.hasByteBuffer()) {
            // Already in memory: the handler's input is a view of the caller's buffer, which the caller must
            // therefore leave alone.
            var buffer = body.asByteBuffer();
            if (buffer.remaining() > limit) {
                throw new ServerHttpException(413, "Request body too large");
            }
            return buffer;
        }
        // A stream, whose length may be unknown or wrong: never read more of it than the limit and one byte.
        try (InputStream stream = body.asInputStream()) {
            byte[] bytes = stream.readNBytes(limit + 1);
            if (bytes.length > limit) {
                throw new ServerHttpException(413, "Request body too large");
            }
            return ByteBuffer.wrap(bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public InputStream bodyStream() {
        var body = request.body();
        return body == null ? InputStream.nullInputStream() : body.asInputStream();
    }

    @Override
    public void respond(int status, HttpHeaders headers, ByteBuffer body) {
        // The caller may reuse its buffer once this returns, and the response outlives the call.
        byte[] copy = new byte[body == null ? 0 : body.remaining()];
        if (body != null) {
            body.get(body.position(), copy);
        }
        respond(status, headers, DataStream.ofBytes(copy, headers.contentType()));
    }

    @Override
    public void respond(int status, HttpHeaders headers, DataStream body) {
        if (response != null) {
            throw new IllegalStateException("Response already committed");
        }
        response = HttpResponse.of(version(), status, headers, body);
    }

    @Override
    public boolean isCommitted() {
        return response != null;
    }
}
