/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.hpack.HpackDecoder;
import software.amazon.smithy.java.http.hpack.HpackEncoder;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.core.ExchangeHandler;

/**
 * HTTP/2 at the level of frames, over plaintext with prior knowledge: flow control, isolation between streams,
 * protocol violations, flood limits, timeouts and shutdown.
 */
class Http2ConnectionTest {

    private static final HttpHeaders TEXT = HttpHeaders.of(Map.of("content-type", List.of("text/plain")));
    private static final int DATA = 0;
    private static final int HEADERS = 1;
    private static final int RST_STREAM = 3;
    private static final int SETTINGS = 4;
    private static final int PING = 6;
    private static final int GOAWAY = 7;
    private static final int WINDOW_UPDATE = 8;
    private static final int CONTINUATION = 9;

    private HttpServer server;
    private final List<Client> clients = new ArrayList<>();

    @AfterEach
    void stop() throws Exception {
        for (var client : clients) {
            client.socket.close();
        }
        if (server != null) {
            server.shutdown().get(20, TimeUnit.SECONDS);
        }
    }

    private static final ExchangeHandler ECHO = exchange -> {
        var body = exchange.readBody(16 * 1024 * 1024);
        String text = exchange.method() + " " + exchange.path() + "|" + exchange.headers().firstValue("host") + "|"
                + StandardCharsets.UTF_8.decode(body);
        exchange.respond(200, TEXT, ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
    };

    private void start(ExchangeHandler handler) {
        start(handler, Duration.ofSeconds(60), Duration.ofSeconds(30));
    }

    private void start(ExchangeHandler handler, Duration idle, Duration read) {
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
                4096,
                idle,
                read,
                null,
                1000,
                0,
                Duration.ofSeconds(3),
                null);
        server = new HttpServer(config, handler);
        server.start();
    }

    /** A frame from the server. A HEADERS frame carries its decoded fields. */
    private record Frame(int type, int flags, int stream, byte[] payload, List<String> fields) {
        int errorCode() {
            int at = type == GOAWAY ? 4 : 0;
            return ByteBuffer.wrap(payload, at, 4).getInt();
        }
    }

    /** A minimal HTTP/2 client that speaks in frames. */
    private final class Client {
        final Socket socket = new Socket();
        final DataInputStream in;
        final HpackEncoder encoder = new HpackEncoder();
        final HpackDecoder decoder = new HpackDecoder();

        Client(boolean preface) throws IOException {
            socket.connect(server.localAddresses().get(0));
            socket.setSoTimeout(10_000);
            in = new DataInputStream(socket.getInputStream());
            clients.add(this);
            if (preface) {
                socket.getOutputStream().write(Connection.H2_PREFACE);
                frame(SETTINGS, 0, 0, new byte[0]);
            }
        }

        void frame(int type, int flags, int stream, byte[] payload) throws IOException {
            byte[] frame = Http2Connection.frame(type, flags, stream, payload.length);
            System.arraycopy(payload, 0, frame, 9, payload.length);
            socket.getOutputStream().write(frame);
            socket.getOutputStream().flush();
        }

        byte[] block(String... fields) throws IOException {
            var out = new ByteArrayOutputStream();
            encoder.beginHeaderBlock(out);
            for (int i = 0; i < fields.length; i += 2) {
                encoder.encodeHeader(out, fields[i], fields[i + 1], false);
            }
            return out.toByteArray();
        }

        void post(int stream, boolean end, String... extra) throws IOException {
            request(stream, end, "POST", "/p", extra);
        }

        void request(int stream, boolean end, String method, String path, String... extra) throws IOException {
            var fields =
                    new ArrayList<>(List.of(":method", method, ":scheme", "http", ":path", path, ":authority", "h"));
            fields.addAll(List.of(extra));
            frame(HEADERS, 0x4 | (end ? 0x1 : 0), stream, block(fields.toArray(String[]::new)));
        }

        void data(int stream, boolean end, byte[] bytes) throws IOException {
            frame(DATA, end ? 0x1 : 0, stream, bytes);
        }

        Frame read() throws IOException {
            int length = (in.readUnsignedByte() << 16) | in.readUnsignedShort();
            int type = in.readUnsignedByte();
            int flags = in.readUnsignedByte();
            int stream = in.readInt() & 0x7FFFFFFF;
            byte[] payload = in.readNBytes(length);
            // Every header block is decoded as it arrives, in order: the compression state is per connection.
            List<String> fields = type == HEADERS ? decoder.decode(payload) : List.of();
            return new Frame(type, flags, stream, payload, fields);
        }

