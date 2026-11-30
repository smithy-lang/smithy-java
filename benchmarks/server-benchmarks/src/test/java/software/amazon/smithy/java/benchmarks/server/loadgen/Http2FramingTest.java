/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.http.hpack.HpackDecoder;
import software.amazon.smithy.java.http.hpack.HpackEncoder;

class Http2FramingTest {

    private static final int DATA = 0;
    private static final int HEADERS = 1;
    private static final int RST_STREAM = 3;
    private static final int SETTINGS = 4;
    private static final int PING = 6;
    private static final int GOAWAY = 7;
    private static final int WINDOW_UPDATE = 8;
    private static final int CONTINUATION = 9;

    private static final byte[] POST = ("POST /service/S/operation/Op HTTP/1.1\r\nHost: 127.0.0.1:8080\r\n"
            + "Smithy-Protocol: rpc-v2-cbor\r\nContent-Type: application/cbor\r\nConnection: keep-alive\r\n"
            + "Content-Length: 5\r\n\r\nhello").getBytes(StandardCharsets.ISO_8859_1);

    /** What a server would send, with its own compression state. */
    private static final class Server {
        final HpackEncoder encoder = new HpackEncoder();
        final HpackDecoder decoder = new HpackDecoder();
        final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Server frame(int type, int flags, int stream, byte[] payload) {
            out.write(payload.length >>> 16);
            out.write(payload.length >>> 8);
            out.write(payload.length);
            out.write(type);
            out.write(flags);
            out.writeBytes(ByteBuffer.allocate(4).putInt(stream).array());
            out.writeBytes(payload);
            return this;
        }

        byte[] block(String... fields) throws IOException {
            var block = new ByteArrayOutputStream();
            encoder.beginHeaderBlock(block);
            for (int i = 0; i < fields.length; i += 2) {
                encoder.encodeHeader(block, fields[i], fields[i + 1], false);
            }
            return block.toByteArray();
        }

        Server settings() {
            return frame(SETTINGS, 0, 0, ByteBuffer.allocate(6).putShort((short) 4).putInt(1024 * 1024).array());
        }

        Server response(int stream, String body) throws IOException {
            frame(HEADERS,
                    0x4,
                    stream,
                    block(":status",
                            "200",
                            "content-type",
                            "application/cbor",
                            "content-length",
                            Integer.toString(body.length())));
            return frame(DATA, 0x1, stream, body.getBytes(StandardCharsets.UTF_8));
        }

        ByteBuffer take() {
            ByteBuffer bytes = ByteBuffer.wrap(out.toByteArray());
            out.reset();
            return bytes;
        }
    }

    /** One frame of what the client wrote. */
    private record Frame(int type, int flags, int stream, byte[] payload) {}

    private static List<Frame> frames(ByteBuffer bytes, boolean preface) {
        ByteBuffer in = bytes.duplicate();
        if (preface) {
            byte[] magic = new byte[24];
            in.get(magic);
            assertThat(new String(magic, StandardCharsets.US_ASCII)).isEqualTo("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n");
        }
        var frames = new ArrayList<Frame>();
        while (in.hasRemaining()) {
            int length = ((in.get() & 0xFF) << 16) | ((in.get() & 0xFF) << 8) | (in.get() & 0xFF);
            int type = in.get() & 0xFF;
            int flags = in.get() & 0xFF;
            int stream = in.getInt();
            byte[] payload = new byte[length];
            in.get(payload);
            frames.add(new Frame(type, flags, stream, payload));
        }
        return frames;
    }

    private static Http2Framing ready(Server server) throws IOException {
        var framing = new Http2Framing();
        assertThat(frames(framing.preface(), true)).extracting(Frame::type).containsExactly(SETTINGS, WINDOW_UPDATE);
        assertThat(framing.ready()).isFalse();
        assertThat(framing.feed(server.settings().take())).isFalse();
        assertThat(framing.ready()).isTrue();
        return framing;
    }

    @Test
    void saysTheHttp1RequestInHttp2() {
        var request = Http2Framing.Request.of(POST, true);
        assertThat(request.fields()).containsExactly(
                ":method",
                "POST",
                ":scheme",
                "https",
                ":authority",
                "127.0.0.1:8080",
                ":path",
                "/service/S/operation/Op",
                "smithy-protocol",
                "rpc-v2-cbor",
                "content-type",
                "application/cbor",
                "content-length",
                "5");
        assertThat(new String(request.body(), StandardCharsets.UTF_8)).isEqualTo("hello");
        assertThat(Http2Framing.Request.of(POST, false).fields()).containsSequence(":scheme", "http");
    }

