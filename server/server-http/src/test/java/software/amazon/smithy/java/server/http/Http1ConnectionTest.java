/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.management.ThreadMXBean;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.core.ExchangeHandler;
import software.amazon.smithy.java.server.core.ServerHttpException;

class Http1ConnectionTest {

    private static final HttpHeaders TEXT = HttpHeaders.of(Map.of("content-type", List.of("text/plain")));

    private HttpServer server;
    private Socket socket;

    @AfterEach
    void stop() throws Exception {
        if (socket != null) {
            socket.close();
        }
        if (server != null) {
            server.shutdown().get(10, TimeUnit.SECONDS);
        }
    }

    /** Echoes "METHOD path?query|header x-test|body". */
    private static final ExchangeHandler ECHO = exchange -> {
        var body = exchange.readBody(1024);
        String text = exchange.method() + " " + exchange.path()
                + (exchange.rawQuery() == null ? "" : "?" + exchange.rawQuery())
                + "|" + exchange.headers().firstValue("x-test")
                + "|" + StandardCharsets.UTF_8.decode(body);
        exchange.respond(200, TEXT, ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
    };

    private void start(ExchangeHandler handler) throws IOException {
        start(handler, Duration.ofSeconds(60), Duration.ofSeconds(30), Duration.ofSeconds(5));
    }

    private void start(ExchangeHandler handler, Duration idle, Duration read, Duration grace) throws IOException {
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
                idle,
                read,
                null,
                100,
                0,
                grace,
                null);
        server = new HttpServer(config, handler);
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
        return read(false);
    }

    private Response read(boolean headOnly) throws IOException {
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
        if (headOnly || status == 100) {
            return new Response(status, headers, body);
        }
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
        return socket.getInputStream().read() < 0;
    }

