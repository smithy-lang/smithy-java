/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SchemaIndex;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.ExchangeHandler;
import software.amazon.smithy.java.server.core.ServerHttpException;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * TLS, ALPN and HTTP/2 end to end, with the JDK's HTTP client as the peer.
 */
class TlsAndHttp2Test {

    private static final HttpHeaders TEXT = HttpHeaders.of(Map.of("content-type", List.of("text/plain")));
    private static SSLContext serverContext;
    private static SSLContext clientContext;

    private HttpServer server;

    @BeforeAll
    static void createCertificate(@TempDir Path dir) throws Exception {
        Path store = dir.resolve("server.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        var process = new ProcessBuilder(
                keytool,
                "-genkeypair",
                "-alias",
                "server",
                "-keyalg",
                "EC",
                "-groupname",
                "secp256r1",
                "-dname",
                "CN=localhost",
                "-ext",
                "SAN=dns:localhost,ip:127.0.0.1",
                "-validity",
                "2",
                "-storetype",
                "PKCS12",
                "-keystore",
                store.toString(),
                "-storepass",
                "changeit",
                "-keypass",
                "changeit").redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        assertThat(process.waitFor()).isZero();

        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            keys.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keys, "changeit".toCharArray());
        serverContext = SSLContext.getInstance("TLS");
        serverContext.init(factory.getKeyManagers(), null, null);