        Frame await(Predicate<Frame> wanted) throws IOException {
            while (true) {
                Frame frame = read();
                if (wanted.test(frame)) {
                    return frame;
                }
            }
        }

        /** Reads a whole response on a stream: its status and its body. */
        String response(int stream) throws IOException {
            Frame head = await(f -> f.type == HEADERS && f.stream == stream);
            List<String> fields = head.fields;
            assertThat(fields.get(0)).isEqualTo(":status");
            var body = new ByteArrayOutputStream();
            boolean end = (head.flags & 0x1) != 0;
            while (!end) {
                Frame data = await(f -> f.type == DATA && f.stream == stream);
                body.write(data.payload);
                end = (data.flags & 0x1) != 0;
            }
            return fields.get(1) + " " + body.toString(StandardCharsets.UTF_8);
        }

        boolean closed() {
            try {
                while (true) {
                    read();
                }
            } catch (EOFException e) {
                return true;
            } catch (IOException e) {
                return true;
            }
        }
    }

    @Test
    void servesARequestOverPlaintextWithPriorKnowledge() throws Exception {
        start(ECHO);
        var client = new Client(true);
        Frame settings = client.await(f -> f.type == SETTINGS && (f.flags & 0x1) == 0);
        assertThat(settings.payload.length % 6).isZero();
        client.post(1, false);
        client.data(1, true, "hello".getBytes(StandardCharsets.UTF_8));
        assertThat(client.response(1)).isEqualTo("200 POST /p|h|hello");
        // A second stream on the same connection, with no body.
        client.request(3, true, "GET", "/g");
        assertThat(client.response(3)).isEqualTo("200 GET /g|h|");
    }

