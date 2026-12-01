/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.http.api.HeaderName;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.io.ByteBufferUtils;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.server.ConnectionInfo;
import software.amazon.smithy.java.server.RequestContext;
import software.amazon.smithy.java.server.auth.AuthenticationRequest;

/**
 * The state of one request as it moves through the pipeline. Protocols read the request from it and write the
 * response into it; handlers and interceptors see it as the {@link RequestContext}.
 *
 * <p>One object carries everything so a request allocates as little as possible. It is confined to the request's
 * thread.
 */
public final class ServerCall implements RequestContext {

    private static final int BUFFERED_STREAM_MAX = 64 * 1024;
    private static final byte[] HEX = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);

    private final ServerPipeline pipeline;
    private final ServerExchange exchange;
    final long startNanos;
    /** The request's metrics, or null if the server has no metrics sink. */
    final CallMeter meter;

    // Request head. Starts as the exchange's; replaced only by modifyBeforeRouting.
    private String method;
    private String path;
    private String rawQuery;
    private HttpHeaders headers;
    private ByteBuffer body;
    private DataStream replacedBody;
    private InputStream replacedStream;
    private boolean bodyStreamed;
    private HttpRequest httpRequest;

    ServerProtocol protocol;
    OperationPlan<?, ?> plan;
    private Object routeState;
    /** Holds a concurrency permit that must be released when the exchange terminates. */
    boolean admitted;
    /** Set at the moment the handler is entered, so hooks can tell a handler error from an earlier one. */
    boolean handlerInvoked;

    private Identity identity;
    private String requestId;
    private Context attributes;

    // Response, set by the protocol and committed by the pipeline.
    int status;
    HttpHeaders responseHeaders;
    ByteBuffer responseBody;
    DataStream responseStream;
    /** Whether responseHeaders is a private copy that may be modified. */
    boolean responseHeadersOwned;

    ServerCall(ServerPipeline pipeline, ServerExchange exchange, long startNanos, CallMeter meter) {
        this.pipeline = pipeline;
        this.exchange = exchange;
        this.startNanos = startNanos;
        this.meter = meter;
        this.method = exchange.method();
        this.path = exchange.path();
        this.rawQuery = exchange.rawQuery();
        this.headers = exchange.headers();
    }

    // ---- request, for protocols

    public String method() {
        return method;
    }

    /** The request path, percent-encoded, without the query string. */
    public String path() {
        return path;
    }

    /** The query string without the leading {@code ?}, or null. */
    public String rawQuery() {
        return rawQuery;
    }

    public HttpHeaders headers() {
        return headers;
    }

    /** The exchange this call is handling. */
    public ServerExchange exchange() {
        return exchange;
    }

    /**
     * The whole request body, buffered up to the server's body limit on first use. The buffer is owned by this
     * request and never reused, so values deserialized as views of it remain valid.
     */
    public ByteBuffer body() {
        var result = body;
        if (result == null) {
            if (bodyStreamed) {
                throw new IllegalStateException("The request body was already taken as a stream");
            }
            result = replacedBody != null
                    ? bufferReplacement(replacedBody, pipeline.maxRequestBodyBytes)
                    : exchange.readBody(pipeline.maxRequestBodyBytes);
            body = result;
        }
        // Each caller gets its own view: an authenticator may read the body before the protocol does.
        return result.duplicate();
    }

    /**
     * Buffers a body supplied by an interceptor, under the same limit as a body from the wire. The bytes are
     * always copied into an array this request owns, whatever the stream says about being replayable: what
     * authentication verifies must be what is deserialized, even if the interceptor keeps and changes its copy.
     */
    private static ByteBuffer bufferReplacement(DataStream replacement, long maxBytes) {
        if (replacement.contentLength() > maxBytes) {
            throw new ServerHttpException(413, "Request body too large");
        }
        int limit = (int) Math.min(maxBytes, Integer.MAX_VALUE - 1);
        try (InputStream stream = replacement.asInputStream()) {
            byte[] bytes = stream.readNBytes(limit + 1);
            if (bytes.length > limit) {
                throw new ServerHttpException(413, "Request body too large");
            }
            return ByteBuffer.wrap(bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Releases a body supplied by an interceptor. Called once, when the exchange ends. */
    void releaseReplacement() {
        var stream = replacedStream;
        if (stream != null) {
            replacedStream = null;
            try {
                stream.close();
            } catch (IOException e) {
                // Nothing to do: the request is over.
            }
        }
        var replacement = replacedBody;
        if (replacement != null) {
            replacedBody = null;
            replacement.close();
        }
    }

    /**
     * The largest single event accepted on an event stream, in bytes: the limit for a buffered request body, since
     * an event is held whole while it is decoded.
     */
    public int maxEventBytes() {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(16, pipeline.maxRequestBodyBytes));
    }

    /** The request body as a stream, for operations with a streaming input. */
    public InputStream bodyStream() {
        if (body != null) {
            return ByteBufferUtils.byteBufferInputStream(body.duplicate());
        }
        bodyStreamed = true;
        if (replacedBody != null) {
            // Kept so it can be closed when the exchange ends, whether or not the handler reads or closes it.
            var stream = replacedBody.asInputStream();
            replacedStream = stream;
            return stream;
        }
        return exchange.bodyStream();
    }

    /**
     * The request body for a streaming input member.
     *
     * <p>A body that turns out to be small is buffered and returned as a replayable stream the handler may keep. A
     * larger one is read from the connection as the handler consumes it, and only while the handler runs.
     */
    public DataStream streamingBody(String contentType) {
        long length = contentLength();
        if (body != null || (length >= 0 && length <= BUFFERED_STREAM_MAX)) {
            return DataStream.ofByteBuffer(body(), contentType);
        }
        var stream = bodyStream();
        if (length >= 0) {
            return DataStream.ofInputStream(stream, contentType, length);
        }
        // Unknown length: read ahead to find out whether it is small.
        byte[] prefix;
        try {
            prefix = stream.readNBytes(BUFFERED_STREAM_MAX + 1);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (prefix.length <= BUFFERED_STREAM_MAX) {
            return DataStream.ofBytes(prefix, contentType);
        }
        return DataStream.ofInputStream(
                new SequenceInputStream(new ByteArrayInputStream(prefix), stream),
                contentType,
                -1);
    }

    /** The declared length of the request body, 0 if none, -1 if unknown. */
    public long contentLength() {
        if (body != null) {
            return body.remaining();
        }
        return replacedBody != null ? replacedBody.contentLength() : exchange.contentLength();
    }

    /** What the claiming protocol remembered about this request while claiming or routing it. */
    @SuppressWarnings("unchecked")
    public <T> T routeState() {
        return (T) routeState;
    }

    public void routeState(Object routeState) {
        this.routeState = routeState;
    }

    // ---- response, for protocols

    /**
     * Sets the response to send. Nothing is committed until the pipeline has run the response hooks.
     *
     * @param headers response headers. May be a shared immutable instance; the pipeline copies it before changing
     *        it.
     */
    public void response(int status, HttpHeaders headers, ByteBuffer body) {
        this.status = status;
        this.responseHeaders = headers;
        this.responseHeadersOwned = false;
        this.responseBody = body;
        this.responseStream = null;
    }

    /** Sets a response whose body is streamed. */
    public void response(int status, HttpHeaders headers, DataStream body) {
        this.status = status;
        this.responseHeaders = headers;
        this.responseHeadersOwned = false;
        this.responseBody = null;
        this.responseStream = body;
    }

    // ---- RequestContext

    @Override
    public String requestId() {
        var id = requestId;
        if (id == null) {
            var random = ThreadLocalRandom.current();
            long hi = random.nextLong();
            long lo = random.nextLong();
            // Bytes, and a charset that takes them as they are: nothing to scan or compress.
            byte[] digits = new byte[32];
            for (int i = 0; i < 16; i++) {
                digits[15 - i] = HEX[(int) (hi >>> (i * 4)) & 0xF];
                digits[31 - i] = HEX[(int) (lo >>> (i * 4)) & 0xF];
            }
            id = new String(digits, StandardCharsets.ISO_8859_1);
            requestId = id;
        }
        return id;
    }

    /**
     * Sets the request id, for a transport that takes it from the request. The id cannot change once it exists,
     * because whoever has read it may have logged it or recorded it in the request's metrics. A server with a
     * metrics sink reads it when the request starts.
     *
     * @throws IllegalStateException if the request already has an id
     */
    public void requestId(String requestId) {
        if (this.requestId != null) {
            throw new IllegalStateException("The request id has already been read and cannot be changed");
        }
        this.requestId = requestId;
    }

    @Override
    public ApiOperation<?, ?> operation() {
        var p = plan;
        return p == null ? null : p.apiOperation();
    }

    @Override
    public Identity identity() {
        return identity;
    }

    void identity(Identity identity) {
        this.identity = identity;
    }

    @Override
    public Duration remainingTime() {
        long timeout = pipeline.requestTimeoutNanos;
        if (timeout <= 0) {
            return null;
        }
        return Duration.ofNanos(timeout - (System.nanoTime() - startNanos));
    }

    @Override
    public boolean isCancelled() {
        return exchange.isCancelled();
    }

    @Override
    public ConnectionInfo connection() {
        return exchange.connection();
    }

    @Override
    public Context attributes() {
        var result = attributes;
        if (result == null) {
            result = Context.create();
            attributes = result;
        }
        return result;
    }

    @Override
    public MetricsRecord metrics() {
        var m = meter;
        return m == null ? MetricsRecord.disabled() : m.record;
    }

    /** A read-only view of the buffered body, for authenticators and interceptors. */
    ByteBuffer readOnlyBody() {
        return body().asReadOnlyBuffer();
    }

    /** What an authenticator sees. Created only for operations that have authenticators. */
    AuthenticationRequest authenticationRequest() {
        return new AuthenticationRequest() {
            @Override
            public RequestContext context() {
                return ServerCall.this;
            }

            @Override
            public ApiOperation<?, ?> operation() {
                return ServerCall.this.operation();
            }

            @Override
            public Object request() {
                return httpRequest();
            }

            @Override
            public ByteBuffer body() {
                var p = plan;
                return p != null && p.streamingInput() && !bodyBuffered() ? null : readOnlyBody();
            }
        };
    }

    // ---- hook support

    /** The request as an HTTP message, built on first use for interceptors and authenticators. */
    HttpRequest httpRequest() {
        var result = httpRequest;
        if (result == null) {
            String host = headers.firstValue(HeaderName.HOST);
            String hostName = "localhost";
            int port = -1;
            if (host != null && !host.isEmpty()) {
                int colon = host.lastIndexOf(':');
                if (colon > 0 && host.indexOf(']', colon) < 0) {
                    hostName = host.substring(0, colon);
                    try {
                        port = Integer.parseInt(host.substring(colon + 1));
                    } catch (NumberFormatException e) {
                        hostName = host;
                    }
                } else {
                    hostName = host;
                }
            }
            SmithyUri uri;
            try {
                uri = SmithyUri.of("http", hostName, port, path, rawQuery);
            } catch (RuntimeException e) {
                uri = SmithyUri.of("http", "localhost", -1, path, rawQuery);
            }
            result = HttpRequest.create()
                    .setHttpVersion(exchange.version())
                    .setMethod(method)
                    .setUri(uri)
                    .setHeaders(headers)
                    .setBody(new RequestBodyStream(this))
                    .toUnmodifiable();
            httpRequest = result;
        }
        return result;
    }

    /** Applies a request returned by modifyBeforeRouting. The exchange's own head is untouched. */
    void replaceRequest(HttpRequest replacement) {
        if (replacement == httpRequest) {
            return;
        }
        // Freeze it: nothing after routing may change what authentication is about to verify.
        var frozen = replacement.toUnmodifiable();
        this.method = frozen.method();
        var newPath = frozen.uri().getPath();
        this.path = newPath == null || newPath.isEmpty() ? "/" : newPath;
        this.rawQuery = frozen.uri().getQuery();
        this.headers = frozen.headers();
        var newBody = replacement.body();
        if (newBody != null && !(newBody instanceof RequestBodyStream)) {
            // Nothing is read here: whether the body is buffered or streamed is decided after routing, as for a
            // body from the wire. Later hooks see it only through the same read-only facade.
            this.replacedBody = newBody;
            this.body = null;
            var rebuilt = replacement.toModifiableCopy().setBody(new RequestBodyStream(this));
            // The head describes the body the request now has: its length, and no transfer coding from the wire.
            rebuilt.headers().removeHeader(HeaderName.TRANSFER_ENCODING);
            long length = newBody.contentLength();
            if (length >= 0) {
                rebuilt.setHeader(HeaderName.CONTENT_LENGTH, Long.toString(length));
            } else {
                rebuilt.headers().removeHeader(HeaderName.CONTENT_LENGTH);
            }
            frozen = rebuilt.toUnmodifiable();
            this.headers = frozen.headers();
        }
        this.httpRequest = frozen;
    }

    boolean bodyBuffered() {
        return body != null;
    }
}
