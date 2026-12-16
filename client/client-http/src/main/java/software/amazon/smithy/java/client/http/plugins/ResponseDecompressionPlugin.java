/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.http.plugins;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import software.amazon.smithy.java.client.core.ClientConfig;
import software.amazon.smithy.java.client.core.ClientPlugin;
import software.amazon.smithy.java.client.core.interceptors.ClientInterceptor;
import software.amazon.smithy.java.client.core.interceptors.RequestHook;
import software.amazon.smithy.java.client.core.interceptors.ResponseHook;
import software.amazon.smithy.java.client.http.HttpMessageExchange;
import software.amazon.smithy.java.client.http.compression.DecompressionAlgorithm;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.http.api.HeaderName;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.io.datastream.DataStream;

/**
 * Asks for compressed responses and decompresses them with the supported {@link DecompressionAlgorithm}s.
 *
 * <p>Add it to a client with {@code Client.Builder#addPlugin}. Requests that already set {@code Accept-Encoding}
 * and operations with a streaming output are left as they are.
 *
 * <p>A small compressed body can decode to a very large one. Use {@link #ResponseDecompressionPlugin(long)} to
 * cap the decoded size of each response body.
 */
public final class ResponseDecompressionPlugin implements ClientPlugin {

    private final ClientInterceptor interceptor;

    /**
     * Creates a plugin that does not limit the decoded size of response bodies.
     */
    public ResponseDecompressionPlugin() {
        this(Long.MAX_VALUE);
    }

    /**
     * Creates a plugin that limits the decoded size of each response body.
     *
     * <p>The limit is checked while the body is read, so a body is never decoded past it. Reading more than
     * {@code maxDecompressedBytes} decoded bytes fails with an {@link IOException}.
     *
     * @param maxDecompressedBytes the most decoded bytes to read from a response body, greater than 0.
     */
    public ResponseDecompressionPlugin(long maxDecompressedBytes) {
        if (maxDecompressedBytes <= 0) {
            throw new IllegalArgumentException("maxDecompressedBytes must be greater than 0: " + maxDecompressedBytes);
        }
        this.interceptor = new ResponseDecompressionInterceptor(maxDecompressedBytes);
    }

    @Override
    public void configureClient(ClientConfig.Builder config) {
        if (config.isUsingMessageExchange(HttpMessageExchange.INSTANCE)) {
            config.addInterceptor(interceptor);
        }
    }

    static final class ResponseDecompressionInterceptor implements ClientInterceptor {

        private static final Context.Key<Boolean> DECOMPRESS_RESPONSE =
                Context.key("HTTP.DecompressResponse");
        private static final String ACCEPT_ENCODING = String.join(", ",
                DecompressionAlgorithm.supportedAlgorithms()
                        .stream()
                        .map(DecompressionAlgorithm::algorithmId)
                        .toList());
        private static final String IDENTITY = "identity";

        private final long maxDecompressedBytes;

        ResponseDecompressionInterceptor(long maxDecompressedBytes) {
            this.maxDecompressedBytes = maxDecompressedBytes;
        }

        @Override
        public <RequestT> RequestT modifyBeforeRetryLoop(RequestHook<?, ?, RequestT> hook) {
            if (hook.request() instanceof HttpRequest req
                    && hook.operation().outputStreamMember() == null
                    && !req.headers().hasHeader(HeaderName.ACCEPT_ENCODING)) {
                hook.context().put(DECOMPRESS_RESPONSE, true);
                var acceptingRequest = req.toModifiableCopy()
                        .setHeader(HeaderName.ACCEPT_ENCODING, ACCEPT_ENCODING)
                        .toUnmodifiable();
                return hook.asRequestType(acceptingRequest);
            }
            return hook.request();
        }

        @Override
        public <ResponseT> ResponseT modifyBeforeDeserialization(ResponseHook<?, ?, ?, ResponseT> hook) {
            if (!hook.context().getOrDefault(DECOMPRESS_RESPONSE, false)
                    || !(hook.response() instanceof HttpResponse res)) {
                return hook.response();
            }
            return hook.asResponseType(decompress(res));
        }

        /**
         * Decompresses a response whose {@code Content-Encoding} codings are all supported algorithms, undoing them
         * in reverse of the order they were applied. Any other response is returned unchanged. The decoded length is
         * unknown until the body has been read.
         */
        private HttpResponse decompress(HttpResponse response) {
            var codings = response.headers()
                    .allValues(HeaderName.CONTENT_ENCODING)
                    .stream()
                    .flatMap(value -> Arrays.stream(value.split(",")))
                    .map(String::trim)
                    .filter(coding -> !coding.isEmpty() && !coding.equalsIgnoreCase(IDENTITY))
                    .toList();
            if (codings.isEmpty()) {
                return response;
            }
            var body = response.body();
            for (var coding : codings.reversed()) {
                var algorithm = supportedAlgorithm(coding);
                if (algorithm == null) {
                    return response;
                }
                body = algorithm.decompress(body);
            }
            if (maxDecompressedBytes != Long.MAX_VALUE) {
                body = DataStream.ofInputStream(
                        new LimitedInputStream(body.asInputStream(), maxDecompressedBytes),
                        body.contentType(),
                        -1);
            }
            return response.toModifiableCopy()
                    .removeHeader(HeaderName.CONTENT_ENCODING)
                    .removeHeader(HeaderName.CONTENT_LENGTH)
                    .setBody(body)
                    .toUnmodifiable();
        }

        private static DecompressionAlgorithm supportedAlgorithm(String coding) {
            for (var algorithm : DecompressionAlgorithm.supportedAlgorithms()) {
                if (algorithm.algorithmId().equalsIgnoreCase(coding)) {
                    return algorithm;
                }
            }
            return null;
        }
    }

    /**
     * Fails once more than {@code limit} bytes have been read, without returning the bytes past the limit.
     */
    static final class LimitedInputStream extends InputStream {
        private final InputStream delegate;
        private final long limit;
        private long remaining;

        LimitedInputStream(InputStream delegate, long limit) {
            this.delegate = delegate;
            this.limit = limit;
            this.remaining = limit;
        }

        @Override
        public int read() throws IOException {
            int b = delegate.read();
            if (b != -1) {
                consume(1);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            // Read one byte past the limit at most, to tell a body of exactly the limit from a longer one.
            int n = delegate.read(b, off, (int) Math.min(len, remaining + 1));
            if (n > 0) {
                consume(n);
            }
            return n;
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        private void consume(int n) throws IOException {
            remaining -= n;
            if (remaining < 0) {
                throw new IOException("Decompressed response body exceeds " + limit + " bytes");
            }
        }
    }
}