    @Test
    void acknowledgesSettingsAndPings() throws Exception {
        start(ECHO);
        var client = new Client(true);
        client.await(f -> f.type == SETTINGS && (f.flags & 0x1) != 0);
        client.frame(PING, 0, 0, new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
        Frame ack = client.await(f -> f.type == PING);
        assertThat(ack.flags & 0x1).isEqualTo(1);
        assertThat(ack.payload).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
    }

    @Test
    void aStreamWaitingForItsBodyDoesNotHoldUpOtherStreams() throws Exception {
        start(ECHO);
        var client = new Client(true);
        // Stream 1 sends half its body and stops.
        client.post(1, false, "content-length", "10");
        client.data(1, false, "12345".getBytes(StandardCharsets.UTF_8));
        // Stream 3 is complete and is answered while stream 1 is still open.
        client.post(3, false);
        client.data(3, true, "fast".getBytes(StandardCharsets.UTF_8));
        assertThat(client.response(3)).isEqualTo("200 POST /p|h|fast");
        client.data(1, true, "67890".getBytes(StandardCharsets.UTF_8));
        assertThat(client.response(1)).isEqualTo("200 POST /p|h|1234567890");
    }

    @Test
    void returnsWindowAsTheHandlerTakesData() throws Exception {
        // Answers with the body's length: this client grants the server no more than the default send window.
        start(exchange -> {
            int length = exchange.readBody(16 * 1024 * 1024).remaining();
            exchange.respond(200, TEXT, ByteBuffer.wrap(Integer.toString(length).getBytes(StandardCharsets.UTF_8)));
        });
        var client = new Client(true);
        client.post(1, false);
        // Two megabytes: twice the stream's window, so the server must reopen it for the upload to finish.
        byte[] chunk = new byte[16_384];
        int sent = 0;
        int window = Http2Connection.STREAM_WINDOW;
        while (sent < 2 * 1024 * 1024) {
            if (window < chunk.length) {
                Frame update = client.await(f -> f.type == WINDOW_UPDATE && f.stream == 1);
                window += ByteBuffer.wrap(update.payload).getInt();
                continue;
            }
            client.data(1, false, chunk);
            sent += chunk.length;
            window -= chunk.length;
        }
        client.data(1, true, new byte[0]);
        assertThat(client.response(1)).isEqualTo("200 " + sent);
    }

    @Test
    void aResponseLargerThanThePeersWindowWaitsForWindowUpdates() throws Exception {
        byte[] large = new byte[300_000];
        start(exchange -> exchange.respond(200, TEXT, ByteBuffer.wrap(large)));
        var client = new Client(true);
        client.request(1, true, "GET", "/large");
        Frame head = client.await(f -> f.type == HEADERS && f.stream == 1);
        assertThat(head.fields).contains("content-length", "300000");
        int received = 0;
        boolean end = false;
        while (!end) {
            Frame data = client.await(f -> f.type == DATA && f.stream == 1);
            received += data.payload.length;
            end = (data.flags & 0x1) != 0;
            // The server stops at the window this client granted (65,535) until it is told there is more.
            assertThat(received).isLessThanOrEqualTo(large.length);
            if (!end && received % 65_535 == 0) {
                byte[] increment = ByteBuffer.allocate(4).putInt(65_535).array();
                client.frame(WINDOW_UPDATE, 0, 0, increment);
                client.frame(WINDOW_UPDATE, 0, 1, increment);
            }
        }
        assertThat(received).isEqualTo(large.length);
    }

    @Test
    void aStreamThatOverrunsItsWindowIsReset() throws Exception {
        var release = new CountDownLatch(1);
        start(exchange -> {
            // The handler takes nothing, so the window never reopens.
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.respond(200, TEXT, ByteBuffer.allocate(0));
        });
        var client = new Client(true);
        client.post(1, false);
        byte[] chunk = new byte[16_384];
        for (int sent = 0; sent <= Http2Connection.STREAM_WINDOW; sent += chunk.length) {
            client.data(1, false, chunk);
        }
        Frame reset = client.await(f -> f.type == RST_STREAM && f.stream == 1);
        assertThat(reset.errorCode()).isEqualTo(Http2Connection.FLOW_CONTROL_ERROR);
        release.countDown();
        // The connection itself is fine.
        client.frame(PING, 0, 0, new byte[8]);
        assertThat(client.await(f -> f.type == PING).flags & 0x1).isEqualTo(1);
    }

    @Test
    void rejectsMalformedRequestsOnTheirStreamOnly() throws Exception {
        start(ECHO);
        var client = new Client(true);
        // A header that belongs to HTTP/1 connections.
        client.request(1, true, "GET", "/a", "connection", "close");
        assertThat(client.await(f -> f.type == RST_STREAM && f.stream == 1).errorCode())
                .isEqualTo(Http2Connection.PROTOCOL_ERROR);
        // A body that does not match its declared length.
        client.post(3, false, "content-length", "10");
        client.data(3, true, "short".getBytes(StandardCharsets.UTF_8));
        assertThat(client.await(f -> f.type == RST_STREAM && f.stream == 3).errorCode())
                .isEqualTo(Http2Connection.PROTOCOL_ERROR);
        // A target with a fragment.
        client.request(5, true, "GET", "/a#b");
        assertThat(client.await(f -> f.type == RST_STREAM && f.stream == 5).errorCode())
                .isEqualTo(Http2Connection.PROTOCOL_ERROR);
        // The connection still serves a good request.
        client.request(7, true, "GET", "/ok");
        assertThat(client.response(7)).isEqualTo("200 GET /ok|h|");
    }

    @Test
    void aConnectionThatDoesNotStartWithSettingsIsClosed() throws Exception {
        start(ECHO);
        var client = new Client(false);
        client.socket.getOutputStream().write(Connection.H2_PREFACE);
        client.frame(PING, 0, 0, new byte[8]);
        Frame goAway = client.await(f -> f.type == GOAWAY);
        assertThat(goAway.errorCode()).isEqualTo(Http2Connection.PROTOCOL_ERROR);
        assertThat(client.closed()).isTrue();
    }

    @Test
    void aFloodOfResetsDisconnectsThePeer() throws Exception {
        var calls = new AtomicInteger();
        start(exchange -> {
            calls.incrementAndGet();
            ECHO.handle(exchange);
        });
        var client = new Client(true);
        boolean closed = false;
        try {
            for (int i = 0; i < 1000; i++) {
                int stream = 1 + 2 * i;
                client.post(stream, false);
                client.frame(RST_STREAM, 0, stream, new byte[] {0, 0, 0, 8});
            }
        } catch (IOException e) {
            closed = true;
        }
        if (!closed) {
            try {
                Frame goAway = client.await(f -> f.type == GOAWAY);
                assertThat(goAway.errorCode()).isEqualTo(Http2Connection.ENHANCE_YOUR_CALM);
                assertThat(client.closed()).isTrue();
            } catch (IOException e) {
                // The server closed with the rest of the flood unread, so the kernel reset the connection before
                // the GOAWAY was read. Disconnected either way.
            }
        }
        // Far fewer requests were started than the peer tried to open.
        assertThat(calls.get()).isLessThan(400);
    }

    @Test
    void aHeaderBlockSpreadOverEndlessContinuationsIsRefused() throws Exception {
        start(ECHO);
        var client = new Client(true);
        byte[] block = client.block(":method", "GET", ":scheme", "http", ":path", "/", "x-a", "a".repeat(100));
        client.frame(HEADERS, 0x1, 1, block);
        boolean closed = false;
        try {
            for (int i = 0; i < 200; i++) {
                client.frame(CONTINUATION, 0, 1, client.block("x-" + i, "b".repeat(100)));
            }
        } catch (IOException e) {
            closed = true;
        }
        if (!closed) {
            try {
                Frame goAway = client.await(f -> f.type == GOAWAY);
                assertThat(goAway.errorCode()).isEqualTo(Http2Connection.ENHANCE_YOUR_CALM);
                assertThat(client.closed()).isTrue();
            } catch (IOException e) {
                // The server closed with the rest of the flood unread, so the kernel reset the connection before
                // the GOAWAY was read. Disconnected either way.
            }
        }
    }

    @Test
    void refusesStreamsBeyondTheConcurrencyLimit() throws Exception {
        var release = new CountDownLatch(1);
        start(exchange -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ECHO.handle(exchange);
        });
        var client = new Client(true);
        int limit = Http2Connection.MAX_CONCURRENT_STREAMS;
        for (int i = 0; i < limit; i++) {
            client.request(1 + 2 * i, true, "GET", "/hold");
        }
        int extra = 1 + 2 * limit;
        client.request(extra, true, "GET", "/extra");
        assertThat(client.await(f -> f.type == RST_STREAM && f.stream == extra).errorCode())
                .isEqualTo(Http2Connection.REFUSED_STREAM);
        release.countDown();
        assertThat(client.response(1)).isEqualTo("200 GET /hold|h|");
    }