    @Test
    void servesKeepAliveRequestsAndReusesTheConnection() throws Exception {
        start(ECHO);
        for (int i = 0; i < 3; i++) {
            send("POST /a/b?x=" + i + " HTTP/1.1\r\nHost: h\r\nX-Test: v" + i + "\r\nContent-Length: 3\r\n\r\nabc");
            var response = read();
            assertThat(response.status()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("POST /a/b?x=" + i + "|v" + i + "|abc");
            assertThat(response.headers()).containsEntry("content-type", "text/plain").doesNotContainKey("connection");
        }
    }

    @Test
    void makesThePeersAddressTextOncePerConnection() throws Exception {
        var texts = new CopyOnWriteArrayList<String>();
        start(exchange -> {
            texts.add(exchange.remoteAddressText());
            texts.add(exchange.remoteAddressText());
            ECHO.handle(exchange);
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
    void servesPipelinedRequestsInOrder() throws Exception {
        start(ECHO);
        send("GET /1 HTTP/1.1\r\nHost: h\r\n\r\nPOST /2 HTTP/1.1\r\nHost: h\r\nContent-Length: 2\r\n\r\nhiGET /3 HTTP/1.1\r\n"
                + "Host: h\r\n\r\n");
        assertThat(read().body()).isEqualTo("GET /1|null|");
        assertThat(read().body()).isEqualTo("POST /2|null|hi");
        assertThat(read().body()).isEqualTo("GET /3|null|");
    }

    @Test
    void readsARequestThatArrivesInPieces() throws Exception {
        start(ECHO);
        String request = "POST /slow HTTP/1.1\r\nHost: h\r\nX-Test: split\r\nContent-Length: 5\r\n\r\nhello";
        for (char c : request.toCharArray()) {
            send(String.valueOf(c));
        }
        assertThat(read().body()).isEqualTo("POST /slow|split|hello");
    }

    @Test
    void decodesChunkedRequestBodies() throws Exception {
        start(ECHO);
        send("POST /c HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n2;ext=1\r\nde\r\n0\r\nX-Trailer: t\r\n\r\n");
        assertThat(read().body()).isEqualTo("POST /c|null|abcde");
        // The connection is still in sync after the trailers.
        send("GET /next HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().body()).isEqualTo("GET /next|null|");
    }

    @Test
    void theBodyBufferIsNotReusedByLaterRequests() throws Exception {
        List<ByteBuffer> bodies = new ArrayList<>();
        start(exchange -> {
            bodies.add(exchange.readBody(1024));
            exchange.respond(200, TEXT, ByteBuffer.allocate(0));
        });
        send("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\n\r\none");
        read();
        send("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\n\r\ntwo");
        read();
        assertThat(StandardCharsets.UTF_8.decode(bodies.get(0)).toString()).isEqualTo("one");
        assertThat(StandardCharsets.UTF_8.decode(bodies.get(1)).toString()).isEqualTo("two");
    }

    @Test
    void rejectsABodyOverTheLimitBeforeReadingIt() throws Exception {
        start(exchange -> {
            try {
                exchange.readBody(4);
            } catch (ServerHttpException e) {
                exchange.respond(e.statusCode(), TEXT, ByteBuffer.allocate(0));
            }
        });
        send("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 100000\r\n\r\n");
        var response = read();
        assertThat(response.status()).isEqualTo(413);
        assertThat(closed()).isTrue();
    }

    @Test
    void discardsASmallUnreadBodyAndKeepsTheConnection() throws Exception {
        start(exchange -> exchange.respond(200, TEXT, ByteBuffer.wrap("ok".getBytes(StandardCharsets.UTF_8))));
        send("POST /1 HTTP/1.1\r\nHost: h\r\nContent-Length: 4\r\n\r\nbodyGET /2 HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().body()).isEqualTo("ok");
        assertThat(read().body()).isEqualTo("ok");
    }

    @Test
    void rejectsContentLengthWithTransferEncoding() throws Exception {
        start(ECHO);
        send("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\nTransfer-Encoding: chunked\r\n\r\n");
        assertThat(read().status()).isEqualTo(400);
        assertThat(closed()).isTrue();
    }

    @Test
    void rejectsConflictingContentLengths() throws Exception {
        start(ECHO);
        send("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\nContent-Length: 4\r\n\r\n");
        assertThat(read().status()).isEqualTo(400);
    }

    @Test
    void rejectsWhitespaceBeforeTheColon() throws Exception {
        start(ECHO);
        send("GET / HTTP/1.1\r\nHost : h\r\n\r\n");
        assertThat(read().status()).isEqualTo(400);
    }

    @Test
    void rejectsFoldedHeaders() throws Exception {
        start(ECHO);
        send("GET / HTTP/1.1\r\nHost: h\r\nX-Test: a\r\n b\r\n\r\n");
        assertThat(read().status()).isEqualTo(400);
    }

    @Test
    void rejectsBareLineFeeds() throws Exception {
        start(ECHO);
        send("GET / HTTP/1.1\r\nHost: h\nX-Test: a\r\n\r\n");
        assertThat(read().status()).isEqualTo(400);
    }

    @Test
    void rejectsAMissingOrRepeatedHost() throws Exception {
        start(ECHO);
        send("GET / HTTP/1.1\r\nX-Test: a\r\n\r\n");
        assertThat(read().status()).isEqualTo(400);
        socket.close();
        socket = new Socket();
        socket.connect(server.localAddresses().get(0));
        send("GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n");
        assertThat(read().status()).isEqualTo(400);
    }

    @Test
    void rejectsUnsupportedVersionsAndEncodings() throws Exception {
        start(ECHO);
        send("GET / HTTP/2.0\r\nHost: h\r\n\r\n");
        assertThat(read().status()).isEqualTo(505);
        socket.close();
        socket = new Socket();
        socket.connect(server.localAddresses().get(0));
        send("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: gzip\r\n\r\n");
        assertThat(read().status()).isEqualTo(501);
    }

    @Test
    void rejectsAHeadOverTheLimit() throws Exception {
        start(ECHO);
        send("GET / HTTP/1.1\r\nHost: h\r\nX-Test: " + "a".repeat(2000) + "\r\n\r\n");
        assertThat(read().status()).isEqualTo(431);
        socket.close();
        socket = new Socket();
        socket.connect(server.localAddresses().get(0));
        send("GET /" + "a".repeat(2000) + " HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().status()).isEqualTo(414);
    }

    @Test
    void honoursConnectionCloseAndHttp10() throws Exception {
        start(ECHO);
        send("GET /a HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n");
        var response = read();
        assertThat(response.headers()).containsEntry("connection", "close");
        assertThat(closed()).isTrue();
        socket.close();
        socket = new Socket();
        socket.connect(server.localAddresses().get(0));
        send("GET /b HTTP/1.0\r\n\r\n");
        assertThat(read().body()).isEqualTo("GET /b|null|");
        assertThat(closed()).isTrue();
    }

    @Test
    void answersExpectContinueOnlyWhenTheBodyIsRead() throws Exception {
        start(ECHO);
        send("POST /e HTTP/1.1\r\nHost: h\r\nExpect: 100-continue\r\nContent-Length: 2\r\n\r\n");
        assertThat(read().status()).isEqualTo(100);
        send("ok");
        assertThat(read().body()).isEqualTo("POST /e|null|ok");
    }

    @Test
    void headResponsesCarryTheLengthButNoBody() throws Exception {
        start(ECHO);
        send("HEAD /h HTTP/1.1\r\nHost: h\r\n\r\nGET /after HTTP/1.1\r\nHost: h\r\n\r\n");
        var head = read(true);
        assertThat(head.headers()).containsEntry("content-length", "13");
        assertThat(read().body()).isEqualTo("GET /after|null|");
    }

    @Test
    void streamsAResponseOfUnknownLengthInChunks() throws Exception {
        byte[] payload = "x".repeat(40_000).getBytes(StandardCharsets.UTF_8);
        start(exchange -> exchange.respond(200, TEXT, DataStream.ofInputStream(new ByteArrayInputStream(payload))));
        send("GET / HTTP/1.1\r\nHost: h\r\n\r\n");
        var response = read();
        assertThat(response.headers()).containsEntry("transfer-encoding", "chunked");
        assertThat(response.body()).hasSize(payload.length);
        send("GET / HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().body()).hasSize(payload.length);
    }

    @Test
    void streamsARequestBody() throws Exception {
        start(exchange -> {
            try (var stream = exchange.bodyStream()) {
                int total = stream.readAllBytes().length;
                exchange.respond(200, TEXT, ByteBuffer.wrap(String.valueOf(total).getBytes(StandardCharsets.UTF_8)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        send("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 50000\r\n\r\n" + "y".repeat(50_000));
        assertThat(read().body()).isEqualTo("50000");
        send("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nabcd\r\n0\r\n\r\n");
        assertThat(read().body()).isEqualTo("4");
    }

    @Test
    void sendsLargeBodiesWithoutCopyingThemIntoTheHeadBuffer() throws Exception {
        byte[] payload = "z".repeat(200_000).getBytes(StandardCharsets.UTF_8);
        start(exchange -> exchange.respond(200, TEXT, ByteBuffer.wrap(payload)));
        send("GET / HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().body()).hasSize(payload.length);
    }

    @Test
    void aHandlerThatDoesNotRespondGetsA500() throws Exception {
        start(exchange -> {
            throw new IllegalStateException("boom");
        });
        send("GET / HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().status()).isEqualTo(500);
        assertThat(closed()).isTrue();
    }

    @Test
    void closesIdleConnections() throws Exception {
        start(ECHO, Duration.ofSeconds(1), Duration.ofSeconds(30), Duration.ofSeconds(5));
        send("GET / HTTP/1.1\r\nHost: h\r\n\r\n");
        read();
        long start = System.nanoTime();
        assertThat(closed()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(500),
                Duration.ofSeconds(5));
    }

    @Test
    void closesConnectionsThatStallMidRequest() throws Exception {
        start(ECHO, Duration.ofSeconds(60), Duration.ofSeconds(1), Duration.ofSeconds(5));
        send("GET / HTTP/1.1\r\nHost:");
        assertThat(closed()).isTrue();
    }

    @Test
    void aHeadThatTricklesInIsClosedAtTheHeadDeadline() throws Exception {
        start(ECHO, Duration.ofSeconds(60), Duration.ofSeconds(1), Duration.ofSeconds(5));
        long start = System.nanoTime();
        boolean closed = false;
        try {
            // One byte every 300 ms never lets a per-read timeout expire.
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
    void absoluteFormTargetsKeepTheirQuery() throws Exception {
        start(ECHO);
        send("GET http://h?next=/admin HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().body()).isEqualTo("GET /?next=/admin|null|");
        send("GET http://h/a/b?x=y HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().body()).isEqualTo("GET /a/b?x=y|null|");
        send("GET http://h HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().body()).isEqualTo("GET /|null|");
    }

    @Test
    void aStreamLongerThanItsDeclaredLengthNeverSendsTheExcess() throws Exception {
        byte[] payload = "123456789".getBytes(StandardCharsets.UTF_8);
        start(exchange -> {
            try {
                exchange.respond(200, TEXT, DataStream.ofInputStream(new ByteArrayInputStream(payload), null, 3));
            } catch (RuntimeException e) {
                // expected: the stream broke its declared length
            }
        });
        send("GET / HTTP/1.1\r\nHost: h\r\n\r\n");
        var all = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        assertThat(all).contains("content-length: 3").doesNotContain("123456789").doesNotContain("456");
    }

    @Test
    void terminateDiscardsTheUnreadBodyBeforeTheExchangeIsReportedComplete() throws Exception {
        List<String> events = new ArrayList<>();
        start(exchange -> {
            exchange.respond(200, TEXT, ByteBuffer.wrap("ok".getBytes(StandardCharsets.UTF_8)));
            events.add("terminated:" + exchange.terminate(true));
        });
        send("POST /1 HTTP/1.1\r\nHost: h\r\nContent-Length: 4\r\n\r\nbodyGET /2 HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().body()).isEqualTo("ok");
        assertThat(read().body()).isEqualTo("ok");
        assertThat(events).containsExactly("terminated:true", "terminated:true");
    }

    /** Like the pipeline: a transport-level failure reading the body becomes a plain status response. */
    private static final ExchangeHandler ECHO_OR_STATUS = exchange -> {
        try {
            ECHO.handle(exchange);
        } catch (ServerHttpException e) {
            exchange.respond(e.statusCode(), TEXT, ByteBuffer.allocate(0));
        }
    };

    private void reconnect() throws IOException {
        socket.close();
        socket = new Socket();
        socket.connect(server.localAddresses().get(0));
        socket.setSoTimeout(10_000);
    }

    @Test
    void rejectsMalformedChunkSizesExtensionsAndTrailers() throws Exception {
        start(ECHO_OR_STATUS);
        for (String body : List.of(
                "1junk\r\nx\r\n0\r\n\r\n",
                "0x10\r\n\r\n",
                "1 \r\nx\r\n0\r\n\r\n",
                "1;ext=\u0001\r\nx\r\n0\r\n\r\n",
                "1\r\nxy\r\n0\r\n\r\n",
                "1\r\nx\r\n0\r\nbogus-trailer\r\n\r\n",
                "1\r\nx\r\n0\r\n: novalue\r\n\r\n")) {
            send("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n" + body
                    + "GET /smuggled HTTP/1.1\r\nHost: h\r\n\r\n");
            assertThat(read().status()).as(body).isEqualTo(400);
            // The connection is closed: nothing after the malformed body is treated as a request.
            assertThat(closed()).as(body).isTrue();
            reconnect();
        }
        // Well-formed extensions and trailers are still accepted.
        send("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n"
                + "2;a=b;c\r\nhi\r\n0\r\nX-T: v\r\nX-U:\r\n\r\n");
        assertThat(read().body()).isEqualTo("POST /|null|hi");
    }

    @Test
    void readsChunkedFramingSplitAcrossReads() throws Exception {
        start(ECHO);
        String request = "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n"
                + "a;x=y\r\n0123456789\r\n3\r\nabc\r\n0\r\nX-T: v\r\n\r\nGET /n HTTP/1.1\r\nHost: h\r\n\r\n";
        for (char c : request.toCharArray()) {
            send(String.valueOf(c));
        }
        assertThat(read().body()).isEqualTo("POST /|null|0123456789abc");
        assertThat(read().body()).isEqualTo("GET /n|null|");
    }

    @Test
    void validatesTheWholeAbsoluteFormTarget() throws Exception {
        start(ECHO);
        for (String target : List.of(
                "http://h#fragment/admin",
                "ht\u0001tp://h/admin",
                "ftp://h/admin",
                "http:///admin",
                "http://user@h/admin",
                "//h/admin#x")) {
            send("GET " + target + " HTTP/1.1\r\nHost: h\r\n\r\n");
            assertThat(read().status()).as(target).isEqualTo(400);
            reconnect();
        }
    }

    @Test
    void aClosingConnectionDoesNotWaitForAnUnreadBody() throws Exception {
        List<String> events = new ArrayList<>();
        start(exchange -> {
            exchange.respond(401, TEXT, ByteBuffer.allocate(0));
            long start = System.nanoTime();
            exchange.terminate(true);
            events.add(Duration.ofNanos(System.nanoTime() - start).toMillis() < 1000 ? "prompt" : "slow");
        });
        // The body is declared and never sent. Termination must not sit reading it.
        send("POST / HTTP/1.1\r\nHost: h\r\nConnection: close\r\nContent-Length: 64000\r\n\r\n");
        assertThat(read().status()).isEqualTo(401);
        Thread.sleep(200);
        assertThat(events).containsExactly("prompt");
        socket.shutdownOutput();
        assertThat(closed()).isTrue();
    }

    @Test
    void aRejectedClosingRequestStillDeliversItsResponseWhileTheBodyKeepsArriving() throws Exception {
        start(exchange -> exchange.respond(401, TEXT, ByteBuffer.wrap("denied".getBytes(StandardCharsets.UTF_8))));
        String head = "POST / HTTP/1.1\r\nHost: h\r\nConnection: close\r\nContent-Length: 200000\r\n\r\n";
        send(head + "b".repeat(20_000));
        // The client is still sending when the server has already answered and is closing.
        Thread.sleep(200);
        try {
            send("b".repeat(20_000));
        } catch (IOException e) {
            // The server may already have closed its side; what matters is that the response is readable.
        }
        var response = read();
        assertThat(response.status()).isEqualTo(401);
        assertThat(response.body()).isEqualTo("denied");
    }

    @Test
    void aConnectionWhoseWaitWasTimedOutDoesNoMoreIo() throws Exception {
        var entered = new CountDownLatch(1);
        var failures = Collections.synchronizedList(new ArrayList<String>());
        var done = new CountDownLatch(1);
        var connection = new AtomicReference<Http1Connection>();
        start(exchange -> {
            connection.set((Http1Connection) exchange);
            entered.countDown();
            try {
                exchange.readBody(1024);
                failures.add("read succeeded");
            } catch (RuntimeException e) {
                failures.add("read failed");
            }
            try {
                // Error handling tries to answer. The timeout claim is final: nothing may be written.
                exchange.respond(500, TEXT, ByteBuffer.wrap("late".getBytes(StandardCharsets.UTF_8)));
                failures.add("write succeeded");
            } catch (RuntimeException e) {
                failures.add("write failed");
            }
            done.countDown();
        });
        // A body is declared and never sent, so the handler blocks reading it.
        send("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 10\r\n\r\n");
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(200);
        // The sweeper, far in the future: it claims the read and closes the socket.
        connection.get().io().sweep(Integer.MAX_VALUE / 8, 1, 1);
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(failures).containsExactly("read failed", "write failed");
        assertThat(socket.getInputStream().readAllBytes()).isEmpty();
    }

    @Test
    void rejectsMalformedChunkExtensionsAndOversizedTrailers() throws Exception {
        start(ECHO_OR_STATUS);
        for (String body : List.of(
                "1;\r\nx\r\n0\r\n\r\n",
                "1;=bad\r\nx\r\n0\r\n\r\n",
                "1;a=\"unterminated\r\nx\r\n0\r\n\r\n",
                "1;a=\r\nx\r\n0\r\n\r\n",
                "1\r\nx\r\n0\r\n" + "A:\r\n".repeat(3000) + "\r\n")) {
            send("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n" + body);
            assertThat(read().status()).as(body.substring(0, Math.min(20, body.length()))).isEqualTo(400);
            reconnect();
        }
        send("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n"
                + "2;a=\"q;u\\\"oted\";b=c;d\r\nhi\r\n0\r\n\r\n");
        assertThat(read().body()).isEqualTo("POST /|null|hi");
    }

    @Test
    void validatesTheStructureOfAnAbsoluteFormAuthority() throws Exception {
        start(ECHO);
        for (String target : List
                .of("http://:/admin", "http://h:abc/admin", "http://[bad]/admin", "http://h:123456/a")) {
            send("GET " + target + " HTTP/1.1\r\nHost: h\r\n\r\n");
            assertThat(read().status()).as(target).isEqualTo(400);
            reconnect();
        }
        send("GET http://[::1]:8080/a HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(read().body()).isEqualTo("GET /a|null|");
    }

    @Test
    void anEndlessChunkExtensionIsRejectedAtTheLineBudgetNotAtItsDelimiter() throws Exception {
        start(ECHO_OR_STATUS);
        for (String prefix : List.of("1;", "1;a=", "1;a=\"")) {
            // No delimiter is ever sent: the server must give up after a few hundred bytes, not wait for one.
            send("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n" + prefix + "x".repeat(1000));
            assertThat(read().status()).as(prefix).isEqualTo(400);
            reconnect();
        }
    }

    @Test
    void theTrailerBudgetCountsEveryByteIncludingTheFinalLine() throws Exception {
        start(ECHO_OR_STATUS);
        // "A:\r\n" is four bytes: 2047 of them plus the final blank line is 8190, within the 8192 budget.
        send("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n1\r\nx\r\n0\r\n"
                + "A:\r\n".repeat(2047) + "\r\n");
        assertThat(read().status()).isEqualTo(200);
        // One more line takes it to 8194, over the budget.
        send("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n1\r\nx\r\n0\r\n"
                + "A:\r\n".repeat(2048) + "\r\n");
        assertThat(read().status()).isEqualTo(400);
    }

    @Test
    void aBodyStreamKeptPastItsExchangeReadsNothingOfTheNextRequest() throws Exception {
        var kept = new AtomicReference<InputStream>();
        start(exchange -> {
            if (exchange.path().equals("/keep")) {
                // As an event stream's reader does: the stream outlives the handler, unread.
                kept.set(exchange.bodyStream());
                exchange.respond(200, TEXT, ByteBuffer.wrap("kept".getBytes(StandardCharsets.UTF_8)));
            } else {
                ECHO.handle(exchange);
            }
        });
        send("POST /keep HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\n\r\nabc");
        assertThat(read().body()).isEqualTo("kept");
        assertThatThrownBy(() -> kept.get().read(new byte[16])).isInstanceOf(IOException.class)
                .hasMessageContaining("ended");
        // The connection carries on, and the next request's body is all there.
        send("POST /next HTTP/1.1\r\nHost: h\r\nContent-Length: 5\r\n\r\nhello");
        assertThat(read().body()).isEqualTo("POST /next|null|hello");
        assertThatThrownBy(() -> kept.get().read(new byte[16])).isInstanceOf(IOException.class);
    }

    @Test
    void anExchangeThatEndsWhileAnotherThreadReadsItsBodyClosesTheConnection() throws Exception {
        var outcome = new CompletableFuture<Integer>();
        start(exchange -> {
            InputStream body = exchange.bodyStream();
            Thread.startVirtualThread(() -> {
                try {
                    outcome.complete(body.read(new byte[16]));
                } catch (IOException e) {
                    outcome.completeExceptionally(e);
                }
            });
            try {
                // Long enough for the reader to be waiting for the body, which is never sent.
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.respond(200, TEXT, ByteBuffer.wrap("early".getBytes(StandardCharsets.UTF_8)));
        });
        send("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\n\r\n");
        assertThat(read().body()).isEqualTo("early");
        // The reader's wait ends with the connection, not with the read timeout.
        assertThat(closed()).isTrue();
        assertThatThrownBy(() -> outcome.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(IOException.class);
    }

    @Test
    void shutdownLetsTheRequestInFlightFinish() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        start(exchange -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.respond(200, TEXT, ByteBuffer.wrap("done".getBytes(StandardCharsets.UTF_8)));
        });
        send("GET / HTTP/1.1\r\nHost: h\r\n\r\n");
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        var shutdown = server.shutdown();
        Thread.sleep(100);
        assertThat(shutdown).isNotDone();
        release.countDown();
        var response = read();
        assertThat(response.body()).isEqualTo("done");
        assertThat(response.headers()).containsEntry("connection", "close");
        shutdown.get(5, TimeUnit.SECONDS);
        assertThat(closed()).isTrue();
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

    @Test
    void doesNotReadAResponseBufferAfterRespondReturns() throws Exception {
        start(respondsFromAnArrayItThenOverwrites());
        // Bodies that are copied behind the head, on both sides of that limit, and one written from its array in
        // several writes.
        for (int length : new int[] {100, 32 * 1024, 32 * 1024 + 1, 700_000, 5}) {
            send("GET /?" + length + " HTTP/1.1\r\nHost: h\r\n\r\n");
            var response = read();
            assertThat(response.status()).isEqualTo(200);
            assertThat(response.body()).hasSize(length).isEqualTo("r".repeat(length));
        }
    }

    /** Bytes that differ from one position to the next, so a misplaced copy shows. */
    private static byte[] pattern(int length) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) {
            bytes[i] = (byte) ('a' + i % 23);
        }
        return bytes;
    }

    /** Reads a body under a limit the test chooses and answers with its length and a checksum, or the status. */
    private static ExchangeHandler measuresTheBody(long maxBytes) {
        return exchange -> {
            String answer;
            int status = 200;
            try {
                var body = exchange.readBody(maxBytes);
                var crc = new java.util.zip.CRC32();
                int length = body.remaining();
                crc.update(body);
                answer = length + ":" + crc.getValue();
            } catch (ServerHttpException e) {
                status = e.statusCode();
                answer = "";
            }
            exchange.respond(status, TEXT, ByteBuffer.wrap(answer.getBytes(StandardCharsets.UTF_8)));
        };
    }

    private static String measured(byte[] body) {
        var crc = new java.util.zip.CRC32();
        crc.update(body);
        return body.length + ":" + crc.getValue();
    }

    @Test
    void readsBodiesOnBothSidesOfEveryGrowthStep() throws Exception {
        start(measuresTheBody(16 * 1024 * 1024));
        // The first array is 64 KB; it grows to 256 KB, 1 MB and then the length, or to the length at once when
        // that is less than a quarter more.
        int[] lengths = {
                0,
                1,
                64 * 1024 - 1,
                64 * 1024,
                64 * 1024 + 1,
                256 * 1024,
                256 * 1024 + 1,
                320 * 1024 - 1,
                320 * 1024,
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
    void readsChunkedBodiesOnBothSidesOfEveryGrowthStep() throws Exception {
        start(measuresTheBody(16 * 1024 * 1024));
        for (int length : new int[] {0, 1, 1023, 1024, 1025, 70_000, 300_000}) {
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

    @Test
    void aChunkedBodyOfExactlyTheLimitIsReadAndOneByteMoreIsRefused() throws Exception {
        start(measuresTheBody(10));
        send("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nabcd\r\n6\r\nefghij\r\n0\r\n\r\n");
        var exact = read();
        assertThat(exact.status()).isEqualTo(200);
        assertThat(exact.body()).isEqualTo(measured("abcdefghij".getBytes(StandardCharsets.UTF_8)));
        send("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nabcd\r\n7\r\nefghijk\r\n0\r\n\r\n");
        assertThat(read().status()).isEqualTo(413);
    }

    @Test
    void aChunkedBodyIsRefusedByALimitOfNothing() throws Exception {
        start(measuresTheBody(0));
        send("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n");
        assertThat(read().body()).isEqualTo("0:0");
        send("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n1\r\na\r\n0\r\n\r\n");
        assertThat(read().status()).isEqualTo(413);
    }

    /**
     * A length that does not fit an {@code int} used to be narrowed after a check against a limit that may be
     * any {@code long}: 4 GiB became an empty body, with its bytes left on the connection as the next request.
     */
    @Test
    void aDeclaredLengthThatNoArrayCanHoldIsRefusedWhateverTheLimit() throws Exception {
        for (String length : new String[] {"4294967296", "2147483648", "2147483647", "2147483640", "8589934592"}) {
            if (server != null) {
                stop();
            }
            start(measuresTheBody(Long.MAX_VALUE));
            send("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: " + length + "\r\n\r\nGET /smuggled HTTP/1.1\r\n"
                    + "Host: h\r\n\r\n");
            var response = read();
            assertThat(response.status()).as("Content-Length " + length).isEqualTo(413);
            // The rest is the body that was declared, not another request: the connection ends.
            assertThat(closed()).as("Content-Length " + length).isTrue();
        }
    }

    /** However much of a body arrives with its head, its first array is not the declared length. */
    @Test
    void theFirstBodyArrayIsSizedFromWhatHasArrived() {
        int cap = 64 * 1024;
        int declared = 48 * 1024 * 1024;
        // Nothing or little buffered: the cap, or the length if that is less.
        assertThat(Http1Connection.firstBodyArray(declared, 0)).isEqualTo(cap);
        assertThat(Http1Connection.firstBodyArray(declared, cap)).isEqualTo(cap);
        assertThat(Http1Connection.firstBodyArray(100, 0)).isEqualTo(100);
        assertThat(Http1Connection.firstBodyArray(100, 100)).isEqualTo(100);
        // More than the cap buffered, which a grown input buffer allows: four times that, not 48 MB.
        assertThat(Http1Connection.firstBodyArray(declared, cap + 1)).isEqualTo(4 * (cap + 1));
        assertThat(Http1Connection.firstBodyArray(declared, 100_000)).isEqualTo(400_000);
        // The length itself once that is less than a quarter more, or all of it is here.
        assertThat(Http1Connection.firstBodyArray(450_000, 100_000)).isEqualTo(450_000);
        assertThat(Http1Connection.firstBodyArray(100_000, 100_000)).isEqualTo(100_000);
        for (int buffered = cap + 1; buffered < declared; buffered += 37_777) {
            int first = Http1Connection.firstBodyArray(declared, buffered);
            assertThat(first).isGreaterThanOrEqualTo(buffered).isLessThan(5 * buffered).isLessThanOrEqualTo(declared);
        }
    }

    /**
     * The same over a socket: once a large head has grown the connection's input buffer, more than 64 KB of a
     * body can arrive with its head, which used to allocate the whole declared length. Whether one read
     * returns that much is up to the transport, so the rule itself is tested above.
     */
    @Test
    void bytesThatArriveWithTheHeadDoNotMakeTheDeclaredLengthTrusted() throws Exception {
        var entered = new CountDownLatch(1);
        var config = new ServerConfig(
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                true,
                null,
                Set.of(),
                List.of(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)),
                64 * 1024 * 1024,
                512 * 1024,
                Duration.ofSeconds(60),
                Duration.ofSeconds(30),
                null,
                100,
                0,
                Duration.ofSeconds(5),
                null);
        var written = new CountDownLatch(1);
        server = new HttpServer(config, exchange -> {
            if (exchange.contentLength() > 0) {
                entered.countDown();
            } else {
                // The first request is answered only when the second is already in the socket, so that the
                // connection reads the second head and its 100 KB of body in one read.
                try {
                    written.await(10, TimeUnit.SECONDS);
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            measuresTheBody(64 * 1024 * 1024).handle(exchange);
        });
        server.start();
        socket = new Socket();
        socket.connect(server.localAddresses().get(0));
        socket.setSoTimeout(10_000);
        // A head of 300 KB grows the input buffer.
        send("GET / HTTP/1.1\r\nHost: h\r\nX-Pad: " + "p".repeat(300_000) + "\r\n\r\n");

        var threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        int declared = 48 * 1024 * 1024;
        byte[] sent = pattern(100_000);
        var head = ("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: " + declared + "\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1);
        byte[] first = new byte[head.length + sent.length];
        System.arraycopy(head, 0, first, 0, head.length);
        System.arraycopy(sent, 0, first, head.length, sent.length);
        long before = threads.getTotalThreadAllocatedBytes();
        // The head and 100 KB of the body in one write, and then nothing.
        socket.getOutputStream().write(first);
        socket.getOutputStream().flush();
        written.countDown();
        assertThat(read().status()).isEqualTo(200);
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        // The handler copies what arrived with the head and then waits for the rest, which never comes.
        Thread.sleep(500);
        long allocated = threads.getTotalThreadAllocatedBytes() - before;
        // Five times what was sent at the most, and the test's own allocation: nowhere near 48 MB.
        assertThat(allocated).isLessThan(8L * 1024 * 1024);
    }
}
