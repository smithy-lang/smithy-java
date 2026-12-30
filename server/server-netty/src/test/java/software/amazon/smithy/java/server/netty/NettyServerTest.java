/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.netty;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.channel.ChannelHandlerContext;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.core.ExchangeHandler;

class NettyServerTest {

    private static final HttpHeaders TEXT = HttpHeaders.of(Map.of("content-type", List.of("text/plain")));

    private NettyServer server;
    private Socket socket;

    @AfterEach
    void stop() throws Exception {
        if (socket != null) {
            socket.close();
        }
        if (server != null) {
            server.shutdown().get(20, TimeUnit.SECONDS);
        }
    }

    private static final ExchangeHandler ECHO = exchange -> {
        var body = exchange.readBody(1024);
        String text = exchange.method() + " " + exchange.path()
                + (exchange.rawQuery() == null ? "" : "?" + exchange.rawQuery())
                + "|" + StandardCharsets.UTF_8.decode(body);
        exchange.respond(200, TEXT, ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
    };

    private void start(ExchangeHandler handler) throws IOException {
        start(handler, Duration.ofSeconds(30));
    }

    private void start(ExchangeHandler handler, Duration headTimeout) throws IOException {
        var config = new ServerConfig(
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                true,
                null,
                Set.of(),
                List.of(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)),
                1024,
                1024,
                Duration.ofSeconds(60),
                headTimeout,
                null,
                100,
                0,
                Duration.ofSeconds(2),
                null);
        server = new NettyServer(config, handler);
        server.start();
        socket = new Socket();
        socket.connect(server.localAddresses().get(0));
        socket.setSoTimeout(10_000);
    }

    private void send(String request) throws IOException {
        socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
        socket.getOutputStream().flush();
    }

    private record Response(int status, Map<String, String> headers, String body) {}