        // The test trusts the certificate it has just made.
        clientContext = SSLContext.getInstance("TLS");
        clientContext.init(null, new TrustManager[] {new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }}, null);
    }

    @AfterEach
    void stop() throws Exception {
        if (server != null) {
            server.shutdown().get(20, TimeUnit.SECONDS);
        }
    }

    /** Echoes "version METHOD path?query|tls|body length|first bytes of the body". */
    private static final ExchangeHandler ECHO = exchange -> {
        var body = exchange.readBody(16 * 1024 * 1024);
        byte[] head = new byte[Math.min(8, body.remaining())];
        body.duplicate().get(head);
        String text = (exchange.version() == HttpVersion.HTTP_2 ? "h2 " : "h1 ") + exchange.method() + " "
                + exchange.path()
                + (exchange.rawQuery() == null ? "" : "?" + exchange.rawQuery())
                + "|" + (exchange.connection().tlsSession() != null)
                + "|" + body.remaining()
                + "|" + new String(head, StandardCharsets.UTF_8);
        exchange.respond(200, TEXT, ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
    };

    private void start(ExchangeHandler handler, boolean tls) {
        var config = new ServerConfig(
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                true,
                null,
                Set.of(),
                List.of(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)),
                16 * 1024 * 1024,
                16 * 1024,
                Duration.ofSeconds(60),
                Duration.ofSeconds(30),
                null,
                1000,
                0,
                Duration.ofSeconds(3),
                tls ? serverContext : null);
        server = new HttpServer(config, handler);
        server.start();
    }

    private URI uri(String path) {
        return URI.create("https://localhost:" + server.localAddresses().get(0).getPort() + path);
    }

    private static HttpClient client(HttpClient.Version version) {
        return HttpClient.newBuilder()
                .sslContext(clientContext)
                .version(version)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    @Test
    void anEndpointWithoutAHostIsRefused() {
        // java.net.URI has no host for the second one, and the server must not listen everywhere because of it.
        for (String endpoint : new String[] {"http://:8080", "http://my_host:8080", "http:8080"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> Server.builder().endpoints(URI.create(endpoint)),
                    endpoint);
        }
    }

    @Test
    void aPlaintextAndATlsListenerServeSideBySide() throws Exception {
        var loopback = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
        var config = Server.builder()
                .addService(Service.builder(Schema.createService(ShapeId.from("test#Empty")),
                        TypeRegistry.EMPTY,
                        new SchemaIndex() {
                            @Override
                            public Schema getSchema(ShapeId id) {
                                return null;
                            }

                            @Override
                            public void visit(Consumer<Schema> visitor) {}
                        })
                        .build())
                .tls(serverContext)
                .endpoints(URI.create("http://127.0.0.1:0"), URI.create("https://127.0.0.1:0"))
                .listen(loopback)
                .toConfig();
        assertThat(config.listeners()).extracting(ServerConfig.Listener::tls).containsExactly(false, true, true);
        server = new HttpServer(config, ECHO);
        server.start();
        for (int i = 0; i < 3; i++) {
            boolean tls = i > 0;
            var uri = URI.create((tls ? "https" : "http") + "://localhost:"
                    + server.localAddresses().get(i).getPort() + "/a");
            var response = client(HttpClient.Version.HTTP_1_1)
                    .send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.body()).isEqualTo("h1 GET /a|" + tls + "|0|");
        }
    }

    @Test
    void servesHttp1OverTls() throws Exception {
        start(ECHO, true);
        try (var client = client(HttpClient.Version.HTTP_1_1)) {
            for (int i = 0; i < 3; i++) {
                var response = client.send(
                        HttpRequest.newBuilder(uri("/a?x=" + i))
                                .POST(HttpRequest.BodyPublishers.ofString("hello"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.version()).isEqualTo(HttpClient.Version.HTTP_1_1);
                assertThat(response.body()).isEqualTo("h1 POST /a?x=" + i + "|true|5|hello");
            }
        }
    }

    @Test
    void negotiatesHttp2WithAlpn() throws Exception {
        start(ECHO, true);
        try (var client = client(HttpClient.Version.HTTP_2)) {
            for (int i = 0; i < 3; i++) {
                var response = client.send(
                        HttpRequest.newBuilder(uri("/a?x=" + i))
                                .POST(HttpRequest.BodyPublishers.ofString("hello"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.version()).isEqualTo(HttpClient.Version.HTTP_2);
                assertThat(response.body()).isEqualTo("h2 POST /a?x=" + i + "|true|5|hello");
                assertThat(response.headers().firstValue("content-type")).contains("text/plain");
            }
            var get = client.send(HttpRequest.newBuilder(uri("/get")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(get.body()).isEqualTo("h2 GET /get|true|0|");
        }
    }

    @Test
    void carriesBodiesLargerThanTheFlowControlWindowsInBothDirections() throws Exception {
        byte[] large = new byte[5 * 1024 * 1024];
        Arrays.fill(large, (byte) 'z');
        start(exchange -> {
            var body = exchange.readBody(16 * 1024 * 1024);
            // Send the request body back: larger than any window either side starts with.
            exchange.respond(200, TEXT, body);
        }, true);
        try (var client = client(HttpClient.Version.HTTP_2)) {
            var response = client.send(
                    HttpRequest.newBuilder(uri("/big")).POST(HttpRequest.BodyPublishers.ofByteArray(large)).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(response.version()).isEqualTo(HttpClient.Version.HTTP_2);
            assertThat(response.body()).hasSize(large.length).isEqualTo(large);
        }
    }

    @Test
    void multiplexesManyRequestsOnOneConnection() throws Exception {
        start(exchange -> {
            if (exchange.path().equals("/slow")) {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            ECHO.handle(exchange);
        }, true);
        try (var client = client(HttpClient.Version.HTTP_2)) {
            // Establish the connection first so that the rest share it.
            client.send(HttpRequest.newBuilder(uri("/warm")).GET().build(), HttpResponse.BodyHandlers.ofString());
            long start = System.nanoTime();
            List<CompletableFuture<HttpResponse<String>>> responses = new ArrayList<>();
            for (int i = 0; i < 60; i++) {
                String path = i % 2 == 0 ? "/slow" : "/fast" + i;
                responses.add(client.sendAsync(
                        HttpRequest.newBuilder(uri(path)).POST(HttpRequest.BodyPublishers.ofString("b" + i)).build(),
                        HttpResponse.BodyHandlers.ofString()));
            }
            for (int i = 0; i < responses.size(); i++) {
                var response = responses.get(i).get(20, TimeUnit.SECONDS);
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.body()).endsWith("|b" + i);
            }
            // Thirty slow requests run at once, not one after another.
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        }
    }

    @Test
    void streamsAResponseAndAnswersHeadWithoutABody() throws Exception {
        byte[] payload = "s".repeat(200_000).getBytes(StandardCharsets.UTF_8);
        start(exchange -> exchange.respond(200, TEXT, DataStream.ofInputStream(new ByteArrayInputStream(payload))),
                true);
        try (var client = client(HttpClient.Version.HTTP_2)) {
            var response = client.send(HttpRequest.newBuilder(uri("/s")).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(response.body()).hasSize(payload.length);
            var head = client.send(
                    HttpRequest.newBuilder(uri("/s")).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(head.statusCode()).isEqualTo(200);
            assertThat(head.body()).isEmpty();
            // The connection is still usable after the HEAD.
            var again = client.send(HttpRequest.newBuilder(uri("/s")).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(again.body()).hasSize(payload.length);
        }
    }

    @Test
    void streamsARequestBody() throws Exception {
        start(exchange -> {
            try (var stream = exchange.bodyStream()) {
                long total = 0;
                byte[] buffer = new byte[8192];
                int n;
                while ((n = stream.read(buffer)) >= 0) {
                    total += n;
                }
                exchange.respond(200, TEXT, ByteBuffer.wrap(Long.toString(total).getBytes(StandardCharsets.UTF_8)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, true);
        try (var client = client(HttpClient.Version.HTTP_2)) {
            byte[] large = new byte[3 * 1024 * 1024];
            var response = client.send(
                    HttpRequest.newBuilder(uri("/up")).POST(HttpRequest.BodyPublishers.ofByteArray(large)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.body()).isEqualTo(Integer.toString(large.length));
        }
    }

    @Test
    void anOversizedBodyIsRejectedAndTheConnectionSurvives() throws Exception {
        start(exchange -> {
            try {
                exchange.readBody(1024);
                exchange.respond(200, TEXT, ByteBuffer.allocate(0));
            } catch (ServerHttpException e) {
                exchange.respond(e.statusCode(), TEXT, ByteBuffer.allocate(0));
            }
        }, true);
        try (var client = client(HttpClient.Version.HTTP_2)) {
            var rejected = client.send(
                    HttpRequest.newBuilder(uri("/big"))
                            .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[100_000]))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(rejected.statusCode()).isEqualTo(413);
            var ok = client.send(
                    HttpRequest.newBuilder(uri("/small")).POST(HttpRequest.BodyPublishers.ofString("x")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(ok.statusCode()).isEqualTo(200);
        }
    }

    @Test
    @Timeout(20)
    void aTlsRecordLargerThanTheProtocolAllowsClosesTheConnection() throws Exception {
        start(ECHO, true);
        try (var socket = new Socket()) {
            socket.connect(server.localAddresses().get(0));
            socket.setSoTimeout(10_000);
            var out = socket.getOutputStream();
            // A handshake record that announces 20,000 bytes, and enough of them to fill the server's buffer.
            out.write(new byte[] {0x16, 0x03, 0x03, 0x4e, 0x20});
            try {
                out.write(new byte[20_000]);
                out.flush();
            } catch (IOException e) {
                // Already closed against us.
            }
            // The server closes, possibly after an alert. It does not read on for ever, and does not time out:
            // a read that timed out here would fail the test with a SocketTimeoutException.
            var in = socket.getInputStream();
            try {
                while (in.read() >= 0) {
                    // an alert record
                }
            } catch (SocketTimeoutException e) {
                throw e;
            } catch (IOException e) {
                // reset: closed
            }
        }
        // The server is fine.
        try (var client = client(HttpClient.Version.HTTP_2)) {
            var response = client.send(HttpRequest.newBuilder(uri("/after")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
        }
    }

    /**
     * Responds from an array larger than the body, as a pooled buffer is, and overwrites the array as soon as
     * {@code respond} has returned: what the pipeline's pool does with a leased response body.
     */
    private static ExchangeHandler respondsFromAnArrayItThenOverwrites() {
        return exchange -> {
            int length = Integer.parseInt(exchange.rawQuery());
            byte[] pooled = new byte[Math.max(4096, Integer.highestOneBit(length) * 2)];
            Arrays.fill(pooled, 0, length, (byte) 'r');
            exchange.respond(200, TEXT, ByteBuffer.wrap(pooled, 0, length));
            Arrays.fill(pooled, (byte) 'Z');
        };
    }

    private void assertResponsesAreNotReadAfterRespond(HttpClient.Version version) throws Exception {
        start(respondsFromAnArrayItThenOverwrites(), true);
        try (var client = client(version)) {
            // The largest is more than HTTP/2's flow-control windows, so respond waits for the peer part-way.
            for (int length : new int[] {100, 40_000, 5 * 1024 * 1024, 7}) {
                var response = client.send(
                        HttpRequest.newBuilder(uri("/r?" + length)).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertThat(response.version()).isEqualTo(version);
                byte[] expected = new byte[length];
                Arrays.fill(expected, (byte) 'r');
                assertThat(response.body()).hasSize(length).isEqualTo(expected);
            }
        }
    }

    @Test
    void http2DoesNotReadAResponseBufferAfterRespondReturns() throws Exception {
        assertResponsesAreNotReadAfterRespond(HttpClient.Version.HTTP_2);
    }

    @Test
    void http1OverTlsDoesNotReadAResponseBufferAfterRespondReturns() throws Exception {
        assertResponsesAreNotReadAfterRespond(HttpClient.Version.HTTP_1_1);
    }

    @Test
    void http2ReadsBodiesOnBothSidesOfEveryGrowthStep() throws Exception {
        start(exchange -> exchange.respond(200, TEXT, exchange.readBody(16 * 1024 * 1024)), true);
        try (var client = client(HttpClient.Version.HTTP_2)) {
            // The first array is 64 KB; it grows to 256 KB, 1 MB and then the length, or to the length at once
            // when that is less than a quarter more.
            int[] lengths = {
                    1,
                    64 * 1024,
                    64 * 1024 + 1,
                    256 * 1024,
                    256 * 1024 + 1,
                    320 * 1024 - 1,
                    1024 * 1024 + 12,
                    3_000_000};
            for (int length : lengths) {
                byte[] body = new byte[length];
                for (int i = 0; i < length; i++) {
                    body[i] = (byte) ('a' + i % 23);
                }
                var response = client.send(
                        HttpRequest.newBuilder(uri("/grow")).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertThat(response.version()).isEqualTo(HttpClient.Version.HTTP_2);
                assertThat(response.body()).as("length " + length).isEqualTo(body);
            }
        }
    }
}
