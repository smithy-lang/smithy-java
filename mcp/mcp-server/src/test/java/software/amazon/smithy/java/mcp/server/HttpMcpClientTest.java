/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.mcp.server;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.auth.api.SignResult;
import software.amazon.smithy.java.auth.api.Signer;
import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.java.auth.api.identity.IdentityResolver;
import software.amazon.smithy.java.auth.api.identity.IdentityResult;
import software.amazon.smithy.java.client.core.ClientConfig;
import software.amazon.smithy.java.client.core.ClientPlugin;
import software.amazon.smithy.java.client.core.ClientTransport;
import software.amazon.smithy.java.client.core.MessageExchange;
import software.amazon.smithy.java.client.core.auth.scheme.AuthScheme;
import software.amazon.smithy.java.client.core.interceptors.ClientInterceptor;
import software.amazon.smithy.java.client.core.interceptors.InputHook;
import software.amazon.smithy.java.client.core.interceptors.OutputHook;
import software.amazon.smithy.java.client.core.interceptors.RequestHook;
import software.amazon.smithy.java.client.core.interceptors.ResponseHook;
import software.amazon.smithy.java.client.http.HttpMessageExchange;
import software.amazon.smithy.java.client.http.plugins.ResponseDecompressionPlugin;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.json.JsonCodec;
import software.amazon.smithy.java.mcp.model.JsonRpcRequest;
import software.amazon.smithy.java.mcp.model.JsonRpcResponse;
import software.amazon.smithy.java.mcp.model.ListToolsResult;
import software.amazon.smithy.java.mcp.model.ToolInfo;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.shapes.ShapeType;

class HttpMcpClientTest {
    private static final JsonCodec JSON_CODEC = JsonCodec.builder().build();

    private HttpServer mockServer;
    private ExecutorService mockServerExecutor;
    private HttpMcpClient proxy;
    private String serverUrl;

    @BeforeEach
    void setUp() throws IOException {
        mockServer = HttpServer.create(new InetSocketAddress(0), 0);
        mockServerExecutor = Executors.newVirtualThreadPerTaskExecutor();
        mockServer.setExecutor(mockServerExecutor);
        int port = mockServer.getAddress().getPort();
        serverUrl = "http://localhost:" + port + "/mcp";

        mockServer.createContext("/mcp", new MockMcpHandler());
        mockServer.start();

        proxy = HttpMcpClient.builder()
                .endpoint(serverUrl)
                .name("Test MCP")
                .build();
    }

    @AfterEach
    void tearDown() {
        if (mockServer != null) {
            mockServer.stop(0);
        }
        if (mockServerExecutor != null) {
            mockServerExecutor.shutdownNow();
        }
        if (proxy != null) {
            proxy.close();
        }
    }

    @Test
    void testBuilderValidation() {
        assertThrows(IllegalArgumentException.class, () -> HttpMcpClient.builder().build());

        assertThrows(IllegalArgumentException.class, () -> HttpMcpClient.builder().endpoint("").build());
    }

    @Test
    void testBuilderRejectsSignerAndAuthSchemeTogether() {
        assertThrows(IllegalArgumentException.class,
                () -> HttpMcpClient.builder()
                        .endpoint(serverUrl)
                        .signer((request, identity, context) -> new SignResult<>(request))
                        .authScheme(new TestAuthScheme())
                        .identityResolver(TestIdentityResolver.INSTANCE)
                        .build());
    }

    @Test
    void testBuilderRejectsAuthSchemeWithoutIdentityResolver() {
        assertThrows(IllegalArgumentException.class,
                () -> HttpMcpClient.builder()
                        .endpoint(serverUrl)
                        .authScheme(new TestAuthScheme())
                        .build());
    }

    @Test
    void testBuilderRejectsIdentityResolverWithoutAuthScheme() {
        assertThrows(IllegalArgumentException.class,
                () -> HttpMcpClient.builder()
                        .endpoint(serverUrl)
                        .identityResolver(TestIdentityResolver.INSTANCE)
                        .build());
    }