    private Response read() throws IOException {
        InputStream in = socket.getInputStream();
        var head = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int c = in.read();
            if (c < 0) {
                throw new IOException("Connection closed after: " + head);
            }
            head.write(c);
            state = (c == '\r' && (state == 0 || state == 2)) || (c == '\n' && (state == 1 || state == 3))
                    ? state + 1
                    : (c == '\r' ? 1 : 0);
        }
        String[] lines = head.toString(StandardCharsets.ISO_8859_1).split("\r\n");
        int status = Integer.parseInt(lines[0].split(" ")[1]);
        var headers = new HashMap<String, String>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            headers.put(lines[i].substring(0, colon).toLowerCase(), lines[i].substring(colon + 1).trim());
        }
        String body = "";
        if (headers.containsKey("content-length")) {
            body = new String(in.readNBytes(Integer.parseInt(headers.get("content-length"))), StandardCharsets.UTF_8);
        } else if ("chunked".equals(headers.get("transfer-encoding"))) {
            var out = new ByteArrayOutputStream();
            while (true) {
                var line = new StringBuilder();
                int c;
                while ((c = in.read()) != '\r') {
                    line.append((char) c);
                }
                in.read();
                int size = Integer.parseInt(line.toString(), 16);
                out.write(in.readNBytes(size));
                in.readNBytes(2);
                if (size == 0) {
                    break;
                }
            }
            body = out.toString(StandardCharsets.UTF_8);
        }
        return new Response(status, headers, body);
    }

    private boolean closed() throws IOException {
        try {
            return socket.getInputStream().read() < 0;
        } catch (IOException e) {
            return true;
        }
    }

    @Test
    void aStartThatCannotBindEveryListenerLeavesNoneListening() throws Exception {
        // A port that is free now, and one that is taken.
        int free;
        try (var probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            free = probe.getLocalPort();
        }
        try (var taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            var config = new ServerConfig(
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    true,
                    null,
                    Set.of(),
                    List.of(new InetSocketAddress(InetAddress.getLoopbackAddress(), free),
                            new InetSocketAddress(InetAddress.getLoopbackAddress(), taken.getLocalPort())),
                    1024,
                    1024,
                    Duration.ofSeconds(60),
                    Duration.ofSeconds(30),
                    null,
                    100,
                    0,
                    Duration.ofSeconds(2),
                    null);
            var failing = new NettyServer(config, ECHO);
            try {
                Assertions.assertThatThrownBy(failing::start)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageStartingWith("Unable to start server on ");
                // The first listener did bind. It is closed again: nothing is accepting.
                assertThat(failing.localAddresses()).isEmpty();
                try (var again = new ServerSocket()) {
                    again.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), free));
                }
            } finally {
                failing.shutdown().get(10, java.util.concurrent.TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void servesKeepAliveAndPipelinedRequestsInOrder() throws Exception {
        start(ECHO);
        send("POST /a?x=1 HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\n\r\nabc");
        assertThat(read().body()).isEqualTo("POST /a?x=1|abc");
        send("GET /1 HTTP/1.1\r\nHost: h\r\n\r\nGET /2 HTTP/1.1\r\nHost: h\r\n\r\nGET /3 HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().body()).isEqualTo("GET /1|");
        assertThat(read().body()).isEqualTo("GET /2|");
        assertThat(read().body()).isEqualTo("GET /3|");
    }

    @Test
    void makesThePeersAddressTextOncePerConnection() throws Exception {
        var texts = new CopyOnWriteArrayList<String>();
        start(exchange -> {
            texts.add(exchange.remoteAddressText());
            texts.add(exchange.remoteAddressText());
            exchange.respond(200, TEXT, ByteBuffer.wrap(new byte[0]));
        });
        for (int i = 0; i < 2; i++) {
            send("GET / HTTP/1.1\r\nHost: h\r\n\r\n");
            assertThat(read().status()).isEqualTo(200);
        }
        assertThat(texts).hasSize(4);
        assertThat(texts.get(0)).isEqualTo("127.0.0.1:" + socket.getLocalPort());
        // The same object every time: made once, for the connection.
        assertThat(texts).allSatisfy(text -> assertThat(text).isSameAs(texts.get(0)));
    }

    @Test
    void absoluteFormTargetsKeepTheirQuery() throws Exception {
        start(ECHO);
        send("GET http://h?next=/admin HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().body()).isEqualTo("GET /?next=/admin|");
    }

    @Test
    void aMalformedChunkedBodyNeverReachesTheHandler() throws Exception {
        var calls = new AtomicInteger();
        start(exchange -> {
            calls.incrementAndGet();
            ECHO.handle(exchange);
        });
        send("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n2\r\n{}\r\nZZZ\r\n\r\n");
        assertThat(read().status()).isEqualTo(400);
        assertThat(closed()).isTrue();
        assertThat(calls).hasValue(0);
    }

    @Test
    void aRejectionNeverOvertakesTheResponseToAnEarlierRequest() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        start(exchange -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ECHO.handle(exchange);
        });
        // The second request declares a body over the limit while the first is still running.
        send("GET /first HTTP/1.1\r\nHost: h\r\n\r\nPOST /second HTTP/1.1\r\nHost: h\r\nContent-Length: 999999\r\n\r\n");
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(200);
        release.countDown();
        var first = read();
        assertThat(first.status()).isEqualTo(200);
        assertThat(first.body()).isEqualTo("GET /first|");
        assertThat(read().status()).isEqualTo(413);
        assertThat(closed()).isTrue();
    }

    @Test
    void pipelinedRequestsBeyondTheQueueCloseTheConnection() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        start(exchange -> {
            calls.incrementAndGet();
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ECHO.handle(exchange);
        });
        // All in one write, so the decoder has them before reading stops.
        send("GET /x HTTP/1.1\r\nHost: h\r\n\r\n".repeat(200));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(closed()).isTrue();
        release.countDown();
        assertThat(calls.get()).isLessThanOrEqualTo(1);
    }

    @Test
    void theResponseBufferMayBeReusedAfterRespondReturns() throws Exception {
        start(exchange -> {
            byte[] bytes = "original".getBytes(StandardCharsets.UTF_8);
            exchange.respond(200, TEXT, ByteBuffer.wrap(bytes));
            Arrays.fill(bytes, (byte) 'X');
        });
        for (int i = 0; i < 20; i++) {
            send("GET / HTTP/1.1\r\nHost: h\r\n\r\n");
            assertThat(read().body()).isEqualTo("original");
        }
    }

    @Test
    void anInvalidStatusFailsBeforeCommitAndTheConnectionIsNotLeftHanging() throws Exception {
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        start(exchange -> {
            try {
                exchange.respond(-1, TEXT, ByteBuffer.allocate(0));
            } catch (RuntimeException e) {
                seen.add("committed:" + exchange.isCommitted());
                exchange.respond(500, TEXT, ByteBuffer.allocate(0));
            }
        });
        send("GET / HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().status()).isEqualTo(500);
        assertThat(seen).containsExactly("committed:false");
    }

    @Test
    void terminateWaitsForTheWriteAndReportsIt() throws Exception {
        List<Boolean> results = Collections.synchronizedList(new ArrayList<>());
        var both = new CountDownLatch(2);
        start(exchange -> {
            exchange.respond(200, TEXT, ByteBuffer.wrap("ok".getBytes(StandardCharsets.UTF_8)));
            results.add(exchange.terminate(true));
            both.countDown();
        });
        send("GET / HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().body()).isEqualTo("ok");
        send("GET / HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().body()).isEqualTo("ok");
        // The client can have the response before the handler has noted its result.
        assertThat(both.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(results).containsExactly(true, true);
    }

    @Test
    void streamsAResponseAndEnforcesItsDeclaredLength() throws Exception {
        byte[] payload = "x".repeat(40_000).getBytes(StandardCharsets.UTF_8);
        start(exchange -> {
            if (exchange.path().equals("/bad")) {
                try {
                    exchange.respond(200, TEXT, DataStream.ofInputStream(new ByteArrayInputStream(payload), null, 3));
                } catch (RuntimeException e) {
                    // expected
                }
            } else {
                exchange.respond(200, TEXT, DataStream.ofInputStream(new ByteArrayInputStream(payload)));
            }
        });
        send("GET /ok HTTP/1.1\r\nHost: h\r\n\r\n");
        var response = read();
        assertThat(response.headers()).containsEntry("transfer-encoding", "chunked");
        assertThat(response.body()).hasSize(payload.length);
        send("GET /bad HTTP/1.1\r\nHost: h\r\n\r\n");
        var all = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        assertThat(all.length()).isLessThan(1000);
    }

    @Test
    void aContinueOwedBehindAnEarlierResponseIsSentInItsTurn() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        start(exchange -> {
            if (exchange.path().equals("/first")) {
                entered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            ECHO.handle(exchange);
        });
        // One write: the first request, and the head of a second that waits for 100 Continue.
        send("GET /first HTTP/1.1\r\nHost: h\r\n\r\n"
                + "POST /second HTTP/1.1\r\nHost: h\r\nExpect: 100-continue\r\nContent-Length: 2\r\n\r\n");
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(100);
        release.countDown();
        assertThat(read().body()).isEqualTo("GET /first|");
        assertThat(read().status()).isEqualTo(100);
        send("ok");
        assertThat(read().body()).isEqualTo("POST /second|ok");
    }

    @Test
    void aHeadThatDoesNotArriveInTimeClosesTheConnection() throws Exception {
        start(ECHO, Duration.ofSeconds(1));
        long start = System.nanoTime();
        boolean closed = false;
        try {
            for (char c : "GET / HTTP/1.1\r\nHost: h\r\nX-Test: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa".toCharArray()) {
                send(String.valueOf(c));
                Thread.sleep(300);
            }
        } catch (IOException e) {
            closed = true;
        }
        assertThat(closed || closed()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(8));
    }

    @Test
    void aWholeHeadNeverTripsTheHeadTimer() throws Exception {
        start(ECHO, Duration.ofSeconds(1));
        send("GET /a HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().body()).isEqualTo("GET /a|");
        Thread.sleep(1500);
        send("GET /b HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().body()).isEqualTo("GET /b|");
    }

    @Test
    void rejectsInvalidTargets() throws Exception {
        start(ECHO);
        send("GET http://h#fragment/admin HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().status()).isEqualTo(400);
        assertThat(HttpRequestHandler.validTarget("/a?b=c")).isTrue();
        assertThat(HttpRequestHandler.validTarget("http://h:80/a")).isTrue();
        assertThat(HttpRequestHandler.validTarget("ftp://h/a")).isFalse();
        assertThat(HttpRequestHandler.validTarget("http://u@h/a")).isFalse();
        assertThat(HttpRequestHandler.validTarget("http:///a")).isFalse();
    }

    @Test
    void aPartialHeadBehindACompleteRequestIsHeldToTheHeadDeadline() throws Exception {
        start(ECHO, Duration.ofSeconds(1));
        // One write: a complete request, then the beginning of another that never completes.
        send("GET /a HTTP/1.1\r\nHost: h\r\n\r\nGET /b HTTP/1.1\r\nHost:");
        assertThat(read().body()).isEqualTo("GET /a|");
        long start = System.nanoTime();
        assertThat(closed()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(8));
    }

    @Test
    void validatesTheStructureOfAnAbsoluteFormAuthority() {
        assertThat(HttpRequestHandler.validTarget("http://:/admin")).isFalse();
        assertThat(HttpRequestHandler.validTarget("http://h:abc/admin")).isFalse();
        assertThat(HttpRequestHandler.validTarget("http://[bad]/admin")).isFalse();
        assertThat(HttpRequestHandler.validTarget("http://[::1]:8080/a")).isTrue();
    }

    @Test
    void aStreamedHeadResponseCarriesNoBodyFraming() throws Exception {
        byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);
        start(exchange -> exchange.respond(200, TEXT, DataStream.ofInputStream(new ByteArrayInputStream(payload))));
        // A HEAD whose response would be chunked, then a GET on the same connection, in one write.
        send("HEAD / HTTP/1.1\r\nHost: h\r\n\r\nGET / HTTP/1.1\r\nHost: h\r\n\r\n");
        var head = new ByteArrayOutputStream();
        InputStream in = socket.getInputStream();
        // Read exactly the HEAD response's head.
        int state = 0;
        while (state < 4) {
            int c = in.read();
            head.write(c);
            state = (c == '\r' && (state == 0 || state == 2)) || (c == '\n' && (state == 1 || state == 3))
                    ? state + 1
                    : (c == '\r' ? 1 : 0);
        }
        assertThat(head.toString(StandardCharsets.ISO_8859_1)).startsWith("HTTP/1.1 200")
                .doesNotContainIgnoringCase("transfer-encoding");
        // What follows must be the GET's response, not a chunk terminator left over from the HEAD.
        var get = read();
        assertThat(get.status()).isEqualTo(200);
        assertThat(get.body()).isEqualTo("hello");
    }

    @Test
    void aHeadWhoseLinesWereConsumedButNeverCompletedIsHeldToTheDeadline() throws Exception {
        start(ECHO, Duration.ofSeconds(1));
        // Complete lines, which the decoder consumes, but no blank line to end the head.
        send("GET / HTTP/1.1\r\nHost: h\r\n");
        long start = System.nanoTime();
        assertThat(closed()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(8));
    }

    @Test
    void aPipelinedHeadEndingAfterALineIsHeldToTheDeadline() throws Exception {
        start(ECHO, Duration.ofSeconds(1));
        send("GET /a HTTP/1.1\r\nHost: h\r\n\r\nGET /b HTTP/1.1\r\nHost: h\r\n");
        assertThat(read().body()).isEqualTo("GET /a|");
        long start = System.nanoTime();
        assertThat(closed()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(8));
    }

    @Test
    void aBodyThatFailsToCloseDoesNotLoseTheHeadResponse() throws Exception {
        start(exchange -> {
            var body = new ByteArrayInputStream(new byte[4]) {
                @Override
                public void close() throws IOException {
                    throw new IOException("cannot close");
                }
            };
            exchange.respond(200, TEXT, DataStream.ofInputStream(body));
        });
        send("HEAD / HTTP/1.1\r\nHost: h\r\n\r\nHEAD / HTTP/1.1\r\nHost: h\r\n\r\n");
        for (int i = 0; i < 2; i++) {
            var head = new ByteArrayOutputStream();
            InputStream in = socket.getInputStream();
            int state = 0;
            while (state < 4) {
                int c = in.read();
                assertThat(c).isGreaterThanOrEqualTo(0);
                head.write(c);
                state = (c == '\r' && (state == 0 || state == 2)) || (c == '\n' && (state == 1 || state == 3))
                        ? state + 1
                        : (c == '\r' ? 1 : 0);
            }
            assertThat(head.toString(StandardCharsets.ISO_8859_1)).startsWith("HTTP/1.1 200");
        }
    }

    @Test
    void doesNotReadAResponseBufferAfterRespondReturns() throws Exception {
        // Responds from an array larger than the body, as a pooled buffer is, and overwrites the array as soon as
        // respond has returned. The channel's event loop is held busy until then, so it cannot have written, or
        // read, anything of the response before the array changed.
        start(exchange -> {
            int length = Integer.parseInt(exchange.rawQuery());
            byte[] pooled = new byte[Math.max(4096, Integer.highestOneBit(length) * 2)];
            Arrays.fill(pooled, 0, length, (byte) 'r');
            var held = new CountDownLatch(1);
            var overwritten = new CountDownLatch(1);
            try {
                var field = exchange.getClass().getDeclaredField("ctx");
                field.setAccessible(true);
                var loop = ((ChannelHandlerContext) field.get(exchange)).channel().eventLoop();
                loop.execute(() -> {
                    held.countDown();
                    try {
                        overwritten.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                held.await(10, TimeUnit.SECONDS);
            } catch (ReflectiveOperationException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
            try {
                exchange.respond(200, TEXT, ByteBuffer.wrap(pooled, 0, length));
            } finally {
                Arrays.fill(pooled, (byte) 'Z');
                overwritten.countDown();
            }
        });
        for (int length : new int[] {100, 700_000, 5}) {
            send("GET /?" + length + " HTTP/1.1\r\nHost: h\r\n\r\n");
            var response = read();
            assertThat(response.status()).isEqualTo(200);
            assertThat(response.body()).hasSize(length).isEqualTo("r".repeat(length));
        }
    }

    private void startWithBodyLimit(ExchangeHandler handler, long maxBodyBytes) throws IOException {
        var config = new ServerConfig(
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                true,
                null,
                Set.of(),
                List.of(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)),
                maxBodyBytes,
                1024,
                Duration.ofSeconds(60),
                Duration.ofSeconds(30),
                null,
                100,
                0,
                Duration.ofSeconds(2),
                null);
        server = new NettyServer(config, handler);
        server.start();
        socket = new Socket();
        socket.connect(server.localAddresses().get(0));
        socket.setSoTimeout(10_000);
    }

    /** Answers with the body's length and a checksum. */
    private static final ExchangeHandler MEASURES_THE_BODY = exchange -> {
        var body = exchange.readBody(Long.MAX_VALUE);
        var crc = new java.util.zip.CRC32();
        int length = body.remaining();
        crc.update(body);
        exchange.respond(200, TEXT, ByteBuffer.wrap((length + ":" + crc.getValue()).getBytes(StandardCharsets.UTF_8)));
    };

    private static String measured(byte[] body) {
        var crc = new java.util.zip.CRC32();
        crc.update(body);
        return body.length + ":" + crc.getValue();
    }

    private static byte[] pattern(int length) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) {
            bytes[i] = (byte) ('a' + i % 23);
        }
        return bytes;
    }

    @Test
    void readsBodiesOnBothSidesOfEveryGrowthStep() throws Exception {
        startWithBodyLimit(MEASURES_THE_BODY, 16 * 1024 * 1024);
        // The first array is 64 KB; it grows to 256 KB, 1 MB and then the length, or to the length at once when
        // that is less than a quarter more.
        int[] lengths = {
                0,
                1,
                64 * 1024,
                64 * 1024 + 1,
                256 * 1024,
                256 * 1024 + 1,
                320 * 1024 - 1,
                1024 * 1024 + 12,
                3_000_000};
        for (int length : lengths) {
            byte[] body = pattern(length);
            send("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: " + length + "\r\n\r\n");
            socket.getOutputStream().write(body);
            socket.getOutputStream().flush();
            var response = read();
            assertThat(response.status()).isEqualTo(200);
            assertThat(response.body()).as("length " + length).isEqualTo(measured(body));
        }
    }

    @Test
    void readsChunkedBodiesThatGrowByDoubling() throws Exception {
        startWithBodyLimit(MEASURES_THE_BODY, 16 * 1024 * 1024);
        for (int length : new int[] {1, 70_000, 300_000}) {
            byte[] body = pattern(length);
            send("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n");
            var out = socket.getOutputStream();
            for (int at = 0; at < length;) {
                int n = Math.min(4000, length - at);
                out.write((Integer.toHexString(n) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(body, at, n);
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                at += n;
            }
            out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            var response = read();
            assertThat(response.status()).isEqualTo(200);
            assertThat(response.body()).as("length " + length).isEqualTo(measured(body));
        }
    }

    /** With a limit above what an array holds, a longer declared length used to be narrowed unchecked. */
    @Test
    void aDeclaredLengthThatNoArrayCanHoldIsRefusedWhateverTheLimit() throws Exception {
        for (String length : new String[] {"4294967296", "2147483648", "2147483640"}) {
            if (server != null) {
                stop();
            }
            startWithBodyLimit(MEASURES_THE_BODY, Long.MAX_VALUE);
            send("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: " + length + "\r\n\r\n");
            assertThat(read().status()).as("Content-Length " + length).isEqualTo(413);
        }
    }
}
