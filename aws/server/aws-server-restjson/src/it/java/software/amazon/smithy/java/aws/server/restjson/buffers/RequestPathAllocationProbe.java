/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.server.restjson.buffers;

import static org.assertj.core.api.Assertions.assertThat;

import aws.protocoltests.restjson.model.JsonBlobs;
import aws.protocoltests.restjson.model.JsonBlobsInput;
import aws.protocoltests.restjson.model.JsonBlobsOutput;
import aws.protocoltests.restjson.model.StreamingTraits;
import aws.protocoltests.restjson.model.StreamingTraitsOutput;
import aws.protocoltests.restjson.service.RestJson;
import com.sun.management.ThreadMXBean;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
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
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.smithy.aws.traits.protocols.RestJson1Trait;
import software.amazon.smithy.java.cbor.Rpcv2CborCodec;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.protocol.traits.Rpcv2CborTrait;

/**
 * Not a test of behaviour: prints what one request allocates on its way from the socket to the handler, over real
 * connections, in total and by allocation site.
 *
 * <pre>
 * SMITHY_JAVA_ALLOCATION_PROBE=true ./gradlew :aws:server:aws-server-restjson:integ-native \
 *     --tests '*RequestPathAllocationProbe*'
 * </pre>
 *
 * <p>The total is the JVM's count of bytes allocated by all threads, divided by the number of requests. It is
 * printed only where the client is a raw socket that allocates nothing per request, so that it is the server's.
 * The sites come from JFR's allocation events, kept only when the stack passes through this project's code, so
 * the client's allocations are left out. Arrays too large for a thread's allocation buffer are counted exactly;
 * smaller objects are estimates, each one that needed a new buffer standing for the whole buffer.
 */
@EnabledIfEnvironmentVariable(named = "SMITHY_JAVA_ALLOCATION_PROBE", matches = "true")
class RequestPathAllocationProbe {