    @Test
    void theHeaderBlockShrinksToReferencesAndIsThenKept() throws IOException {
        var server = new Server();
        Http2Framing framing = ready(server);
        var request = Http2Framing.Request.of(POST, false);
        var blocks = new ArrayList<byte[]>();
        for (int i = 0; i < 5; i++) {
            ByteBuffer out = framing.request(request);
            List<Frame> sent = frames(out, false);
            int stream = 1 + 2 * i;
            if (i == 0) {
                // The acknowledgement of the server's settings goes out in front of the first request.
                assertThat(sent.get(0).type()).isEqualTo(SETTINGS);
                assertThat(sent.get(0).flags()).isEqualTo(0x1);
                sent = sent.subList(1, sent.size());
            }
            assertThat(sent).extracting(Frame::type).containsExactly(HEADERS, DATA);
            assertThat(sent).extracting(Frame::stream).containsOnly(stream);
            assertThat(sent.get(0).flags()).as("END_HEADERS, not END_STREAM").isEqualTo(0x4);
            assertThat(sent.get(1).flags()).as("END_STREAM").isEqualTo(0x1);
            assertThat(new String(sent.get(1).payload(), StandardCharsets.UTF_8)).isEqualTo("hello");
            // The server decodes every block in order, as it would, and always gets the same fields.
            assertThat(server.decoder.decode(sent.get(0).payload())).isEqualTo(request.fields());
            blocks.add(sent.get(0).payload());
            assertThat(framing.feed(server.response(stream, "ok").take())).isTrue();
        }
        assertThat(blocks.get(1).length).as("references to the table").isLessThan(blocks.get(0).length / 2);
        assertThat(blocks.get(2)).isEqualTo(blocks.get(1));
        assertThat(blocks.get(4)).isEqualTo(blocks.get(1));
    }

