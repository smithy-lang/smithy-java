/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import software.amazon.smithy.java.benchmarks.server.loadgen.RawResponse;
import software.amazon.smithy.java.benchmarks.server.loadgen.ReplayConnection;
import software.amazon.smithy.java.benchmarks.server.loadgen.Wire;
import software.amazon.smithy.java.client.core.ClientTransport;
import software.amazon.smithy.java.client.core.MessageExchange;
import software.amazon.smithy.java.client.http.HttpMessageExchange;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.io.datastream.DataStream;

/** Decodes fixtures, captures replay requests, and checks server responses outside measurement. */
final class CaseClient implements AutoCloseable {

    private final ServerProtocol protocol;
    private final InetSocketAddress server;
    private final Wire wire;
    private final Transport transport = new Transport();
    private final Object client;

    CaseClient(ServerProtocol protocol, InetSocketAddress server) {
        this(protocol, server, Wire.HTTP);
    }

    /**
     * @param wire what the checked call is sent over. The request is captured as HTTP/1.1 bytes whatever this
     *        is: on an HTTP/2 connection the same request is sent as the equivalent frames.
     */
    CaseClient(ServerProtocol protocol, InetSocketAddress server, Wire wire) {
        this.protocol = protocol;
        this.server = server;
        this.wire = wire;
        this.client = protocol.newClient(transport, "http://" + server.getHostString() + ":" + server.getPort());
    }

    /** Deserializes a canned response with the generated client. Nothing is sent anywhere. */
    SerializableStruct decode(String operationName, SerializableStruct input, RawResponse canned) {
        transport.canned = canned;
        try {
            return invoke(operationName, input);
        } finally {
            transport.canned = null;
        }
    }

    /**
     * Makes one real call to the server and returns the request bytes that were sent, the raw response, and the
     * output the generated client deserialized from it.
     */
    CheckedCall call(String operationName, SerializableStruct input) {
        transport.canned = null;
        transport.lastRequest = null;
        SerializableStruct output = invoke(operationName, input);
        return new CheckedCall(transport.lastRequest, transport.lastHead, transport.lastResponse, output);
    }

    private SerializableStruct invoke(String operationName, SerializableStruct input) {
        return invoke(client, operationName, input);
    }

    static SerializableStruct invoke(Object client, String operationName, SerializableStruct input) {
        Method method = operationMethod(operationName);
        try {
            return (SerializableStruct) method.invoke(client, input);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException(operationName + " failed", e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Cannot access " + method, e);
        }
    }

    private static Method operationMethod(String operationName) {
        Class<?> clientInterface = ServerProtocol.clientInterface();
        for (Method method : clientInterface.getMethods()) {
            if (method.getParameterCount() == 1
                    && method.getName().equalsIgnoreCase(operationName)
                    && SerializableStruct.class.isAssignableFrom(method.getParameterTypes()[0])) {
                return method;
            }
        }
        throw new IllegalStateException(
                "No single-argument operation method for " + operationName + " on " + clientInterface.getName());
    }

    @Override
    public void close() {
        closeClient(client);
    }

    static void closeClient(Object client) {
        if (client instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                throw new IllegalStateException("Failed to close the client", e);
            }
        }
    }

    record CheckedCall(byte[] requestBytes, boolean headRequest, RawResponse response, SerializableStruct output) {}

    static byte[] toHttp1Bytes(HttpRequest request) {
        return Http1RequestBytes.of(request);
    }

    static byte[] bytes(DataStream body) {
        return Http1RequestBytes.bytes(body);
    }

    static HttpResponse toHttpResponse(RawResponse raw) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        for (var header : raw.headers()) {
            headers.computeIfAbsent(header.getKey().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                    .add(header.getValue());
        }
        return HttpResponse.of(
                HttpVersion.HTTP_1_1,
                raw.status(),
                HttpHeaders.of(headers),
                DataStream.ofBytes(raw.body(), raw.firstHeader("content-type")));
    }

    private final class Transport implements ClientTransport<HttpRequest, HttpResponse> {
        private RawResponse canned;
        private byte[] lastRequest;
        private boolean lastHead;
        private RawResponse lastResponse;

        @Override
        public MessageExchange<HttpRequest, HttpResponse> messageExchange() {
            return HttpMessageExchange.INSTANCE;
        }

        @Override
        public HttpResponse send(Context context, HttpRequest request) {
            if (canned != null) {
                bytes(request.body());
                return toHttpResponse(canned);
            }
            lastRequest = toHttp1Bytes(request);
            lastHead = "HEAD".equals(request.method());
            if (Boolean.getBoolean("smithy.bench.debug")) {
                String wire = new String(lastRequest, StandardCharsets.ISO_8859_1);
                System.err.println("captured request head:\n" + wire.substring(0, wire.indexOf("\r\n\r\n")));
            }
            try (var connection = ReplayConnection.open(server, wire)) {
                lastResponse = connection.exchange(lastRequest, lastHead);
            } catch (IOException e) {
                throw new UncheckedIOException("The checked call to the server failed", e);
            }
            return toHttpResponse(lastResponse);
        }
    }
}