    private static SSLContext serverTls;
    private static SSLContext clientTls;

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
        serverTls = SSLContext.getInstance("TLS");
        serverTls.init(factory.getKeyManagers(), null, null);
        clientTls = SSLContext.getInstance("TLS");
        clientTls.init(null, new TrustManager[] {new X509TrustManager() {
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

    private static final AtomicLong CHECKSUM = new AtomicLong();
    /** Which of the module's integration runs this is, since Gradle may run them side by side. */
    private static final String RUN = System.getProperty("smithy-java.json-provider", "default")
            + ("enabled".equals(System.getProperty("smithy-java.runtime-codegen")) ? "+codegen" : "");

    private static Server server(String engine, boolean tls, boolean cbor) {
        return server(engine, tls, cbor, 0);
    }

    /** @param responseBlob bytes in the blob that JsonBlobs answers with, or 0 for an empty output */
    private static Server server(String engine, boolean tls, boolean cbor, int responseBlob) {
        var generated = RestJson.create((RestJson) Proxy.newProxyInstance(
                RestJson.class.getClassLoader(),
                new Class<?>[] {RestJson.class},
                (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                }));
        byte[] answer = new byte[responseBlob];
        Arrays.fill(answer, (byte) 'y');
        var jsonBlobs = responseBlob == 0
                ? JsonBlobsOutput.builder().build()
                : JsonBlobsOutput.builder().data(ByteBuffer.wrap(answer)).build();
        var streaming = StreamingTraitsOutput.builder().build();
        byte[] sink = new byte[16 * 1024];
        Service service = Service.builder(generated.schema(), generated.typeRegistry(), generated.schemaIndex())
                .protocols(cbor ? Rpcv2CborTrait.ID : RestJson1Trait.ID)
                .operation(JsonBlobs.instance(), (input, context) -> {
                    CHECKSUM.addAndGet(input.getData().remaining());
                    return jsonBlobs;
                })
                .operation(StreamingTraits.instance(), (input, context) -> {
                    // Reads the stream to its end, as a handler that stores an upload does.
                    try (InputStream in = input.getBlob().asInputStream()) {
                        int n;
                        while ((n = in.read(sink)) >= 0) {
                            CHECKSUM.addAndGet(n);
                        }
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    return streaming;
                })
                .build();
        var builder = Server.builder()
                .engine(engine)
                .addService(service)
                .disableAuthentication()
                .maxRequestBodyBytes(64L * 1024 * 1024)
                .listen(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        if (tls) {
            builder.tls(serverTls);
        }
        var server = builder.build();
        server.start();
        return server;
    }

    private record Shape(
            String name,
            String method,
            String path,
            String protocolHeader,
            String contentType,
            byte[] body) {}

    private static Shape cborBlob(int size) {
        byte[] blob = new byte[size];
        Arrays.fill(blob, (byte) 'x');
        ByteBuffer wire = Rpcv2CborCodec.builder()
                .build()
                .serialize(JsonBlobsInput.builder().data(ByteBuffer.wrap(blob)).build());
        byte[] body = new byte[wire.remaining()];
        wire.get(body);
        return new Shape("rpcv2Cbor blob member",
                "POST",
                "/service/RestJson/operation/JsonBlobs",
                "rpc-v2-cbor",
                "application/cbor",
                body);
    }

    private static Shape jsonBlob(int size) {
        byte[] blob = new byte[size];
        Arrays.fill(blob, (byte) 'x');
        byte[] body = ("{\"data\":\"" + Base64.getEncoder().encodeToString(blob) + "\"}")
                .getBytes(StandardCharsets.US_ASCII);
        return new Shape("restJson1 blob member", "POST", "/JsonBlobs", null, "application/json", body);
    }

    private static Shape jsonStream(int size) {
        byte[] blob = new byte[size];
        Arrays.fill(blob, (byte) 'x');
        return new Shape("restJson1 streaming blob",
                "POST",
                "/StreamingTraits",
                null,
                "application/octet-stream",
                blob);
    }

    private static byte[] http1(Shape shape) throws IOException {
        var out = new ByteArrayOutputStream();
        String head = shape.method + " " + shape.path + " HTTP/1.1\r\n"
                + "host: localhost\r\n"
                + (shape.protocolHeader == null ? "" : "smithy-protocol: " + shape.protocolHeader + "\r\n")
                + "content-type: " + shape.contentType + "\r\n"
                + "content-length: " + shape.body.length + "\r\n"
                + "\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(shape.body);
        return out.toByteArray();
    }

    /** Reads one response with a content-length into {@code buffer}, allocating nothing. */
    private static void readResponse(InputStream in, byte[] buffer) throws IOException {
        int filled = 0;
        int headEnd = -1;
        while (headEnd < 0) {
            int n = in.read(buffer, filled, buffer.length - filled);
            if (n < 0) {
                throw new IOException("closed");
            }
            filled += n;
            for (int i = Math.max(0, filled - n - 3); i + 3 < filled; i++) {
                if (buffer[i] == '\r' && buffer[i + 1] == '\n' && buffer[i + 2] == '\r' && buffer[i + 3] == '\n') {
                    headEnd = i + 4;
                    break;
                }
            }
        }
        if (buffer[9] != '2') {
            throw new IOException("status " + new String(buffer, 9, 3, StandardCharsets.US_ASCII));
        }
        int length = 0;
        // "content-length: " is always written in lower case by both engines' paths used here, or as Netty's.
        for (int i = 0; i + 16 < headEnd; i++) {
            if ((buffer[i] | 0x20) == 'c' && (buffer[i + 8] | 0x20) == 'l'
                    && buffer[i + 14] == ':'
                    && (buffer[i + 1] | 0x20) == 'o'
                    && (buffer[i + 7] == '-')) {
                int p = i + 15;
                while (buffer[p] == ' ') {
                    p++;
                }
                while (buffer[p] >= '0' && buffer[p] <= '9') {
                    length = length * 10 + buffer[p++] - '0';
                }
                break;
            }
        }
        int have = filled - headEnd;
        while (have < length) {
            int n = in.read(buffer, 0, buffer.length);
            if (n < 0) {
                throw new IOException("closed");
            }
            have += n;
        }
    }

    private interface Load {
        void run(int requests) throws Exception;
    }

    private static void measure(String label, int warmup, int requests, boolean total, Load load) throws Exception {
        load.run(warmup);
        var threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        Path file = Files.createTempFile("request-path", ".jfr");
        long allocated;
        long nanos;
        try (Recording recording = new Recording()) {
            // Every allocation that does not fit the thread's current buffer is recorded: an object that gets a
            // new buffer stands for the whole buffer, and one allocated outside any buffer for itself, exactly.
            recording.enable("jdk.ObjectAllocationInNewTLAB").withStackTrace();
            recording.enable("jdk.ObjectAllocationOutsideTLAB").withStackTrace();
            recording.start();
            long before = threads.getTotalThreadAllocatedBytes();
            long start = System.nanoTime();
            load.run(requests);
            nanos = System.nanoTime() - start;
            allocated = threads.getTotalThreadAllocatedBytes() - before;
            recording.stop();
            recording.dump(file);
        }
        Map<String, Long> sites = new HashMap<>();
        long ours = 0;
        try (var events = new RecordingFile(file)) {
            while (events.hasMoreEvents()) {
                RecordedEvent event = events.readEvent();
                var stack = event.getStackTrace();
                if (stack == null) {
                    continue;
                }
                String top = null;
                String site = null;
                for (RecordedFrame frame : stack.getFrames()) {
                    String type = frame.getMethod().getType().getName();
                    String name = simple(type) + "." + frame.getMethod().getName();
                    if (top == null) {
                        top = name;
                    }
                    if (type.startsWith("software.amazon.smithy.java.")
                            && !type.contains(".buffers.")) {
                        site = name + ":" + frame.getLineNumber();
                        break;
                    }
                }
                if (site == null) {
                    continue;
                }
                long weight = event.getEventType().getName().endsWith("InNewTLAB")
                        ? event.getLong("tlabSize")
                        : event.getLong("allocationSize");
                ours += weight;
                String kind = simple(event.getClass("objectClass").getName());
                String key = kind + " at " + site + (site.startsWith(top) ? "" : " (in " + top + ")");
                sites.merge(key, weight, Long::sum);
            }
        } finally {
            Files.deleteIfExists(file);
        }
        var text = new StringBuilder();
        text.append("PROBE [").append(RUN).append("] ").append(label).append(": ");
        if (total) {
            text.append(allocated / requests).append(" B/request in all (JVM count); ");
        }
        text.append(ours / requests)
                .append(" B/request sampled in server code; ")
                .append(nanos / requests / 1000)
                .append(" us/request round trip, with the recording on\n");
        long shown = ours;
        sites.entrySet()
                .stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .limit(9)
                .forEach(e -> text.append("PROBE     ")
                        .append(String.format("%9d", e.getValue() / requests))
                        .append("  ")
                        .append(e.getKey())
                        .append('\n'));
        System.out.print(text);
        assertThat(shown).isPositive();
    }

    private static String simple(String type) {
        int dot = type.lastIndexOf('.');
        return dot < 0 ? type : type.substring(dot + 1);
    }

    /** HTTP/1.1 over a raw socket, plain or TLS: the client allocates nothing per request. */
    private static void rawHttp1(String engine, boolean tls, Shape shape, int warmup, int requests) throws Exception {
        rawHttp1(engine, tls, shape, 0, warmup, requests);
    }

    private static void rawHttp1(String engine, boolean tls, Shape shape, int responseBlob, int warmup, int requests)
            throws Exception {
        var server = server(engine, tls, shape.protocolHeader != null, responseBlob);
        int port = server.localAddresses().get(0).getPort();
        byte[] request = http1(shape);
        byte[] buffer = new byte[64 * 1024];
        try (Socket socket = tls
                ? clientTls.getSocketFactory().createSocket(InetAddress.getLoopbackAddress(), port)
                : new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setTcpNoDelay(true);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            measure(engine + " HTTP/1.1" + (tls ? " TLS" : "") + ", " + shape.name + ", " + shape.body.length
                    + " B body" + (responseBlob == 0 ? "" : ", " + responseBlob + " B response blob"),
                    warmup,
                    requests,
                    !tls,
                    n -> {
                        for (int i = 0; i < n; i++) {
                            out.write(request);
                            out.flush();
                            readResponse(in, buffer);
                        }
                    });
        } finally {
            server.shutdown().join();
        }
    }

    /** HTTP/2 over TLS with the JDK's client, whose own allocations are left out of the sites. */
    private static void http2(Shape shape, int warmup, int requests) throws Exception {
        http2(shape, 0, warmup, requests);
    }

    private static void http2(Shape shape, int responseBlob, int warmup, int requests) throws Exception {
        var server = server("smithy", true, shape.protocolHeader != null, responseBlob);
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).sslContext(clientTls).build()) {
            var uri = URI.create("https://localhost:" + server.localAddresses().get(0).getPort() + shape.path);
            var builder = HttpRequest.newBuilder(uri)
                    .header("content-type", shape.contentType)
                    .method(shape.method, HttpRequest.BodyPublishers.ofByteArray(shape.body));
            if (shape.protocolHeader != null) {
                builder.header("smithy-protocol", shape.protocolHeader);
            }
            var request = builder.build();
            measure("smithy HTTP/2 TLS, " + shape.name + ", " + shape.body.length + " B body"
                    + (responseBlob == 0 ? "" : ", " + responseBlob + " B response blob"),
                    warmup,
                    requests,
                    false,
                    n -> {
                        for (int i = 0; i < n; i++) {
                            var response = client.send(request, HttpResponse.BodyHandlers.discarding());
                            if (response.statusCode() != 200 || response.version() != HttpClient.Version.HTTP_2) {
                                throw new IOException(
                                        "status " + response.statusCode() + " over " + response.version());
                            }
                        }
                    });
        } finally {
            server.shutdown().join();
        }
    }

    private static final int SMALL = 100;
    private static final int MEDIUM = 16 * 1024;
    private static final int LARGE = 1024 * 1024;

    @Test
    void http1Plain() throws Exception {
        rawHttp1("smithy", false, cborBlob(SMALL), 20_000, 50_000);
        rawHttp1("smithy", false, cborBlob(MEDIUM), 5_000, 20_000);
        rawHttp1("smithy", false, cborBlob(LARGE), 300, 1_000);
        rawHttp1("smithy", false, jsonBlob(SMALL), 20_000, 50_000);
        rawHttp1("smithy", false, jsonBlob(LARGE), 300, 1_000);
        rawHttp1("smithy", false, jsonStream(SMALL), 20_000, 50_000);
        rawHttp1("smithy", false, jsonStream(LARGE), 300, 1_000);
    }

    @Test
    void http1Tls() throws Exception {
        rawHttp1("smithy", true, cborBlob(SMALL), 20_000, 50_000);
        rawHttp1("smithy", true, cborBlob(LARGE), 300, 1_000);
    }

    @Test
    void http2Tls() throws Exception {
        http2(cborBlob(SMALL), 5_000, 20_000);
        http2(cborBlob(LARGE), 300, 1_000);
        http2(jsonStream(LARGE), 300, 1_000);
    }

    /**
     * Request bodies larger than the first allocation, on each engine. Times are round trips over loopback from
     * one connection with the recording on: only the bytes mean anything.
     */
    @Test
    void largeRequestBodies() throws Exception {
        for (int round = 0; round < 2; round++) {
            System.out.println("PROBE large request bodies, round " + round);
            rawHttp1("smithy", false, cborBlob(300 * 1024), 500, 2_000);
            rawHttp1("smithy", false, cborBlob(LARGE), 300, 1_000);
            rawHttp1("smithy", false, cborBlob(8 * LARGE - 4096), 30, 150);
            http2(cborBlob(LARGE), 300, 1_000);
            rawHttp1("netty", false, cborBlob(LARGE), 300, 1_000);
        }
    }

    /**
     * Responses of three sizes over real connections, to a request with a small body: what the response body
     * allocates between serialization and the socket.
     */
    @Test
    void responses() throws Exception {
        for (int size : new int[] {SMALL, MEDIUM, 256 * 1024}) {
            int warmup = size > MEDIUM ? 1_000 : 20_000;
            int requests = size > MEDIUM ? 4_000 : 50_000;
            rawHttp1("smithy", false, cborBlob(SMALL), size, warmup, requests);
            rawHttp1("smithy", false, jsonBlob(SMALL), size, warmup, requests);
            rawHttp1("netty", false, cborBlob(SMALL), size, warmup, requests);
            http2(cborBlob(SMALL), size, warmup / 4, requests / 4);
        }
    }

    @Test
    void nettyHttp1Plain() throws Exception {
        rawHttp1("netty", false, cborBlob(SMALL), 20_000, 50_000);
        rawHttp1("netty", false, cborBlob(LARGE), 300, 1_000);
    }
}