    @Test
    void readsAResponseHoweverItsBytesAreSplit() throws IOException {
        var reference = new Server();
        reference.settings();
        reference.frame(WINDOW_UPDATE, 0, 0, ByteBuffer.allocate(4).putInt(1 << 20).array());
        int setup = reference.out.size();
        byte[] headers = reference.block(":status", "200", "content-type", "application/cbor", "x-a", "b");
        reference.frame(HEADERS, 0, 1, Arrays.copyOfRange(headers, 0, 3));
        reference.frame(CONTINUATION, 0x4, 1, Arrays.copyOfRange(headers, 3, headers.length));
        reference.frame(DATA, 0, 1, "first,".getBytes(StandardCharsets.UTF_8));
        reference.frame(PING, 0, 0, new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
        reference.frame(DATA, 0x1, 1, "second".getBytes(StandardCharsets.UTF_8));
        int responseEnd = reference.out.size();
        // After the response: a frame that belongs to no stream.
        reference.frame(WINDOW_UPDATE, 0, 0, ByteBuffer.allocate(4).putInt(5).array());
        byte[] all = reference.out.toByteArray();

        for (int piece : new int[] {all.length, 1, 2, 3, 7, 10, 64}) {
            var framing = new Http2Framing();
            framing.preface();
            framing.capture(true);
            var request = Http2Framing.Request.of(POST, false);
            int endedAt = -1;
            // The setup frames first, in pieces; the request goes out once they are all in, as in a run.
            for (int at = 0; at < setup; at += piece) {
                assertThat(framing.feed(ByteBuffer.wrap(all, at, Math.min(piece, setup - at)))).isFalse();
            }
            assertThat(framing.ready()).isTrue();
            framing.request(request);
            for (int at = setup; at < all.length; at += piece) {
                ByteBuffer part = ByteBuffer.wrap(all, at, Math.min(piece, all.length - at));
                while (part.hasRemaining()) {
                    if (framing.feed(part)) {
                        assertThat(endedAt).as("ends once").isEqualTo(-1);
                        endedAt = part.position();
                    }
                }
            }
            assertThat(endedAt).as("piece " + piece).isEqualTo(responseEnd);
            assertThat(framing.status()).isEqualTo(200);
            assertThat(framing.headerCount()).isEqualTo(2);
            assertThat(framing.bodyBytes()).isEqualTo(12);
            assertThat(new String(framing.response().body(), StandardCharsets.UTF_8)).isEqualTo("first,second");
            assertThat(framing.response().firstHeader("x-a")).isEqualTo("b");
            // The ping's answer rides in front of the next request. The settings were acknowledged with the first.
            List<Frame> next = frames(framing.request(request), false);
            assertThat(next).extracting(Frame::type).containsExactly(PING, HEADERS, DATA);
            assertThat(next.get(0).flags()).isEqualTo(0x1);
            assertThat(next.get(0).payload()).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
        }
    }

    @Test
    void aRepeatedResponseIsReadTheSameWhetherOrNotItIsDecoded() throws IOException {
        var server = new Server();
        Http2Framing framing = ready(server);
        var request = Http2Framing.Request.of(POST, false);
        // The first responses are decoded; from the third the block is references only and repeats.
        for (int i = 0; i < 6; i++) {
            int stream = 1 + 2 * i;
            framing.request(request);
            assertThat(framing.feed(server.response(stream, "ok").take())).isTrue();
            assertThat(framing.status()).as("response " + i).isEqualTo(200);
            assertThat(framing.headerCount()).isEqualTo(2);
            assertThat(framing.bodyBytes()).isEqualTo(2);
        }
        // A different response afterwards is decoded again, and the table is still in step with the server's.
        framing.request(request);
        server.frame(HEADERS,
                0x4 | 0x1,
                13,
                server.block(":status",
                        "404",
                        "x-reason",
                        "gone",
                        "x-more",
                        "1",
                        "content-type",
                        "application/cbor"));
        assertThat(framing.feed(server.take())).isTrue();
        assertThat(framing.status()).isEqualTo(404);
        assertThat(framing.headerCount()).isEqualTo(3);
        framing.capture(true);
        framing.request(request);
        assertThat(framing.feed(server.response(15, "ok").take())).isTrue();
        assertThat(framing.response().firstHeader("content-type")).isEqualTo("application/cbor");
        assertThat(framing.response().firstHeader("content-length")).isEqualTo("2");
    }

    @Test
    void refusesWhatIsNotAnAnswerToTheRequest() throws IOException {
        var server = new Server();
        Http2Framing idle = ready(server);
        assertThatThrownBy(() -> idle.feed(server.response(1, "x").take()))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("answer no request");

        var other = new Server();
        Http2Framing wrongStream = ready(other);
        wrongStream.request(Http2Framing.Request.of(POST, false));
        assertThatThrownBy(() -> wrongStream.feed(other.response(3, "x").take())).isInstanceOf(IOException.class);

        var resetting = new Server();
        Http2Framing reset = ready(resetting);
        reset.request(Http2Framing.Request.of(POST, false));
        assertThatThrownBy(() -> reset.feed(
                resetting.frame(RST_STREAM, 0, 1, ByteBuffer.allocate(4).putInt(2).array()).take()))
                .hasMessageContaining("reset stream 1 with error 2");

        var leaving = new Server();
        Http2Framing goAway = ready(leaving);
        assertThatThrownBy(() -> goAway.feed(
                leaving.frame(GOAWAY, 0, 0, ByteBuffer.allocate(8).putInt(0).putInt(11).array()).take()))
                .hasMessageContaining("GOAWAY with error 11");
    }

    @Test
    void aRequestLargerThanTheServersWindowIsNotSent() throws IOException {
        var server = new Server();
        var framing = new Http2Framing();
        framing.preface();
        // The server allows 16 bytes on a stream.
        framing.feed(server.frame(SETTINGS, 0, 0, ByteBuffer.allocate(6).putShort((short) 4).putInt(16).array())
                .take());
        byte[] large = ("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 32\r\n\r\n" + "x".repeat(32))
                .getBytes(StandardCharsets.ISO_8859_1);
        assertThatThrownBy(() -> framing.request(Http2Framing.Request.of(large, false)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("flow-control");
    }

    @Test
    void aBodyLargerThanOneFrameIsSentInSeveral() throws IOException {
        var server = new Server();
        Http2Framing framing = ready(server);
        byte[] body = new byte[40_000];
        Arrays.fill(body, (byte) 'z');
        byte[] head = ("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: " + body.length + "\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1);
        byte[] request = new byte[head.length + body.length];
        System.arraycopy(head, 0, request, 0, head.length);
        System.arraycopy(body, 0, request, head.length, body.length);
        List<Frame> sent = frames(framing.request(Http2Framing.Request.of(request, false)), false);
        assertThat(sent).extracting(Frame::type).containsExactly(SETTINGS, HEADERS, DATA, DATA, DATA);
        assertThat(sent.get(2).payload()).hasSize(16_384);
        assertThat(sent.get(4).payload()).hasSize(40_000 - 2 * 16_384);
        assertThat(sent.get(2).flags()).isZero();
        assertThat(sent.get(4).flags()).as("END_STREAM on the last").isEqualTo(0x1);
    }
}