    @Test
    void testAuthSchemeSignsRequest() throws IOException {
        String[] capturedHeader = {null};

        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            capturedHeader[0] = exchange.getRequestHeaders().getFirst("X-Test-Signed");
            String response = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"signed\"}";
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.getBytes(StandardCharsets.UTF_8).length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(response.getBytes(StandardCharsets.UTF_8));
            }
            exchange.close();
        });

        HttpMcpClient authProxy = HttpMcpClient.builder()
                .endpoint(serverUrl)
                .authScheme(new TestAuthScheme())
                .identityResolver(TestIdentityResolver.INSTANCE)
                .build();

        JsonRpcRequest request = JsonRpcRequest.builder()
                .method("test/method")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build();

        JsonRpcResponse response = authProxy.exchange(request);

        assertNotNull(response);
        assertEquals("signed", response.getResult().asString());
        assertEquals("test-token", capturedHeader[0]);
        authProxy.close();
    }

    @Test
    void testAuthSchemeReceivesSignerContext() throws IOException {
        String[] capturedRegion = {null};

        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            capturedRegion[0] = exchange.getRequestHeaders().getFirst("X-Region");
            String response = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"ok\"}";
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.getBytes(StandardCharsets.UTF_8).length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(response.getBytes(StandardCharsets.UTF_8));
            }
            exchange.close();
        });

        Context signerCtx = Context.create();
        signerCtx.put(TestAuthScheme.REGION_KEY, "us-west-2");

        HttpMcpClient authProxy = HttpMcpClient.builder()
                .endpoint(serverUrl)
                .authScheme(new TestAuthScheme())
                .identityResolver(TestIdentityResolver.INSTANCE)
                .signerContext(signerCtx)
                .build();

        JsonRpcRequest request = JsonRpcRequest.builder()
                .method("test/method")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build();

        JsonRpcResponse response = authProxy.exchange(request);

        assertNotNull(response);
        assertEquals("us-west-2", capturedRegion[0]);
        authProxy.close();
    }

    @Test
    void testBuilderWithCustomName() {
        HttpMcpClient customProxy = HttpMcpClient.builder()
                .endpoint(serverUrl)
                .name("Custom Name")
                .build();

        assertEquals("Custom Name", customProxy.name());
        customProxy.close();
    }

    @Test
    void testBuilderWithHeaders() {
        Map<String, String> headers = Map.of("Authorization", "Bearer token");
        HttpMcpClient proxyWithHeaders = HttpMcpClient.builder()
                .endpoint(serverUrl)
                .signer((request, identity, context) -> {
                    var r = request.toModifiable();
                    var h = r.headers().toModifiable();
                    headers.forEach(h::setHeader);
                    r.setHeaders(h);
                    return new SignResult<>(r);
                })
                .build();

        assertNotNull(proxyWithHeaders);
        proxyWithHeaders.close();
    }

    @Test
    void testBuilderWithDynamicHeaders() {
        int[] counter = {0};
        HttpMcpClient proxyWithDynamicHeaders = HttpMcpClient.builder()
                .endpoint(serverUrl)
                .signer((request, identity, context) -> {
                    var r = request.toModifiable();
                    var h = r.headers().toModifiable();
                    h.setHeader("X-Request-Count", String.valueOf(++counter[0]));
                    r.setHeaders(h);
                    return new SignResult<>(r);
                })
                .build();

        assertNotNull(proxyWithDynamicHeaders);
        proxyWithDynamicHeaders.close();
    }

    @Test
    void testDefaultName() {
        HttpMcpClient defaultProxy = HttpMcpClient.builder()
                .endpoint(serverUrl)
                .build();

        assertEquals("localhost", defaultProxy.name());
        defaultProxy.close();
    }

    @Test
    void testSanitizedName() {
        HttpMcpClient sanitizedProxy = HttpMcpClient.builder()
                .endpoint("http://api.example.com:8080/path")
                .build();

        assertEquals("api-example-com", sanitizedProxy.name());
        sanitizedProxy.close();
    }

    @Test
    void testRpcCall() {
        JsonRpcRequest request = JsonRpcRequest.builder()
                .method("test/method")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build();

        JsonRpcResponse response = proxy.exchange(request);

        assertNotNull(response);
        assertEquals("2.0", response.getJsonrpc());
        assertEquals(1, response.getId().asInteger());
        assertEquals("success", response.getResult().asString());
    }

    @Test
    void testRpcWithNullRequest() {
        assertThrows(McpRemoteException.class, () -> proxy.exchange(null));
    }

    @Test
    void testNotificationAcceptsEmptySuccessfulResponse() throws IOException {
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });

        var notification = JsonRpcRequest.builder()
                .method(McpMethod.Standard.NOTIFICATIONS_INITIALIZED.wireName())
                .jsonrpc("2.0")
                .build();

        assertNull(proxy.exchange(notification));
    }

    @Test
    void testNotificationIgnoresBodyOfAcceptedResponse() throws IOException {
        // Some servers answer an accepted notification with 202 and a JSON body such as "{}"
        // instead of no body.
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            exchange.getRequestBody().readAllBytes();
            writeJson(exchange, 202, "{}");
        });

        var notification = JsonRpcRequest.builder()
                .method(McpMethod.Standard.NOTIFICATIONS_INITIALIZED.wireName())
                .jsonrpc("2.0")
                .build();

        assertNull(proxy.exchange(notification));
    }

    @Test
    void testNotificationIgnoresChunkedNonObjectBodyOfAcceptedResponse() throws IOException {
        // A body of unknown length that is not a JSON object, here "" sent chunked with no
        // Content-Length or content type, is discarded like any other notification response body.
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(202, 0);
            try (var output = exchange.getResponseBody()) {
                output.write("\"\"".getBytes(StandardCharsets.UTF_8));
            }
        });

        var notification = JsonRpcRequest.builder()
                .method(McpMethod.Standard.NOTIFICATIONS_INITIALIZED.wireName())
                .jsonrpc("2.0")
                .build();

        assertNull(proxy.exchange(notification));
    }

    @Test
    void testNotificationDoesNotReadAStreamingResponseBody() throws Exception {
        // A server that answers a notification with a never-ending stream must not block the
        // client or make it buffer the stream.
        var release = new CountDownLatch(1);
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(202, 0);
            try (var output = exchange.getResponseBody()) {
                output.write("data: {}\n\n".getBytes(StandardCharsets.UTF_8));
                output.flush();
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // The client closed the stream.
            }
        });

        var notification = JsonRpcRequest.builder()
                .method(McpMethod.Standard.NOTIFICATIONS_INITIALIZED.wireName())
                .jsonrpc("2.0")
                .build();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertNull(proxy.exchange(notification)));
        } finally {
            release.countDown();
        }
    }

    @Test
    void initializeSucceedsWhenInitializedNotificationIsAcceptedWithABody() throws IOException {
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            var request = JsonRpcRequest.builder()
                    .deserialize(JSON_CODEC.createDeserializer(exchange.getRequestBody().readAllBytes()))
                    .build();
            if (request.getId() == null) {
                writeJson(exchange, 202, "{}");
                return;
            }
            var result = McpHttpBinding.isInitialize(request)
                    ? Document.of(Map.of("protocolVersion", Document.of("2025-03-26")))
                    : Document.of("pong");
            writeJson(exchange,
                    200,
                    JSON_CODEC.serializeToString(JsonRpcResponse.builder()
                            .jsonrpc("2.0")
                            .id(request.getId())
                            .result(result)
                            .build()));
        });

        var protocol = BuiltInProtocols.protocol(KnownProtocolVersion.V2025_06_18);
        assertDoesNotThrow(() -> proxy.initialize(
                ignored -> {},
                ignored -> {},
                JsonRpcRequest.builder()
                        .method(McpMethod.Standard.INITIALIZE.wireName())
                        .id(Document.of(1))
                        .jsonrpc("2.0")
                        .params(Document.of(Map.of(
                                "protocolVersion",
                                Document.of(protocol.id().identifier()))))
                        .build(),
                protocol));

        var response = proxy.exchange(JsonRpcRequest.builder()
                .method(McpMethod.Standard.PING.wireName())
                .id(Document.of(2))
                .jsonrpc("2.0")
                .build());
        assertEquals("pong", response.getResult().asString());
    }

    @Test
    void testRpcHttpError() throws IOException {
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            exchange.sendResponseHeaders(500, 0);
            exchange.close();
        });

        JsonRpcRequest request = JsonRpcRequest.builder()
                .method("test/method")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build();

        JsonRpcResponse response = proxy.exchange(request);

        assertNotNull(response);
        assertNotNull(response.getError());
        assertEquals(1, response.getId().asInteger());
        assertEquals(-32000, response.getError().getCode());
        assertTrue(response.getError().getMessage().contains("HTTP 500"));
    }

    @Test
    void testLargeTextErrorBodyIsNotBuffered() throws Exception {
        var handler = new StreamingBodyHandler(500, "text/plain", "", "A");
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", handler);

        var response = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> proxy.exchange(rpcRequest()));

        var message = response.getError().getMessage();
        assertEquals(UPSTREAM_HTTP_ERROR_CODE, response.getError().getCode());
        assertEquals("HTTP 500: " + "A".repeat(200) + " (truncated)", message);
        handler.assertStoppedEarly();
    }

    @Test
    void testLargeJsonErrorBodyIsNotBuffered() throws Exception {
        var handler = new StreamingBodyHandler(500, "application/json", "{\"jsonrpc\":\"2.0\",\"error\":\"", "A");
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", handler);

        var response = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> proxy.exchange(rpcRequest()));

        assertEquals(1, response.getId().asInteger());
        assertEquals(UPSTREAM_HTTP_ERROR_CODE, response.getError().getCode());
        assertEquals("HTTP 500: Error response exceeds 65536 bytes", response.getError().getMessage());
        handler.assertStoppedEarly();
    }

    @Test
    void testLargeSuccessfulJsonBodyIsNotBuffered() throws Exception {
        var handler =
                new StreamingBodyHandler(200,
                        "application/json",
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"",
                        "A",
                        StreamingBodyHandler.LARGE_MAX_STREAMED_BYTES);
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", handler);

        var response = assertTimeoutPreemptively(Duration.ofSeconds(30), () -> proxy.exchange(rpcRequest()));

        assertEquals(1, response.getId().asInteger());
        assertEquals(UPSTREAM_HTTP_ERROR_CODE, response.getError().getCode());
        assertEquals("HTTP 200: Response body exceeds 16777216 bytes", response.getError().getMessage());
        handler.assertStoppedEarly();
    }

    @Test
    void testLongSseLineIsNotBuffered() throws Exception {
        var handler = new StreamingBodyHandler(200,
                "text/event-stream",
                "data: ",
                "A",
                StreamingBodyHandler.LARGE_MAX_STREAMED_BYTES);
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", handler);

        var response = assertTimeoutPreemptively(Duration.ofSeconds(30), () -> proxy.exchange(rpcRequest()));

        assertEquals(-32001, response.getError().getCode());
        assertEquals("SSE parsing error: SSE line exceeds 16777216 characters", response.getError().getMessage());
        handler.assertStoppedEarly();
    }

    @Test
    void testLargeSseEventIsNotBuffered() throws Exception {
        var handler = new StreamingBodyHandler(200,
                "text/event-stream",
                "",
                "data: " + "A".repeat(100) + "\n",
                StreamingBodyHandler.LARGE_MAX_STREAMED_BYTES);
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", handler);

        var response = assertTimeoutPreemptively(Duration.ofSeconds(30), () -> proxy.exchange(rpcRequest()));

        assertEquals(-32001, response.getError().getCode());
        assertEquals("SSE parsing error: SSE event exceeds 16777216 characters", response.getError().getMessage());
        handler.assertStoppedEarly();
    }

    @Test
    void expiredSessionWithALargeNotFoundBodyIsStillRecovered() throws Exception {
        var handler = new RecoveringSessionHandler(true);
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", handler);

        var protocol = BuiltInProtocols.protocol(KnownProtocolVersion.V2025_11_25);
        proxy.initialize(
                ignored -> {},
                ignored -> {},
                JsonRpcRequest.builder()
                        .method(McpMethod.Standard.INITIALIZE.wireName())
                        .id(Document.of(1))
                        .jsonrpc("2.0")
                        .params(Document.of(Map.of(
                                "protocolVersion",
                                Document.of(protocol.id().identifier()))))
                        .build(),
                protocol);

        var response = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> proxy.exchange(JsonRpcRequest.builder()
                        .method(McpMethod.Standard.PING.wireName())
                        .id(Document.of(2))
                        .jsonrpc("2.0")
                        .build()));

        assertEquals("recovered", response.getResult().asString());
        assertEquals(2, handler.initializeCount.get());
        handler.notFoundBody.assertStoppedEarly();
    }

    @Test
    void testBuilderRejectsInvalidMaxResponseBodyBytes() {
        for (int invalid : new int[] {0, -1, Integer.MAX_VALUE - 7, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class,
                    () -> HttpMcpClient.builder().endpoint(serverUrl).maxResponseBodyBytes(invalid).build(),
                    "accepted " + invalid);
        }
        assertDoesNotThrow(
                () -> HttpMcpClient.builder().endpoint(serverUrl).maxResponseBodyBytes(Integer.MAX_VALUE - 8).build());
    }

    @Test
    void testMaxResponseBodyBytesLimitsJsonResponses() throws IOException {
        var smallResult = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"" + "a".repeat(900) + "\"}";
        var largeResult = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"" + "a".repeat(2048) + "\"}";
        var chunked = new AtomicBoolean();
        var body = new AtomicReference<String>();
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            exchange.getRequestBody().readAllBytes();
            var bytes = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, chunked.get() ? 0 : bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        var limited = HttpMcpClient.builder().endpoint(serverUrl).maxResponseBodyBytes(1024).build();

        for (boolean isChunked : new boolean[] {false, true}) {
            chunked.set(isChunked);
            body.set(largeResult);
            var error = limited.exchange(rpcRequest()).getError();
            assertNotNull(error, "chunked=" + isChunked);
            assertEquals("HTTP 200: Response body exceeds 1024 bytes", error.getMessage());

            body.set(smallResult);
            assertEquals("a".repeat(900), limited.exchange(rpcRequest()).getResult().asString());
        }
        limited.close();
    }

    @Test
    void testMaxResponseBodyBytesLimitsSseLines() throws Exception {
        var handler = new StreamingBodyHandler(200, "text/event-stream", "data: ", "A");
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", handler);
        var limited = HttpMcpClient.builder().endpoint(serverUrl).maxResponseBodyBytes(1024).build();

        var response = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> limited.exchange(rpcRequest()));

        assertEquals("SSE parsing error: SSE line exceeds 1024 characters", response.getError().getMessage());
        handler.assertStoppedEarly();
        limited.close();
    }

    @Test
    void testMaxResponseBodyBytesLimitsSseEvents() throws Exception {
        var handler = new StreamingBodyHandler(200, "text/event-stream", "", "data: " + "A".repeat(100) + "\n");
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", handler);
        var limited = HttpMcpClient.builder().endpoint(serverUrl).maxResponseBodyBytes(1024).build();

        var response = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> limited.exchange(rpcRequest()));

        assertEquals("SSE parsing error: SSE event exceeds 1024 characters", response.getError().getMessage());
        handler.assertStoppedEarly();
        limited.close();
    }

    @Test
    void testSseWithinMaxResponseBodyBytesStillWorks() throws IOException {
        var json = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"" + "a".repeat(900) + "\"}";
        serveSse(": " + "c".repeat(1000) + "\r\nevent: message\r\ndata: " + json + "\r\n\r\n");
        var limited = HttpMcpClient.builder().endpoint(serverUrl).maxResponseBodyBytes(1024).build();

        assertEquals("a".repeat(900), limited.exchange(rpcRequest()).getResult().asString());
        limited.close();
    }

    private void serveSse(String body) {
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                output.write(body.getBytes(StandardCharsets.UTF_8));
            }
        });
    }

    private static JsonRpcRequest rpcRequest() {
        return JsonRpcRequest.builder()
                .method("test/method")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build();
    }

    private static final int UPSTREAM_HTTP_ERROR_CODE = -32000;

    /**
     * Answers with a chunked body of a fixed maximum size: a prefix, then a repeated pattern. A client
     * that bounds its reads closes the connection long before the whole body is written.
     */
    private static final class StreamingBodyHandler implements HttpHandler {
        private static final long DEFAULT_MAX_STREAMED_BYTES = 32L * 1024 * 1024;
        // Larger than the client's default 16 MiB limit plus what the socket and reader buffers hold.
        private static final long LARGE_MAX_STREAMED_BYTES = 128L * 1024 * 1024;

        private final int status;
        private final long maxStreamedBytes;
        private final String contentType;
        private final byte[] prefix;
        private final byte[] chunk;
        private final AtomicBoolean completed = new AtomicBoolean();
        private final CountDownLatch done = new CountDownLatch(1);

        StreamingBodyHandler(int status, String contentType, String prefix, String pattern) {
            this(status, contentType, prefix, pattern, DEFAULT_MAX_STREAMED_BYTES);
        }

        StreamingBodyHandler(int status, String contentType, String prefix, String pattern, long maxStreamedBytes) {
            this.status = status;
            this.maxStreamedBytes = maxStreamedBytes;
            this.contentType = contentType;
            this.prefix = prefix.getBytes(StandardCharsets.UTF_8);
            this.chunk = pattern.repeat(Math.max(1, 64 * 1024 / pattern.length())).getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            exchange.getRequestBody().readAllBytes();
            stream(exchange);
        }

        void stream(HttpExchange exchange) throws IOException {
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(status, 0);
            try (var output = exchange.getResponseBody()) {
                output.write(prefix);
                long sent = prefix.length;
                while (sent < maxStreamedBytes) {
                    output.write(chunk);
                    sent += chunk.length;
                }
                output.flush();
                completed.set(true);
            } catch (IOException ignored) {
                // The client closed the connection.
            } finally {
                done.countDown();
                exchange.close();
            }
        }

        void assertStoppedEarly() throws InterruptedException {
            assertTrue(done.await(10, TimeUnit.SECONDS), "server did not finish writing");
            assertFalse(completed.get(), "client read the whole " + maxStreamedBytes + " byte body");
        }
    }

    @Test
    void testStartAndShutdown() {
        assertDoesNotThrow(() -> {
            proxy.start();
            proxy.close();
        });
    }

    @Test
    void testRequestsGzipAndDecodesGzipJsonResponse() {
        var acceptEncoding = new AtomicReference<String>();
        useGzipHandler(acceptEncoding, "application/json", "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"gzipped\"}");

        JsonRpcResponse response = proxy.exchange(JsonRpcRequest.builder()
                .method("test/method")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build());

        assertEquals("gzip", acceptEncoding.get());
        assertEquals("gzipped", response.getResult().asString());
    }

    @Test
    void testDecodesGzipSseResponse() {
        useGzipHandler(
                new AtomicReference<>(),
                "text/event-stream",
                "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"gzipped stream\"}\n\n");

        JsonRpcResponse response = proxy.exchange(JsonRpcRequest.builder()
                .method("test/streaming")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build());

        assertEquals("gzipped stream", response.getResult().asString());
    }

    @Test
    void testCorruptGzipResponseFailsTheExchange() {
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "not gzip".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });

        var e = assertThrows(McpRemoteException.class,
                () -> proxy.exchange(JsonRpcRequest.builder()
                        .method("test/method")
                        .id(Document.of(1))
                        .jsonrpc("2.0")
                        .build()));

        assertInstanceOf(ZipException.class, e.getCause());
    }

    @Test
    void testDecodesGzipErrorResponse() {
        useGzipHandler(
                new AtomicReference<>(),
                400,
                "application/json",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32602,\"message\":\"bad params\"}}");

        JsonRpcResponse response = proxy.exchange(JsonRpcRequest.builder()
                .method("test/method")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build());

        assertEquals(-32602, response.getError().getCode());
        assertEquals("bad params", response.getError().getMessage());
    }

    @Test
    void testNotificationAcceptsEmptyGzipEncodedResponse() {
        useEmptyGzipEncodedHandler(202);

        var notification = JsonRpcRequest.builder()
                .method(McpMethod.Standard.NOTIFICATIONS_INITIALIZED.wireName())
                .jsonrpc("2.0")
                .build();

        assertNull(proxy.exchange(notification));
    }

    @Test
    void testRpcAcceptsEmptyGzipEncodedResponse() {
        useEmptyGzipEncodedHandler(200);

        assertNull(proxy.exchange(JsonRpcRequest.builder()
                .method("test/method")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build()));
    }

    @Test
    void testDecodesStackedEncodingsInOneHeader() {
        useStackedGzipHandler(List.of("gzip, identity, gzip"), 2);

        assertEquals("stacked", exchangeForResult());
    }

    @Test
    void testDecodesStackedEncodingsInRepeatedHeaders() {
        useStackedGzipHandler(List.of("gzip", "gzip"), 2);

        assertEquals("stacked", exchangeForResult());
    }

    @Test
    void testLeavesResponseWithAnUnsupportedEncodingUndecoded() {
        useStackedGzipHandler(List.of("unsupported, gzip"), 1);

        var e = assertThrows(McpRemoteException.class, this::exchangeForResult);

        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            assertFalse(cause instanceof ZipException, "the body must not be decoded: " + cause);
        }
    }

    private String exchangeForResult() {
        return proxy.exchange(JsonRpcRequest.builder()
                .method("test/method")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build()).getResult().asString();
    }

    private void useStackedGzipHandler(List<String> contentEncodings, int gzipPasses) {
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"stacked\"}".getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < gzipPasses; i++) {
                var compressed = new ByteArrayOutputStream();
                try (var gzip = new GZIPOutputStream(compressed)) {
                    gzip.write(body);
                }
                body = compressed.toByteArray();
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            for (var encoding : contentEncodings) {
                exchange.getResponseHeaders().add("Content-Encoding", encoding);
            }
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
    }

    @Test
    void testPluginInterceptorsModifyRequestsAndResponses() throws IOException {
        var receivedHeader = new AtomicReference<String>();
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            receivedHeader.set(exchange.getRequestHeaders().getFirst("X-Plugin"));
            exchange.getRequestBody().readAllBytes();
            writeJson(exchange, 200, "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"ok\"}");
        });
        var operations = new CopyOnWriteArrayList<String>();
        ClientPlugin plugin = new ClientPlugin() {
            @Override
            public void configureClient(ClientConfig.Builder config) {
                config.addInterceptor(new ClientInterceptor() {
                    @Override
                    public <RequestT> RequestT modifyBeforeSigning(RequestHook<?, ?, RequestT> hook) {
                        operations.add(hook.operation().schema().id().toString());
                        var req = ((HttpRequest) hook.request()).toModifiableCopy()
                                .setHeader("X-Plugin", "applied")
                                .toUnmodifiable();
                        return hook.asRequestType(req);
                    }

                    @Override
                    public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {
                        operations.add("status " + ((HttpResponse) hook.response()).statusCode());
                    }
                });
            }
        };
        try (var client = HttpMcpClient.builder().endpoint(serverUrl).addPlugin(plugin).build()) {
            var response = client.exchange(JsonRpcRequest.builder()
                    .method("test/method")
                    .id(Document.of(1))
                    .jsonrpc("2.0")
                    .build());

            assertEquals("ok", response.getResult().asString());
        }
        assertEquals("applied", receivedHeader.get());
        assertEquals(List.of("smithy.mcp#JsonRpc", "status 200"), operations);
    }

    @Test
    void testBuilderCanBeCreatedWithItsConstructor() {
        useGzipHandler(new AtomicReference<>(), "application/json", "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"ok\"}");

        try (var client = new HttpMcpClient.Builder().endpoint(serverUrl).build()) {
            assertEquals("ok",
                    client.exchange(JsonRpcRequest.builder()
                            .method("test/method")
                            .id(Document.of(1))
                            .jsonrpc("2.0")
                            .build()).getResult().asString());
        }
    }

    @Test
    void testShortGzipNotificationBodyIsReadSoTheConnectionIsReused() {
        var clientPorts = ConcurrentHashMap.<Integer>newKeySet();
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            clientPorts.add(exchange.getRemoteAddress().getPort());
            exchange.getRequestBody().readAllBytes();
            var compressed = new ByteArrayOutputStream();
            try (var gzip = new GZIPOutputStream(compressed)) {
                gzip.write("{}".getBytes(StandardCharsets.UTF_8));
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(202, compressed.size());
            try (OutputStream os = exchange.getResponseBody()) {
                compressed.writeTo(os);
            }
        });
        var notification = JsonRpcRequest.builder()
                .method(McpMethod.Standard.NOTIFICATIONS_INITIALIZED.wireName())
                .jsonrpc("2.0")
                .build();

        for (int i = 0; i < 3; i++) {
            assertNull(proxy.exchange(notification));
        }

        assertEquals(1, clientPorts.size(), "each notification used a new connection: " + clientPorts);
    }

    @Test
    void testAddedResponseDecompressionPluginReplacesTheDefault() {
        useGzipHandler(new AtomicReference<>(), "application/json", "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"ok\"}");

        try (var client = HttpMcpClient.builder()
                .endpoint(serverUrl)
                .addPlugin(new ResponseDecompressionPlugin(10))
                .build()) {
            var e = assertThrows(McpRemoteException.class,
                    () -> client.exchange(JsonRpcRequest.builder()
                            .method("test/method")
                            .id(Document.of(1))
                            .jsonrpc("2.0")
                            .build()));

            var messages = new ArrayList<String>();
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                messages.add(cause.getMessage());
            }
            assertTrue(messages.contains("Decompressed response body exceeds 10 bytes"), messages.toString());
        }
    }

    @Test
    void testGzipBombIsCutOffAtMaxResponseBodyBytes() throws IOException {
        var compressed = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(compressed)) {
            gzip.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"".getBytes(StandardCharsets.UTF_8));
            var spaces = " ".repeat(1024 * 1024).getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < 64; i++) {
                gzip.write(spaces);
            }
            gzip.write("\"}".getBytes(StandardCharsets.UTF_8));
        }
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(200, compressed.size());
            try (OutputStream os = exchange.getResponseBody()) {
                compressed.writeTo(os);
            }
        });

        try (var limited = HttpMcpClient.builder().endpoint(serverUrl).maxResponseBodyBytes(1024).build()) {
            var response = limited.exchange(JsonRpcRequest.builder()
                    .method("test/method")
                    .id(Document.of(1))
                    .jsonrpc("2.0")
                    .build());

            assertEquals(UPSTREAM_HTTP_ERROR_CODE, response.getError().getCode());
            assertEquals("HTTP 200: Response body exceeds 1024 bytes", response.getError().getMessage());
        }
    }

    @Test
    void testInterceptorHooksRunInPipelineOrder() {
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            exchange.getRequestBody().readAllBytes();
            writeJson(exchange, 200, "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"ok\"}");
        });
        var recorder = new RecordingInterceptor();

        try (var client = HttpMcpClient.builder().endpoint(serverUrl).addPlugin(recorder.plugin()).build()) {
            assertEquals("ok", client.exchange(rpcRequest("test/method")).getResult().asString());
        }

        assertEquals(List.of(
                "readBeforeExecution",
                "modifyBeforeSerialization",
                "readBeforeSerialization",
                "readAfterSerialization",
                "modifyBeforeRetryLoop",
                "readBeforeAttempt",
                "modifyBeforeSigning",
                "readBeforeSigning",
                "readAfterSigning",
                "modifyBeforeTransmit",
                "readBeforeTransmit",
                "readAfterTransmit",
                "modifyBeforeDeserialization",
                "readBeforeDeserialization",
                "readAfterDeserialization",
                "modifyBeforeAttemptCompletion",
                "readAfterAttempt",
                "modifyBeforeCompletion",
                "readAfterExecution"), recorder.hooks);
        assertEquals(List.of(), recorder.errors);
    }

    @Test
    void testInterceptorsModifyTheJsonRpcInputAndOutput() {
        var receivedMethod = new AtomicReference<String>();
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            var request = JsonRpcRequest.builder()
                    .deserialize(JSON_CODEC.createDeserializer(exchange.getRequestBody().readAllBytes()))
                    .build();
            receivedMethod.set(request.getMethod());
            writeJson(exchange, 200, "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"from server\"}");
        });
        ClientPlugin plugin = config -> config.addInterceptor(new ClientInterceptor() {
            @Override
            public <I extends SerializableStruct> I modifyBeforeSerialization(InputHook<I, ?> hook) {
                return hook.asInputType(rpcRequest("changed/method"));
            }

            @Override
            public <O extends SerializableStruct> O modifyBeforeCompletion(
                    OutputHook<?, O, ?, ?> hook,
                    RuntimeException error
            ) {
                return hook.asOutputType(JsonRpcResponse.builder()
                        .jsonrpc("2.0")
                        .id(Document.of(1))
                        .result(Document.of("from interceptor"))
                        .build());
            }
        });

        try (var client = HttpMcpClient.builder().endpoint(serverUrl).addPlugin(plugin).build()) {
            assertEquals("from interceptor", client.exchange(rpcRequest("test/method")).getResult().asString());
        }
        assertEquals("changed/method", receivedMethod.get());
    }

    @Test
    void testTransportFailureRunsTheCompletionHooksWithTheError() {
        var recorder = new RecordingInterceptor();
        var failingTransport = new ClientTransport<HttpRequest, HttpResponse>() {
            @Override
            public HttpResponse send(Context context, HttpRequest request) {
                throw new IllegalStateException("connection refused");
            }

            @Override
            public MessageExchange<HttpRequest, HttpResponse> messageExchange() {
                return HttpMessageExchange.INSTANCE;
            }
        };

        try (var client = HttpMcpClient.builder()
                .endpoint(serverUrl)
                .transport(failingTransport)
                .addPlugin(recorder.plugin())
                .build()) {
            var e = assertThrows(McpRemoteException.class, () -> client.exchange(rpcRequest("test/method")));

            assertEquals("connection refused", e.getCause().getMessage());
        }
        assertEquals(List.of(
                "readBeforeExecution",
                "modifyBeforeSerialization",
                "readBeforeSerialization",
                "readAfterSerialization",
                "modifyBeforeRetryLoop",
                "readBeforeAttempt",
                "modifyBeforeSigning",
                "readBeforeSigning",
                "readAfterSigning",
                "modifyBeforeTransmit",
                "readBeforeTransmit",
                "modifyBeforeAttemptCompletion",
                "readAfterAttempt",
                "modifyBeforeCompletion",
                "readAfterExecution"), recorder.hooks);
        assertEquals(List.of(
                "modifyBeforeAttemptCompletion: connection refused",
                "readAfterAttempt: connection refused",
                "modifyBeforeCompletion: connection refused",
                "readAfterExecution: connection refused"), recorder.errors);
    }

    private static JsonRpcRequest rpcRequest(String method) {
        return JsonRpcRequest.builder()
                .method(method)
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build();
    }

    /**
     * Records the name of each hook it runs and, for the completion hooks, the error it was given.
     */
    private static final class RecordingInterceptor implements ClientInterceptor {
        private final List<String> hooks = new CopyOnWriteArrayList<>();
        private final List<String> errors = new CopyOnWriteArrayList<>();

        ClientPlugin plugin() {
            return config -> config.addInterceptor(this);
        }

        private void record(String hook, RuntimeException error) {
            hooks.add(hook);
            if (error != null) {
                errors.add(hook + ": " + error.getCause().getMessage());
            }
        }

        @Override
        public void readBeforeExecution(InputHook<?, ?> hook) {
            record("readBeforeExecution", null);
        }

        @Override
        public <I extends SerializableStruct> I modifyBeforeSerialization(InputHook<I, ?> hook) {
            record("modifyBeforeSerialization", null);
            return hook.input();
        }

        @Override
        public void readBeforeSerialization(InputHook<?, ?> hook) {
            record("readBeforeSerialization", null);
        }

        @Override
        public void readAfterSerialization(RequestHook<?, ?, ?> hook) {
            record("readAfterSerialization", null);
        }

        @Override
        public <RequestT> RequestT modifyBeforeRetryLoop(RequestHook<?, ?, RequestT> hook) {
            record("modifyBeforeRetryLoop", null);
            return hook.request();
        }

        @Override
        public void readBeforeAttempt(RequestHook<?, ?, ?> hook) {
            record("readBeforeAttempt", null);
        }

        @Override
        public <RequestT> RequestT modifyBeforeSigning(RequestHook<?, ?, RequestT> hook) {
            record("modifyBeforeSigning", null);
            return hook.request();
        }

        @Override
        public void readBeforeSigning(RequestHook<?, ?, ?> hook) {
            record("readBeforeSigning", null);
        }

        @Override
        public void readAfterSigning(RequestHook<?, ?, ?> hook) {
            record("readAfterSigning", null);
        }

        @Override
        public <RequestT> RequestT modifyBeforeTransmit(RequestHook<?, ?, RequestT> hook) {
            record("modifyBeforeTransmit", null);
            return hook.request();
        }

        @Override
        public void readBeforeTransmit(RequestHook<?, ?, ?> hook) {
            record("readBeforeTransmit", null);
        }

        @Override
        public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {
            record("readAfterTransmit", null);
        }

        @Override
        public <ResponseT> ResponseT modifyBeforeDeserialization(ResponseHook<?, ?, ?, ResponseT> hook) {
            record("modifyBeforeDeserialization", null);
            return hook.response();
        }

        @Override
        public void readBeforeDeserialization(ResponseHook<?, ?, ?, ?> hook) {
            record("readBeforeDeserialization", null);
        }

        @Override
        public void readAfterDeserialization(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {
            record("readAfterDeserialization", error);
        }

        @Override
        public <O extends SerializableStruct> O modifyBeforeAttemptCompletion(
                OutputHook<?, O, ?, ?> hook,
                RuntimeException error
        ) {
            record("modifyBeforeAttemptCompletion", error);
            return hook.forward(error);
        }

        @Override
        public void readAfterAttempt(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {
            record("readAfterAttempt", error);
        }

        @Override
        public <O extends SerializableStruct> O modifyBeforeCompletion(
                OutputHook<?, O, ?, ?> hook,
                RuntimeException error
        ) {
            record("modifyBeforeCompletion", error);
            return hook.forward(error);
        }

        @Override
        public void readAfterExecution(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {
            record("readAfterExecution", error);
        }
    }

    private void useEmptyGzipEncodedHandler(int status) {
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
    }

    private void useGzipHandler(AtomicReference<String> acceptEncoding, String contentType, String body) {
        useGzipHandler(acceptEncoding, 200, contentType, body);
    }

    private void useGzipHandler(
            AtomicReference<String> acceptEncoding,
            int status,
            String contentType,
            String body
    ) {
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            acceptEncoding.set(exchange.getRequestHeaders().getFirst("Accept-Encoding"));
            exchange.getRequestBody().readAllBytes();
            var compressed = new ByteArrayOutputStream();
            try (var gzip = new GZIPOutputStream(compressed)) {
                gzip.write(body.getBytes(StandardCharsets.UTF_8));
            }
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(status, compressed.size());
            try (OutputStream os = exchange.getResponseBody()) {
                compressed.writeTo(os);
            }
        });
    }

    @Test
    void testSseStreamingResponse() throws IOException {
        // Set up SSE handler
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", new SseStreamingHandler());

        JsonRpcRequest request = JsonRpcRequest.builder()
                .method("test/streaming")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build();

        JsonRpcResponse response = proxy.exchange(request);

        assertNotNull(response);
        assertEquals("2.0", response.getJsonrpc());
        assertEquals(1, response.getId().asInteger());
        assertEquals("final result", response.getResult().asString());
    }

    @Test
    void testSseIgnoresResponsesForOtherRequestIds() throws IOException {
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", new SseMismatchedResponseHandler());

        var response = proxy.exchange(JsonRpcRequest.builder()
                .method("test/streaming")
                .id(Document.of(BigInteger.ONE))
                .jsonrpc("2.0")
                .build());

        assertNotNull(response);
        assertEquals(BigInteger.ONE, response.getId().asBigInteger());
        assertEquals("matching result", response.getResult().asString());
    }

    @Test
    void testSseStreamingWithNotifications() throws IOException {
        // Track notifications
        final JsonRpcRequest[] capturedNotification = {null};

        // Set up SSE handler
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", new SseStreamingWithNotificationsHandler());

        // Initialize proxy with notification consumer
        JsonRpcRequest initRequest = JsonRpcRequest.builder()
                .method("initialize")
                .id(Document.of(0))
                .jsonrpc("2.0")
                .build();

        proxy.initialize(
                notification -> {}, // Old-style consumer (not used)
                notification -> capturedNotification[0] = notification, // Request notification consumer
                initRequest,
                BuiltInProtocols.protocol(ProtocolVersion.defaultVersion()));

        JsonRpcRequest request = JsonRpcRequest.builder()
                .method("test/streaming")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build();

        JsonRpcResponse response = proxy.exchange(request);

        // Verify final response
        assertNotNull(response);
        assertEquals("2.0", response.getJsonrpc());
        assertEquals(1, response.getId().asInteger());
        assertEquals("final result", response.getResult().asString());

        // Verify notification was captured (notifications don't have an id field)
        assertNotNull(capturedNotification[0]);
        assertNull(capturedNotification[0].getId());
    }

    @Test
    void testSseNotificationsAreDeliveredBeforeTheFinalResponse() throws IOException {
        var notificationObserved = new CountDownLatch(1);
        var observedBeforeFinal = new AtomicBoolean();

        mockServer.removeContext("/mcp");
        mockServer.createContext(
                "/mcp",
                new LiveSseNotificationHandler(notificationObserved, observedBeforeFinal));

        var initRequest = JsonRpcRequest.builder()
                .method(McpMethod.Standard.INITIALIZE.wireName())
                .id(Document.of(0))
                .jsonrpc("2.0")
                .build();
        proxy.initialize(
                ignored -> {},
                ignored -> notificationObserved.countDown(),
                initRequest,
                BuiltInProtocols.protocol(ProtocolVersion.defaultVersion()));

        var response = proxy.exchange(JsonRpcRequest.builder()
                .method("test/streaming")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build());

        assertEquals("final result", response.getResult().asString());
        assertTrue(observedBeforeFinal.get());
    }

    @Test
    void testSseStreamingWithoutFinalResponse() throws IOException {
        // Set up SSE handler that doesn't send a final response
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", new SseStreamingNoFinalResponseHandler());

        JsonRpcRequest request = JsonRpcRequest.builder()
                .method("test/streaming")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build();

        JsonRpcResponse response = proxy.exchange(request);

        // Should return an error response
        assertNotNull(response);
        assertNotNull(response.getError());
        assertEquals(-32001, response.getError().getCode());
        assertTrue(response.getError().getMessage().contains("SSE parsing error"));
    }

    @Test
    void testSseStreamingMalformedJson() throws IOException {
        // Set up SSE handler with malformed JSON
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", new SseMalformedJsonHandler());

        JsonRpcRequest request = JsonRpcRequest.builder()
                .method("test/streaming")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build();

        JsonRpcResponse response = proxy.exchange(request);

        // Should return an error response
        assertNotNull(response);
        assertNotNull(response.getError());
        assertEquals(-32001, response.getError().getCode());
    }

    @Test
    void testSseStreamingWithMethodInToolResponse() throws IOException {
        // This tests the bug fix where tool responses containing "method" in their data
        // were incorrectly classified as notifications
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", new SseToolResponseWithMethodHandler());

        JsonRpcRequest request = JsonRpcRequest.builder()
                .method("tools/call")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .build();

        JsonRpcResponse response = proxy.exchange(request);

        // Should correctly parse as a response, not a notification
        assertNotNull(response);
        assertEquals("2.0", response.getJsonrpc());
        assertEquals(1, response.getId().asInteger());
        assertNotNull(response.getResult());

        // The result should contain the tool response with "method" in it
        Document result = response.getResult();
        assertTrue(result.isType(ShapeType.STRUCTURE) || result.isType(ShapeType.MAP));
        Document content = result.asStringMap().get("content");
        assertNotNull(content);
        assertTrue(content.asString().contains("method"));
    }

    @Test
    void testSessionIdHandling() throws IOException {
        // Set up handler that returns and expects session ID
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", new SessionIdHandler());

        // First request - should be initialize to receive session ID
        JsonRpcRequest request1 = JsonRpcRequest.builder()
                .method("initialize")
                .id(Document.of(1))
                .jsonrpc("2.0")
                .params(Document.of(Map.of(
                        "protocolVersion",
                        Document.of("2024-11-05"),
                        "capabilities",
                        Document.of(Map.of()),
                        "clientInfo",
                        Document.of(Map.of(
                                "name",
                                Document.of("test-client"),
                                "version",
                                Document.of("1.0.0"))))))
                .build();

        JsonRpcResponse response1 = proxy.exchange(request1);

        assertNotNull(response1);
        assertEquals("session-created", response1.getResult().asString());

        // Second request - should include session ID
        JsonRpcRequest request2 = JsonRpcRequest.builder()
                .method("test/method")
                .id(Document.of(2))
                .jsonrpc("2.0")
                .build();

        JsonRpcResponse response2 = proxy.exchange(request2);

        assertNotNull(response2);
        assertEquals("session-valid", response2.getResult().asString());
    }

    @Test
    void expiredSessionIsReinitializedAndTheRequestIsRetried() throws IOException {
        var handler = new RecoveringSessionHandler();
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", handler);

        var protocol = BuiltInProtocols.protocol(KnownProtocolVersion.V2025_11_25);
        proxy.initialize(
                ignored -> {},
                ignored -> {},
                JsonRpcRequest.builder()
                        .method(McpMethod.Standard.INITIALIZE.wireName())
                        .id(Document.of(1))
                        .jsonrpc("2.0")
                        .params(Document.of(Map.of(
                                "protocolVersion",
                                Document.of(protocol.id().identifier()))))
                        .build(),
                protocol);

        var response = proxy.exchange(JsonRpcRequest.builder()
                .method(McpMethod.Standard.PING.wireName())
                .id(Document.of(2))
                .jsonrpc("2.0")
                .build());

        assertEquals("recovered", response.getResult().asString());
        assertEquals(2, handler.initializeCount.get());
    }

    @Test
    void concurrentStaleSessionResponsesShareOneRecovery() throws Exception {
        var handler = new ConcurrentRecoveringSessionHandler();
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", handler);

        var protocol = BuiltInProtocols.protocol(KnownProtocolVersion.V2025_11_25);
        proxy.initialize(
                ignored -> {},
                ignored -> {},
                JsonRpcRequest.builder()
                        .method(McpMethod.Standard.INITIALIZE.wireName())
                        .id(Document.of(1))
                        .jsonrpc("2.0")
                        .params(Document.of(Map.of(
                                "protocolVersion",
                                Document.of(protocol.id().identifier()))))
                        .build(),
                protocol);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> proxy.exchange(JsonRpcRequest.builder()
                    .method(McpMethod.Standard.PING.wireName())
                    .id(Document.of(2))
                    .jsonrpc("2.0")
                    .build()));
            var second = executor.submit(() -> proxy.exchange(JsonRpcRequest.builder()
                    .method(McpMethod.Standard.PING.wireName())
                    .id(Document.of(3))
                    .jsonrpc("2.0")
                    .build()));

            assertEquals("recovered", first.get().getResult().asString());
            assertEquals("recovered", second.get().getResult().asString());
        }
        assertEquals(2, handler.initializeCount.get());
        assertEquals(2, handler.recoveredRequestCount.get());
    }

    private static class SseStreamingHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String sseResponse = "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"final result\"}\n\n";

            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, sseResponse.getBytes(StandardCharsets.UTF_8).length);

            try (OutputStream os = exchange.getResponseBody()) {
                os.write(sseResponse.getBytes(StandardCharsets.UTF_8));
            } finally {
                exchange.close();
            }
        }
    }

    private static final class RecoveringSessionHandler implements HttpHandler {
        private final AtomicInteger initializeCount = new AtomicInteger();
        private final StreamingBodyHandler notFoundBody;

        RecoveringSessionHandler() {
            this(false);
        }

        RecoveringSessionHandler(boolean largeNotFoundBody) {
            this.notFoundBody = largeNotFoundBody
                    ? new StreamingBodyHandler(404, "text/plain", "", "A")
                    : null;
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            var request = JsonRpcRequest.builder()
                    .deserialize(JSON_CODEC.createDeserializer(exchange.getRequestBody().readAllBytes()))
                    .build();
            if (McpMethod.Standard.NOTIFICATIONS_INITIALIZED.wireName().equals(request.getMethod())) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }

            if (McpHttpBinding.isInitialize(request)) {
                var count = initializeCount.incrementAndGet();
                exchange.getResponseHeaders().set("Mcp-Session-Id", "session-" + count);
                writeResponse(
                        exchange,
                        request.getId(),
                        Document.of(Map.of(
                                "protocolVersion",
                                Document.of(KnownProtocolVersion.V2025_11_25.identifier()))));
                return;
            }

            var sessionId = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
            if ("session-1".equals(sessionId) && notFoundBody != null) {
                notFoundBody.stream(exchange);
                return;
            }
            if ("session-1".equals(sessionId)) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            writeResponse(exchange, request.getId(), Document.of("recovered"));
        }

        private void writeResponse(
                HttpExchange exchange,
                Document id,
                Document result
        ) throws IOException {
            var body = JSON_CODEC.serializeToString(JsonRpcResponse.builder()
                    .jsonrpc("2.0")
                    .id(id)
                    .result(result)
                    .build()).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            } finally {
                exchange.close();
            }
        }
    }

    private static final class ConcurrentRecoveringSessionHandler implements HttpHandler {
        private final AtomicInteger initializeCount = new AtomicInteger();
        private final AtomicInteger recoveredRequestCount = new AtomicInteger();
        private final AtomicInteger staleRequestOrder = new AtomicInteger();
        private final CountDownLatch staleRequests = new CountDownLatch(2);
        private final CountDownLatch firstRequestRecovered = new CountDownLatch(1);

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            var request = JsonRpcRequest.builder()
                    .deserialize(JSON_CODEC.createDeserializer(exchange.getRequestBody().readAllBytes()))
                    .build();
            if (McpMethod.Standard.NOTIFICATIONS_INITIALIZED.wireName().equals(request.getMethod())) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }

            if (McpHttpBinding.isInitialize(request)) {
                var count = initializeCount.incrementAndGet();
                exchange.getResponseHeaders().set("Mcp-Session-Id", "session-" + count);
                writeResponse(
                        exchange,
                        request.getId(),
                        Document.of(Map.of(
                                "protocolVersion",
                                Document.of(KnownProtocolVersion.V2025_11_25.identifier()))));
                return;
            }

            var sessionId = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
            if ("session-1".equals(sessionId)) {
                staleRequests.countDown();
                try {
                    assertTrue(staleRequests.await(5, TimeUnit.SECONDS));
                    if (staleRequestOrder.incrementAndGet() > 1) {
                        assertTrue(firstRequestRecovered.await(5, TimeUnit.SECONDS));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted", e);
                }
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }

            assertEquals("session-2", sessionId);
            recoveredRequestCount.incrementAndGet();
            firstRequestRecovered.countDown();
            writeResponse(exchange, request.getId(), Document.of("recovered"));
        }

        private void writeResponse(
                HttpExchange exchange,
                Document id,
                Document result
        ) throws IOException {
            var body = JSON_CODEC.serializeToString(JsonRpcResponse.builder()
                    .jsonrpc("2.0")
                    .id(id)
                    .result(result)
                    .build()).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            } finally {
                exchange.close();
            }
        }
    }

    private static class SseMismatchedResponseHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            var sseResponse = """
                    data: {"jsonrpc":"2.0","id":999,"result":"wrong result"}

                    data: {"jsonrpc":"2.0","id":1,"result":"matching result"}

                    """;

            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            var responseBytes = sseResponse.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, responseBytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(responseBytes);
            } finally {
                exchange.close();
            }
        }
    }

    private static class SseStreamingWithNotificationsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            var request = JsonRpcRequest.builder()
                    .deserialize(JSON_CODEC.createDeserializer(exchange.getRequestBody().readAllBytes()))
                    .build();
            if (request.getId() == null) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }

            StringBuilder sseResponse = new StringBuilder();

            // Send a notification first
            sseResponse.append(
                    "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progress\":50}}\n\n");

            // Then send the final response
            sseResponse.append("data: {\"jsonrpc\":\"2.0\",\"id\":")
                    .append(request.getId().asNumber())
                    .append(",\"result\":\"final result\"}\n\n");

            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            byte[] responseBytes = sseResponse.toString().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, responseBytes.length);

            try (OutputStream os = exchange.getResponseBody()) {
                os.write(responseBytes);
            } finally {
                exchange.close();
            }
        }
    }

    private static class LiveSseNotificationHandler implements HttpHandler {
        private final CountDownLatch notificationObserved;
        private final AtomicBoolean observedBeforeFinal;

        LiveSseNotificationHandler(
                CountDownLatch notificationObserved,
                AtomicBoolean observedBeforeFinal
        ) {
            this.notificationObserved = notificationObserved;
            this.observedBeforeFinal = observedBeforeFinal;
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            var requestBytes = exchange.getRequestBody().readAllBytes();
            var request = JsonRpcRequest.builder()
                    .deserialize(JSON_CODEC.createDeserializer(requestBytes))
                    .build();

            if (McpMethod.Standard.NOTIFICATIONS_INITIALIZED.wireName().equals(request.getMethod())) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            if (McpMethod.Standard.INITIALIZE.wireName().equals(request.getMethod())) {
                writeJsonResponse(exchange, request.getId(), Document.of(Map.of()));
                return;
            }

            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                output.write(("data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\","
                        + "\"params\":{\"progress\":50}}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                output.flush();

                try {
                    observedBeforeFinal.set(notificationObserved.await(2, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }

                output.write(
                        "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"final result\"}\n\n"
                                .getBytes(StandardCharsets.UTF_8));
            } finally {
                exchange.close();
            }
        }

        private void writeJsonResponse(
                HttpExchange exchange,
                Document id,
                Document result
        ) throws IOException {
            var response = JsonRpcResponse.builder()
                    .jsonrpc("2.0")
                    .id(id)
                    .result(result)
                    .build();
            var body = JSON_CODEC.serializeToString(response).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            } finally {
                exchange.close();
            }
        }
    }

    private static class SseStreamingNoFinalResponseHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            // Only send notifications, no final response
            String sseResponse =
                    "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progress\":100}}\n\n";

            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, sseResponse.getBytes(StandardCharsets.UTF_8).length);

            try (OutputStream os = exchange.getResponseBody()) {
                os.write(sseResponse.getBytes(StandardCharsets.UTF_8));
            } finally {
                exchange.close();
            }
        }
    }

    private static class SseMalformedJsonHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String sseResponse = "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":malformed\n\n";

            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, sseResponse.getBytes(StandardCharsets.UTF_8).length);

            try (OutputStream os = exchange.getResponseBody()) {
                os.write(sseResponse.getBytes(StandardCharsets.UTF_8));
            } finally {
                exchange.close();
            }
        }
    }

    private static class SseToolResponseWithMethodHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            // Simulate a tool response that contains "method" in its content
            // This should NOT be classified as a notification because it has an "id" field
            String sseResponse =
                    "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":\"The HTTP method used was POST\",\"isError\":false}}\n\n";

            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, sseResponse.getBytes(StandardCharsets.UTF_8).length);

            try (OutputStream os = exchange.getResponseBody()) {
                os.write(sseResponse.getBytes(StandardCharsets.UTF_8));
            } finally {
                exchange.close();
            }
        }
    }

    @Test
    void testListToolsReturnsAContinuationForTheNextPage() throws IOException {
        // Real wire round-trip: the client must expose nextCursor as a lazy continuation and avoid
        // fetching the second page until that continuation is invoked.
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            try {
                String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonRpcRequest request = JsonRpcRequest.builder()
                        .deserialize(JSON_CODEC.createDeserializer(requestBody.getBytes(StandardCharsets.UTF_8)))
                        .build();
                var params = request.getParams();
                String cursor = params != null && params.getMember("cursor") != null
                        ? params.getMember("cursor").asString()
                        : null;

                var page = ListToolsResult.builder();
                if (cursor == null) {
                    page.tools(List.of(tool("t1"), tool("t2"))).nextCursor("page2");
                } else {
                    page.tools(List.of(tool("t3")));
                }

                JsonRpcResponse response = JsonRpcResponse.builder()
                        .jsonrpc("2.0")
                        .id(request.getId())
                        .result(Document.of(page.build()))
                        .build();
                byte[] body = JSON_CODEC.serializeToString(response).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            } catch (Exception e) {
                exchange.sendResponseHeaders(500, 0);
            } finally {
                exchange.close();
            }
        });

        var first = proxy.listTools();
        assertEquals(List.of("t1", "t2"), first.items().stream().map(ToolInfo::getName).toList());

        var second = first.nextPage().orElseThrow().fetch();
        assertEquals(List.of("t3"), second.items().stream().map(ToolInfo::getName).toList());
    }

    @Test
    void modernListingsUseModernHeadersAndMetadata() throws IOException {
        var protocolHeader = new AtomicReference<String>();
        var methodHeader = new AtomicReference<String>();
        var requestBody = new AtomicReference<JsonRpcRequest>();
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            try {
                protocolHeader.set(exchange.getRequestHeaders().getFirst("MCP-Protocol-Version"));
                methodHeader.set(exchange.getRequestHeaders().getFirst("Mcp-Method"));
                requestBody.set(JsonRpcRequest.builder()
                        .deserialize(JSON_CODEC.createDeserializer(exchange.getRequestBody().readAllBytes()))
                        .build());

                var response = JsonRpcResponse.builder()
                        .jsonrpc("2.0")
                        .id(requestBody.get().getId())
                        .result(Document.of(ListToolsResult.builder().tools(List.of()).build()))
                        .build();
                var body = JSON_CODEC.serializeToString(response).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var output = exchange.getResponseBody()) {
                    output.write(body);
                }
            } finally {
                exchange.close();
            }
        });

        proxy.usingProtocol(
                BuiltInProtocols.protocol(KnownProtocolVersion.V2026_07_28),
                proxy::listTools);

        assertEquals(KnownProtocolVersion.V2026_07_28.identifier(), protocolHeader.get());
        assertEquals(McpMethod.Standard.TOOLS_LIST.wireName(), methodHeader.get());
        var metadata = requestBody.get().getParams().getMember("_meta");
        assertEquals(
                KnownProtocolVersion.V2026_07_28.identifier(),
                metadata.getMember(McpWireNames.PROTOCOL_VERSION).asString());
        assertEquals(
                Map.of(),
                metadata.getMember(McpWireNames.CLIENT_CAPABILITIES).asStringMap());
    }

    @Test
    void statelessCallerToolCallsUseTheRemotesNegotiatedProtocol() {
        var forwarded = legacyRemote();

        try (var engine = McpEngine.builder().addRemoteClient(proxy).build()) {
            var listed = engine.execute(statelessRequest(1, "tools/list", Map.of()), KnownProtocolVersion.V2026_07_28);
            assertNull(listed.getError(), () -> "tools/list failed: " + listed.getError().getMessage());

            var called = engine.execute(
                    statelessRequest(2, "tools/call", Map.of("name", Document.of("Echo"))),
                    KnownProtocolVersion.V2026_07_28);

            assertNull(called.getError(), () -> "tools/call failed: " + called.getError().getMessage());
            assertEquals("echoed",
                    called.getResult().getMember("content").asList().getFirst().getMember("text").asString());
            var toolCall = forwardedRequest(forwarded, "tools/call");
            assertEquals(LEGACY_REMOTE_VERSION, toolCall.protocolHeader());
            assertNull(toolCall.metaProtocolVersion(), "stateless _meta leaked to the legacy remote");
        }
    }

    @Test
    void statelessCallerPromptGetsUseTheRemotesNegotiatedProtocol() {
        var forwarded = legacyRemote();

        try (var engine = McpEngine.builder().addRemoteClient(proxy).build()) {
            var prompt = engine.execute(
                    statelessRequest(1, "prompts/get", Map.of("name", Document.of("Greet"))),
                    KnownProtocolVersion.V2026_07_28);

            assertNull(prompt.getError(), () -> "prompts/get failed: " + prompt.getError().getMessage());
            var promptGet = forwardedRequest(forwarded, "prompts/get");
            assertEquals(LEGACY_REMOTE_VERSION, promptGet.protocolHeader());
            assertNull(promptGet.metaProtocolVersion(), "stateless _meta leaked to the legacy remote");
        }
    }

    @Test
    void sessionCallerToolCallsUseTheRemotesNegotiatedVersionNotTheCallers() {
        var forwarded = legacyRemote();

        try (var engine = McpEngine.builder().addRemoteClient(proxy).build()) {
            var initialized = engine.execute(
                    JsonRpcRequest.builder()
                            .jsonrpc("2.0")
                            .id(Document.of(1))
                            .method("initialize")
                            .params(Document.of(Map.of(
                                    "protocolVersion",
                                    Document.of(KnownProtocolVersion.V2025_11_25.identifier()),
                                    "capabilities",
                                    Document.of(Map.of()),
                                    "clientInfo",
                                    Document.of(Map.of("name", Document.of("test"), "version", Document.of("1"))))))
                            .build(),
                    KnownProtocolVersion.V2025_11_25);
            assertNull(initialized.getError(), () -> "initialize failed: " + initialized.getError().getMessage());

            var called = engine.execute(
                    JsonRpcRequest.builder()
                            .jsonrpc("2.0")
                            .id(Document.of(2))
                            .method("tools/call")
                            .params(Document.of(Map.of("name", Document.of("Echo"))))
                            .build(),
                    KnownProtocolVersion.V2025_11_25);

            assertNull(called.getError(), () -> "tools/call failed: " + called.getError().getMessage());
            assertEquals(LEGACY_REMOTE_VERSION, forwardedRequest(forwarded, "tools/call").protocolHeader());
        }
    }

    @Test
    void forwardedCallsFollowAVersionRenegotiatedWhenTheSessionRestarts() {
        // The remote first negotiates 2025-06-18 in session "first". Once that session expires it answers
        // 404, and the re-initialization negotiates 2025-11-25 in session "second", after which only
        // 2025-11-25 is accepted. The initialized notification and the retried call must follow it.
        var upgraded = new AtomicBoolean();
        var forwarded = new CopyOnWriteArrayList<Forwarded>();
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            try {
                var header = exchange.getRequestHeaders().getFirst("MCP-Protocol-Version");
                var session = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
                var request = JsonRpcRequest.builder()
                        .deserialize(JSON_CODEC.createDeserializer(exchange.getRequestBody().readAllBytes()))
                        .build();
                forwarded.add(new Forwarded(request.getMethod(), header, metaProtocolVersion(request)));
                var initialize = request.getMethod().equals("initialize");
                if (!initialize && upgraded.get() && "first".equals(session)) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                var accepted = upgraded.get() ? KnownProtocolVersion.V2025_11_25 : KnownProtocolVersion.V2025_06_18;
                if (!initialize && header != null && !header.equals(accepted.identifier())) {
                    writeJson(exchange,
                            400,
                            "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32600,"
                                    + "\"message\":\"Unsupported protocol version: " + header + "\"}}");
                    return;
                }
                if (request.getId() == null) {
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }
                var id = JSON_CODEC.serializeToString(request.getId());
                var result = switch (request.getMethod()) {
                    case "initialize" -> {
                        exchange.getResponseHeaders().set("Mcp-Session-Id", upgraded.get() ? "second" : "first");
                        yield "{\"protocolVersion\":\"" + accepted.identifier()
                                + "\",\"capabilities\":{\"tools\":{}},"
                                + "\"serverInfo\":{\"name\":\"legacy\",\"version\":\"1\"}}";
                    }
                    case "tools/list" -> "{\"tools\":[{\"name\":\"Echo\",\"inputSchema\":{\"type\":\"object\"}}]}";
                    case "prompts/list" -> "{\"prompts\":[]}";
                    case "tools/call" -> "{\"content\":[{\"type\":\"text\",\"text\":\"echoed\"}]}";
                    default -> null;
                };
                writeJson(exchange,
                        200,
                        result == null
                                ? "{\"jsonrpc\":\"2.0\",\"id\":" + id
                                        + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}"
                                : "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}");
            } finally {
                exchange.close();
            }
        });

        try (var engine = McpEngine.builder().addRemoteClient(proxy).build()) {
            var first = engine.execute(
                    statelessRequest(1, "tools/call", Map.of("name", Document.of("Echo"))),
                    KnownProtocolVersion.V2026_07_28);
            assertNull(first.getError(), () -> "first tools/call failed: " + first.getError().getMessage());

            upgraded.set(true);
            forwarded.clear();
            var second = engine.execute(
                    statelessRequest(2, "tools/call", Map.of("name", Document.of("Echo"))),
                    KnownProtocolVersion.V2026_07_28);

            assertNull(second.getError(), () -> "tools/call after restart failed: " + second.getError().getMessage());
            var upgradedVersion = KnownProtocolVersion.V2025_11_25.identifier();
            assertEquals(upgradedVersion, forwardedRequest(forwarded, "notifications/initialized").protocolHeader());
            assertEquals(upgradedVersion, forwarded.getLast().protocolHeader(), () -> "retried call: " + forwarded);
            assertEquals("tools/call", forwarded.getLast().method());
        }
    }

    private static final String LEGACY_REMOTE_VERSION = KnownProtocolVersion.V2025_06_18.identifier();

    private record Forwarded(String method, String protocolHeader, String metaProtocolVersion) {}

    /**
     * Serves a remote that only speaks 2025-06-18: it negotiates that version whatever the client asks for,
     * and, as that revision requires, rejects any other MCP-Protocol-Version with 400.
     */
    private List<Forwarded> legacyRemote() {
        var forwarded = new CopyOnWriteArrayList<Forwarded>();
        mockServer.removeContext("/mcp");
        mockServer.createContext("/mcp", exchange -> {
            try {
                var header = exchange.getRequestHeaders().getFirst("MCP-Protocol-Version");
                var request = JsonRpcRequest.builder()
                        .deserialize(JSON_CODEC.createDeserializer(exchange.getRequestBody().readAllBytes()))
                        .build();
                forwarded.add(new Forwarded(request.getMethod(), header, metaProtocolVersion(request)));
                if (request.getId() == null) {
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }
                var id = JSON_CODEC.serializeToString(request.getId());
                if (!request.getMethod().equals("initialize") && header != null
                        && !header.equals(LEGACY_REMOTE_VERSION)) {
                    writeJson(exchange,
                            400,
                            "{\"jsonrpc\":\"2.0\",\"id\":" + id
                                    + ",\"error\":{\"code\":-32600,\"message\":\"Unsupported protocol version: "
                                    + header + "\"}}");
                    return;
                }
                var result = switch (request.getMethod()) {
                    case "initialize" -> "{\"protocolVersion\":\"" + LEGACY_REMOTE_VERSION
                            + "\",\"capabilities\":{\"tools\":{},\"prompts\":{}},"
                            + "\"serverInfo\":{\"name\":\"legacy\",\"version\":\"1\"}}";
                    case "tools/list" -> "{\"tools\":[{\"name\":\"Echo\",\"inputSchema\":{\"type\":\"object\"}}]}";
                    case "prompts/list" -> "{\"prompts\":[{\"name\":\"Greet\",\"description\":\"Greets\"}]}";
                    case "prompts/get" -> "{\"messages\":[{\"role\":\"user\","
                            + "\"content\":{\"type\":\"text\",\"text\":\"hello\"}}]}";
                    case "tools/call" -> "{\"content\":[{\"type\":\"text\",\"text\":\"echoed\"}]}";
                    default -> null;
                };
                writeJson(exchange,
                        200,
                        result == null
                                ? "{\"jsonrpc\":\"2.0\",\"id\":" + id
                                        + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}"
                                : "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}");
            } finally {
                exchange.close();
            }
        });
        return forwarded;
    }

    private static Forwarded forwardedRequest(List<Forwarded> forwarded, String method) {
        return forwarded.stream()
                .filter(request -> request.method().equals(method))
                .findFirst()
                .orElseThrow(() -> new AssertionError(method + " was never forwarded: " + forwarded));
    }

    private static JsonRpcRequest statelessRequest(int id, String method, Map<String, Document> params) {
        var values = new HashMap<>(params);
        values.put("_meta",
                Document.of(Map.of(
                        McpWireNames.PROTOCOL_VERSION,
                        Document.of(KnownProtocolVersion.V2026_07_28.identifier()),
                        McpWireNames.CLIENT_CAPABILITIES,
                        Document.of(Map.of()))));
        return JsonRpcRequest.builder()
                .jsonrpc("2.0")
                .id(Document.of(id))
                .method(method)
                .params(Document.of(values))
                .build();
    }

    private static String metaProtocolVersion(JsonRpcRequest request) {
        var params = request.getParams();
        if (params == null || !(params.isType(ShapeType.MAP) || params.isType(ShapeType.STRUCTURE))) {
            return null;
        }
        var meta = params.getMember("_meta");
        if (meta == null || !(meta.isType(ShapeType.MAP) || meta.isType(ShapeType.STRUCTURE))) {
            return null;
        }
        var version = meta.getMember(McpWireNames.PROTOCOL_VERSION);
        return version == null ? null : version.asString();
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        var body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (var output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    private static ToolInfo tool(String name) {
        return ToolInfo.builder().name(name).build();
    }

    private static class MockMcpHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, 0);
                exchange.close();
                return;
            }

            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

            try {
                JsonRpcRequest request = JsonRpcRequest.builder()
                        .deserialize(JSON_CODEC.createDeserializer(requestBody.getBytes(StandardCharsets.UTF_8)))
                        .build();

                JsonRpcResponse response = JsonRpcResponse.builder()
                        .jsonrpc("2.0")
                        .id(request.getId())
                        .result(Document.of("success"))
                        .build();

                String responseBody = JSON_CODEC.serializeToString(response);

                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, responseBody.getBytes(StandardCharsets.UTF_8).length);

                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(responseBody.getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                exchange.sendResponseHeaders(500, 0);
            } finally {
                exchange.close();
            }
        }
    }

    private static class SessionIdHandler implements HttpHandler {
        private static final String SESSION_ID = "test-session-123";

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, 0);
                exchange.close();
                return;
            }

            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

            try {
                JsonRpcRequest request = JsonRpcRequest.builder()
                        .deserialize(JSON_CODEC.createDeserializer(requestBody.getBytes(StandardCharsets.UTF_8)))
                        .build();

                // Check if session ID is present in request
                String sessionIdHeader = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
                String resultMessage;

                if (sessionIdHeader == null) {
                    // First request - return session ID
                    resultMessage = "session-created";
                    exchange.getResponseHeaders().set("Mcp-Session-Id", SESSION_ID);
                } else if (SESSION_ID.equals(sessionIdHeader)) {
                    // Subsequent request with valid session ID
                    resultMessage = "session-valid";
                } else {
                    // Invalid session ID
                    resultMessage = "session-invalid";
                }

                JsonRpcResponse response = JsonRpcResponse.builder()
                        .jsonrpc("2.0")
                        .id(request.getId())
                        .result(Document.of(resultMessage))
                        .build();

                String responseBody = JSON_CODEC.serializeToString(response);

                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, responseBody.getBytes(StandardCharsets.UTF_8).length);

                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(responseBody.getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                exchange.sendResponseHeaders(500, 0);
            } finally {
                exchange.close();
            }
        }
    }

    private record TestIdentity(String token) implements Identity {}

    private static final class TestIdentityResolver implements IdentityResolver<TestIdentity> {
        static final TestIdentityResolver INSTANCE = new TestIdentityResolver();

        @Override
        public IdentityResult<TestIdentity> resolveIdentity(Context requestProperties) {
            return IdentityResult.of(new TestIdentity("test-token"));
        }

        @Override
        public Class<TestIdentity> identityType() {
            return TestIdentity.class;
        }
    }

    private static final class TestAuthScheme implements AuthScheme<HttpRequest, TestIdentity> {
        static final Context.Key<String> REGION_KEY = Context.key("test-region");

        @Override
        public ShapeId schemeId() {
            return ShapeId.from("smithy.test#testAuth");
        }

        @Override
        public Class<HttpRequest> requestClass() {
            return HttpRequest.class;
        }

        @Override
        public Class<TestIdentity> identityClass() {
            return TestIdentity.class;
        }

        @Override
        public Context getSignerProperties(Context context) {
            var ctx = Context.create();
            var region = context.get(REGION_KEY);
            if (region != null) {
                ctx.put(REGION_KEY, region);
            }
            return ctx;
        }

        @Override
        public Signer<HttpRequest, TestIdentity> signer() {
            return (request, identity, properties) -> {
                var r = request.toModifiable();
                var h = r.headers().toModifiable();
                h.setHeader("X-Test-Signed", identity.token());
                var region = properties.get(REGION_KEY);
                if (region != null) {
                    h.setHeader("X-Region", region);
                }
                r.setHeaders(h);
                return new SignResult<>(r);
            };
        }
    }
}
