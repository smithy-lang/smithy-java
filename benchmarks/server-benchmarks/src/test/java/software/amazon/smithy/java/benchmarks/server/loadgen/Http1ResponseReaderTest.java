/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class Http1ResponseReaderTest {

    private static final String FIXED = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
            + "Content-Length: 5\r\n\r\nhello";
    private static final String CHUNKED = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
            + "3\r\nhel\r\n2;ext=1\r\nlo\r\n0\r\nx-trailer: 1\r\n\r\n";

    @Test
    void readsContentLengthResponse() throws IOException {
        RawResponse response = reader(FIXED).read(false);

        assertThat(response.status()).isEqualTo(200);
        assertThat(text(response)).isEqualTo("hello");
        assertThat(response.firstHeader("content-type")).isEqualTo("application/json");
        assertThat(response.firstHeader("CONTENT-LENGTH")).isEqualTo("5");
        assertThat(response.firstHeader("missing")).isNull();
    }

    @Test
    void readsChunkedResponseWithExtensionsAndTrailers() throws IOException {
        RawResponse response = reader(CHUNKED).read(false);

        assertThat(response.status()).isEqualTo(200);
        assertThat(text(response)).isEqualTo("hello");
    }

    @Test
    void skipsBackToBackResponsesOfEveryFraming() throws IOException {
        String noContent = "HTTP/1.1 204 No Content\r\n\r\n";
        String notModified = "HTTP/1.1 304 Not Modified\r\nContent-Length: 99\r\n\r\n";
        var reader = reader(FIXED + CHUNKED + noContent + notModified + FIXED);

        assertThat(reader.skip(false)).isEqualTo(200);
        assertThat(reader.skip(false)).isEqualTo(200);
        assertThat(reader.skip(false)).isEqualTo(204);
        assertThat(reader.skip(false)).isEqualTo(304);
        assertThat(text(reader.read(false))).isEqualTo("hello");
    }

    @Test
    void headResponseHasNoBodyDespiteContentLength() throws IOException {
        String head = "HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n";
        var reader = reader(head + FIXED);

        assertThat(reader.skip(true)).isEqualTo(200);
        assertThat(text(reader.read(false))).isEqualTo("hello");
    }

    @Test
    void skipsInterimResponses() throws IOException {
        var reader = reader("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 103 Early Hints\r\nLink: </a>\r\n\r\n" + FIXED);

        RawResponse response = reader.read(false);

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.firstHeader("link")).isNull();
        assertThat(text(response)).isEqualTo("hello");
    }

    @Test
    void framesResponsesThatArriveOneByteAtATime() throws IOException {
        var reader = new Http1ResponseReader(new OneByteAtATime(bytes(FIXED + CHUNKED + FIXED)));

        assertThat(text(reader.read(false))).isEqualTo("hello");
        assertThat(text(reader.read(false))).isEqualTo("hello");
        assertThat(reader.skip(false)).isEqualTo(200);
    }

    @Test
    void readsBodiesLargerThanTheBuffer() throws IOException {
        byte[] body = new byte[200_000];
        for (int i = 0; i < body.length; i++) {
            body[i] = (byte) i;
        }
        byte[] head = bytes("HTTP/1.1 200 OK\r\ncontent-length: " + body.length + "\r\n\r\n");
        byte[] wire = new byte[head.length + body.length + FIXED.length()];
        System.arraycopy(head, 0, wire, 0, head.length);
        System.arraycopy(body, 0, wire, head.length, body.length);
        System.arraycopy(bytes(FIXED), 0, wire, head.length + body.length, FIXED.length());
        var reader = new Http1ResponseReader(new ByteArrayInputStream(wire));

        assertThat(reader.read(false).body()).isEqualTo(body);
        assertThat(text(reader.read(false))).isEqualTo("hello");
    }

    @Test
    void growsTheBufferForALargeHead() throws IOException {
        String big = "x".repeat(40_000);
        var reader = reader("HTTP/1.1 200 OK\r\nx-big: " + big + "\r\nContent-Length: 2\r\n\r\nok" + FIXED);

        RawResponse response = reader.read(false);

        assertThat(response.firstHeader("x-big")).isEqualTo(big);
        assertThat(text(response)).isEqualTo("ok");
        assertThat(text(reader.read(false))).isEqualTo("hello");
    }

    @Test
    void rejectsAHeadLargerThanTheLimit() {
        var reader = reader("HTTP/1.1 200 OK\r\nx-big: " + "x".repeat(Http1ResponseReader.MAX_HEAD_BYTES) + "\r\n\r\n");

        assertThatThrownBy(() -> reader.skip(false)).isInstanceOf(IOException.class).hasMessageContaining("exceeds");
    }

    @Test
    void reportsConnectionClose() throws IOException {
        var reader = reader("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");

        reader.skip(false);

        assertThat(reader.connectionClose()).isTrue();
    }

    @Test
    void closeWinsOverKeepAliveAcrossRepeatedConnectionFields() throws IOException {
        var reader = reader("HTTP/1.1 200 OK\r\nConnection: close\r\nConnection: keep-alive\r\n"
                + "Content-Length: 0\r\n\r\n"
                + "HTTP/1.1 200 OK\r\nConnection: keep-alive, Close\r\nContent-Length: 0\r\n\r\n");

        reader.skip(false);
        assertThat(reader.connectionClose()).isTrue();
        reader.skip(false);
        assertThat(reader.connectionClose()).isTrue();
    }

    @Test
    void aTokenThatOnlyContainsCloseIsNotClose() throws IOException {
        var reader = reader("HTTP/1.1 200 OK\r\nConnection: x-close, upgrade\r\nContent-Length: 0\r\n\r\n");

        reader.skip(false);

        assertThat(reader.connectionClose()).isFalse();
    }

    @Test
    void rejectsTransferCodingsItCannotFrame() {
        // Each of these would otherwise fall back to Content-Length or be misread as chunked, leaving body
        // bytes on the connection to be taken for the next response.
        for (String headers : List.of(
                "Transfer-Encoding: gzip\r\nContent-Length: 0\r\n",
                "Transfer-Encoding: gzip\r\n",
                "Transfer-Encoding: notchunked\r\n",
                "Transfer-Encoding: gzip, chunked\r\n",
                "Transfer-Encoding: chunked, gzip\r\n",
                "Transfer-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n",
                "Transfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n",
                // A field that lists no coding is still a transfer coding field, not an absent one.
                "Transfer-Encoding: \r\nContent-Length: 0\r\n",
                "Transfer-Encoding: , \r\nContent-Length: 0\r\n")) {
            assertThatThrownBy(() -> reader("HTTP/1.1 200 OK\r\n" + headers + "\r\n0\r\n\r\n").skip(false))
                    .as(headers)
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("Transfer-Encoding");
        }
    }

    @Test
    void rejectsChunkedTogetherWithContentLength() {
        assertThatThrownBy(() -> reader(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 5\r\n\r\n0\r\n\r\n").skip(false))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("both Transfer-Encoding and Content-Length");
    }

    @Test
    void chunkedIsMatchedWithoutRegardToCaseOrSpacing() throws IOException {
        var reader = reader("HTTP/1.1 200 OK\r\nTransfer-Encoding:  Chunked \r\n\r\n2\r\nok\r\n0\r\n\r\n" + FIXED);

        assertThat(reader.skip(false)).isEqualTo(200);
        assertThat(text(reader.read(false))).isEqualTo("hello");
    }

    @Test
    void reportsTheBodyLengthOfEachResponseAndAnyBytesLeftOver() throws IOException {
        var reader = reader(FIXED + CHUNKED + "HTTP/1.1 204 No Content\r\n\r\n");

        reader.skip(false);
        assertThat(reader.bodyBytes()).isEqualTo(5);
        assertThat(reader.hasUnreadBytes()).isTrue();
        reader.skip(false);
        assertThat(reader.bodyBytes()).isEqualTo(5);
        reader.skip(false);
        assertThat(reader.bodyBytes()).isZero();
        assertThat(reader.hasUnreadBytes()).isFalse();
    }

    @Test
    void rejectsStatusLinesAndChunkLinesThatAreNearlyRight() {
        for (String wire : List.of(
                "HTTP/1.1 2000 OK\r\nContent-Length: 0\r\n\r\n",
                "HTTP/1.1 200OK\r\nContent-Length: 0\r\n\r\n",
                "HTTP/1.9 200 OK\r\nContent-Length: 0\r\n\r\n",
                "HTTP/1.1 200 OK\r\nContent-Length : 3\r\n\r\nabc",
                "HTTP/1.1 200 OK\r\n: nameless\r\nContent-Length: 0\r\n\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n1\r0\nabcdefghijklmnop\r\n0\r\n\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\nok\r\n0\r\n\r\n")) {
            assertThatThrownBy(() -> reader(wire).skip(false)).as(wire).isInstanceOf(IOException.class);
        }
    }

    @Test
    void keepAliveIsTheDefaultForHttp11AndNotForHttp10() throws IOException {
        var reader = reader("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\nHTTP/1.0 200 OK\r\nContent-Length: 0\r\n\r\n"
                + "HTTP/1.0 200 OK\r\nConnection: keep-alive\r\nContent-Length: 0\r\n\r\n");

        reader.skip(false);
        assertThat(reader.connectionClose()).isFalse();
        reader.skip(false);
        assertThat(reader.connectionClose()).isTrue();
        reader.skip(false);
        assertThat(reader.connectionClose()).isFalse();
    }

    @Test
    void aResponseWithoutLengthCanBeReadOnceButNotSkipped() throws IOException {
        String untilClose = "HTTP/1.1 200 OK\r\n\r\nrest of the stream";

        RawResponse response = reader(untilClose).read(false);
        assertThat(text(response)).isEqualTo("rest of the stream");

        assertThatThrownBy(() -> reader(untilClose).skip(false))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("cannot be reused");
    }

    @Test
    void failsWhenTheConnectionClosesEarly() {
        assertThatThrownBy(() -> reader("").skip(false))
                .isInstanceOf(EOFException.class)
                .hasMessageContaining("before a response");
        assertThatThrownBy(() -> reader("HTTP/1.1 200 OK\r\nContent-Le").skip(false))
                .isInstanceOf(EOFException.class)
                .hasMessageContaining("head");
        assertThatThrownBy(() -> reader("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nshort").skip(false))
                .isInstanceOf(EOFException.class)
                .hasMessageContaining("body");
        assertThatThrownBy(() -> reader("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhel").skip(false))
                .isInstanceOf(EOFException.class);
    }

    @Test
    void rejectsMalformedResponses() {
        assertThatThrownBy(() -> reader("SMTP/1.1 200 OK\r\n\r\n").skip(false))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("status line");
        assertThatThrownBy(() -> reader("HTTP/1.1 2x0 OK\r\n\r\n").skip(false))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("status code");
        assertThatThrownBy(() -> reader("HTTP/1.1 200 OK\r\nContent-Length: abc\r\n\r\n").skip(false))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Content-Length");
        assertThatThrownBy(
                () -> reader("HTTP/1.1 200 OK\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\nab").skip(false))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Conflicting");
        assertThatThrownBy(() -> reader("HTTP/1.1 200 OK\r\nno colon here\r\n\r\n").skip(false))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("colon");
        assertThatThrownBy(() -> reader("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n").skip(false))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("chunk size");
        assertThatThrownBy(
                () -> reader("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nabXX0\r\n\r\n").skip(false))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("CRLF");
    }

    private static Http1ResponseReader reader(String wire) {
        return new Http1ResponseReader(new ByteArrayInputStream(bytes(wire)));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String text(RawResponse response) {
        return new String(response.body(), StandardCharsets.ISO_8859_1);
    }

    private static final class OneByteAtATime extends InputStream {
        private final byte[] data;
        private int pos;

        OneByteAtATime(byte[] data) {
            this.data = data;
        }

        @Override
        public int read() {
            return pos < data.length ? data[pos++] & 0xff : -1;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (pos >= data.length) {
                return -1;
            }
            b[off] = data[pos++];
            return 1;
        }
    }
}