    @Test
    void shutdownLetsStreamsInFlightFinishThenCloses() throws Exception {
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
        var client = new Client(true);
        client.request(1, true, "GET", "/in-flight");
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        var shutdown = server.shutdown();
        Frame goAway = client.await(f -> f.type == GOAWAY);
        assertThat(goAway.errorCode()).isEqualTo(Http2Connection.NO_ERROR);
        // A stream opened after GOAWAY is refused.
        client.request(3, true, "GET", "/late");
        assertThat(client.await(f -> f.type == RST_STREAM && f.stream == 3).errorCode())
                .isEqualTo(Http2Connection.REFUSED_STREAM);
        assertThat(shutdown).isNotDone();
        release.countDown();
        assertThat(client.response(1)).isEqualTo("200 GET /in-flight|h|");
        shutdown.get(10, TimeUnit.SECONDS);
        assertThat(client.closed()).isTrue();
        server = null;
    }

    @Test
    void closesAnIdleConnectionAndAStreamThatStalls() throws Exception {
        start(ECHO, Duration.ofSeconds(1), Duration.ofSeconds(1));
        // A stream whose body never finishes is given up after the read timeout; the connection lives on.
        var stalled = new Client(true);
        stalled.post(1, false, "content-length", "10");
        long start = System.nanoTime();
        Frame reset = stalled.await(f -> f.type == RST_STREAM && f.stream == 1);
        assertThat(reset.stream).isEqualTo(1);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(8));
        // With no stream open, the connection is closed at the idle timeout.
        assertThat(stalled.closed()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(15));
    }

    @Test
    void aFrameThatNeverCompletesClosesTheConnection() throws Exception {
        start(ECHO, Duration.ofSeconds(60), Duration.ofSeconds(1));
        var client = new Client(true);
        // A frame header announcing 100 bytes, and none of them.
        client.socket.getOutputStream().write(new byte[] {0, 0, 100, DATA, 0, 0, 0, 0, 1});
        client.socket.getOutputStream().flush();
        long start = System.nanoTime();
        assertThat(client.closed()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(8));
    }
}
