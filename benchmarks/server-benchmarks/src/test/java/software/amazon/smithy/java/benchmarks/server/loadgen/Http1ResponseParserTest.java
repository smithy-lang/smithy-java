/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import org.junit.jupiter.api.Test;

class Http1ResponseParserTest {

    private static final List<String> FRAMED = List.of(
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok",
            "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nX-A: b\r\n\r\n",
            "HTTP/1.1 200 OK\r\ncontent-length: 11\r\nConnection: close\r\n\r\nhello world",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nok\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nA;ext=1\r\n0123456789\r\n3\r\nabc\r\n0\r\nT: v\r\n\r\n",
            "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 3\r\nA: b\r\n\r\nabc",
            "HTTP/1.1 204 No Content\r\nX: y\r\n\r\n",
            "HTTP/1.1 304 Not Modified\r\nContent-Length: 10\r\n\r\n",
            "HTTP/1.0 200 OK\r\nConnection: keep-alive\r\nContent-Length: 1\r\n\r\nx",
            "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 4\r\n\r\noops");

    private static final List<String> MALFORMED = List.of(
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 2\r\n\r\n2\r\nok\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip\r\n\r\nxx",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\nok\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nokXX0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n\r\nok\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\nok\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nContent-Length: 3\r\n\r\nok",
            "HTTP/1.1 200 OK\r\nContent-Length : 2\r\n\r\nok",
            "HTTP/1.1 200 OK\r\nX: y\r\n\r\nno length",
            "ICY 200 OK\r\nContent-Length: 2\r\n\r\nok");

    @Test
    void framesEveryResponseAsTheBlockingReaderDoesHoweverItIsFragmented() throws IOException {
        for (String text : FRAMED) {
            byte[] bytes = StubHttpServer.bytes(text);
            var reader = new Http1ResponseReader(new ByteArrayInputStream(bytes));
            int status = reader.skip(false);

            for (int piece = 1; piece <= bytes.length; piece++) {
                var parser = new Http1ResponseParser();
                parser.reset(false);
                assertThat(feed(parser, bytes, piece)).as("%s in pieces of %d", text, piece).isEqualTo(bytes.length);
                assertThat(parser.status()).isEqualTo(status);
                assertThat(parser.headerCount()).isEqualTo(reader.headerCount());
                assertThat(parser.bodyBytes()).isEqualTo(reader.bodyBytes());
                assertThat(parser.connectionClose()).isEqualTo(reader.connectionClose());
            }
        }
    }

    @Test
    void rejectsWhatTheBlockingReaderRejects() {
        for (String text : MALFORMED) {
            byte[] bytes = StubHttpServer.bytes(text);
            assertThatThrownBy(() -> new Http1ResponseReader(new ByteArrayInputStream(bytes)).skip(false))
                    .as(text)
                    .isInstanceOf(IOException.class);
            for (int piece : new int[] {1, 7, bytes.length}) {
                var parser = new Http1ResponseParser();
                parser.reset(false);
                assertThatThrownBy(() -> feed(parser, bytes, piece)).as("%s in pieces of %d", text, piece)
                        .isInstanceOf(IOException.class);
            }
        }
    }

    @Test
    void aHeadResponseHasNoBody() throws IOException {
        byte[] bytes = StubHttpServer.bytes("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n");
        var parser = new Http1ResponseParser();
        parser.reset(true);

        assertThat(feed(parser, bytes, 5)).isEqualTo(bytes.length);
        assertThat(parser.bodyBytes()).isZero();
    }

    @Test
    void stopsAtTheEndOfAResponseAndCanBeReused() throws IOException {
        byte[] two = StubHttpServer.bytes("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
                + "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n");
        var buffer = ByteBuffer.wrap(two);
        var parser = new Http1ResponseParser();
        parser.reset(false);

        assertThat(parser.feed(buffer)).isTrue();
        assertThat(parser.status()).isEqualTo(200);
        assertThat(buffer.remaining()).as("the second response is left in the buffer").isEqualTo(two.length - 40);

        parser.reset(false);
        assertThat(parser.atStart()).isTrue();
        assertThat(parser.feed(buffer)).isTrue();
        assertThat(parser.status()).isEqualTo(404);
        assertThat(buffer.hasRemaining()).isFalse();
    }

    @Test
    void rejectsAHeadThatNeverEnds() {
        var parser = new Http1ResponseParser();
        parser.reset(false);
        byte[] line = StubHttpServer.bytes("HTTP/1.1 200 OK\r\n" + "X-Filler: " + "a".repeat(1_000) + "\r\n");

        assertThatThrownBy(() -> {
            for (int i = 0; i < 100; i++) {
                parser.feed(ByteBuffer.wrap(line));
            }
        }).isInstanceOf(IOException.class).hasMessageContaining("head exceeds");
    }

    /** Feeds the bytes in pieces until a response is complete. Returns how many bytes that took. */
    private static int feed(Http1ResponseParser parser, byte[] bytes, int piece) throws IOException {
        int consumed = 0;
        for (int from = 0; from < bytes.length; from += piece) {
            var buffer = ByteBuffer.wrap(bytes, from, Math.min(piece, bytes.length - from));
            boolean done = parser.feed(buffer);
            consumed = buffer.position();
            if (done) {
                return consumed;
            }
            assertThat(buffer.hasRemaining()).as("an incomplete response consumes all it is given").isFalse();
        }
        throw new IOException("The response did not end");
    }
}
