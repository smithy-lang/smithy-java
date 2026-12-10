/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.h1;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.http.client.RequestOptions;
import software.amazon.smithy.java.http.client.connection.ConnectionTransport;
import software.amazon.smithy.java.http.client.connection.Route;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;

class H1ExchangeTest {

    private static final Route TEST_ROUTE = Route.direct("https", "example.com", 443);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);

    private H1Connection connection(String response) throws IOException {
        var socket = new H1ConnectionTest.FakeSocket(response);
        return new H1Connection(ConnectionTransport.of(socket), TEST_ROUTE, READ_TIMEOUT);
    }

    private HttpRequest getRequest() {
        return HttpRequest.create()
                .setMethod("GET")
                .setUri(SmithyUri.of("https://example.com/test"));
    }

    private HttpRequest headRequest() {
        return HttpRequest.create()
                .setMethod("HEAD")
                .setUri(SmithyUri.of("https://example.com/test"));
    }

    @Test
    void connectionCloseDisablesKeepAlive() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Connection: close\r\n"
                        + "Content-Length: 0\r\n"
                        + "\r\n");
        var exchange = conn.newExchange(getRequest(), RequestOptions.defaults());
        exchange.responseHeaders();

        assertFalse(conn.isKeepAlive(), "Connection: close should disable keep-alive");
        exchange.close();
    }

    @Test
    void connectionKeepAliveWithoutCloseKeepsAlive() throws IOException {
        var conn = connection(
                "HTTP/1.0 200 OK\r\n"
                        + "Connection: keep-alive\r\n"
                        + "Content-Length: 0\r\n"
                        + "\r\n");
        var exchange = conn.newExchange(getRequest(), RequestOptions.defaults());
        exchange.responseHeaders();

        assertTrue(conn.isKeepAlive(),
                "Connection: keep-alive should enable keep-alive for HTTP/1.0");
        exchange.close();
    }

    @Test
    void http10DefaultsToConnectionClose() throws IOException {
        var conn = connection(
                "HTTP/1.0 200 OK\r\n"
                        + "Content-Length: 0\r\n"
                        + "\r\n");
        var exchange = conn.newExchange(getRequest(), RequestOptions.defaults());
        exchange.responseHeaders();

        assertFalse(conn.isKeepAlive(),
                "HTTP/1.0 should default to Connection: close");
        exchange.close();
    }

    @Test
    void http11DefaultsToKeepAlive() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 0\r\n"
                        + "\r\n");
        var exchange = conn.newExchange(getRequest(), RequestOptions.defaults());
        exchange.responseHeaders();

        assertTrue(conn.isKeepAlive(),
                "HTTP/1.1 should default to keep-alive");
        exchange.close();
    }

    @Test
    void parsesResponseVersion() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 0\r\n"
                        + "\r\n");
        var exchange = conn.newExchange(getRequest(), RequestOptions.defaults());

        assertEquals(HttpVersion.HTTP_1_1, exchange.responseVersion());
        exchange.close();
    }

    @Test
    void parsesResponseBody() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 5\r\n"
                        + "\r\n"
                        + "hello");
        var exchange = conn.newExchange(getRequest(), RequestOptions.defaults());
        var body = new String(exchange.responseBody().readAllBytes());

        assertEquals("hello", body);
        exchange.close();
    }

    @Test
    void transfersFixedLengthResponseBodyAndReusesConnection() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 5\r\n"
                        + "\r\n"
                        + "hello"
                        + "HTTP/1.1 204 No Content\r\n"
                        + "Content-Length: 0\r\n"
                        + "\r\n");
        var first = conn.newExchange(getRequest(), RequestOptions.defaults());
        var out = new ByteArrayOutputStream();

        assertEquals(5, first.responseBody().transferTo(out));
        assertEquals("hello", out.toString(java.nio.charset.StandardCharsets.US_ASCII));

        var second = conn.newExchange(getRequest(), RequestOptions.defaults());
        assertEquals(204, second.responseStatusCode());
        second.close();
    }

    @Test
    void fixedLengthTransferToThrowsOnPrematureEof() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 5\r\n"
                        + "\r\n"
                        + "he");
        var exchange = conn.newExchange(getRequest(), RequestOptions.defaults());

        assertThrows(IOException.class, () -> exchange.responseBody().transferTo(OutputStream.nullOutputStream()));
    }

    @Test
    void acceptsMatchingDuplicateContentLengthHeaders() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 5\r\n"
                        + "Content-Length: 5\r\n"
                        + "\r\n"
                        + "hello");
        var exchange = conn.newExchange(getRequest(), RequestOptions.defaults());

        assertEquals(5L, exchange.responseHeaders().contentLength());
        assertEquals("hello", new String(exchange.responseBody().readAllBytes()));
        exchange.close();
    }

    @Test
    void rejectsConflictingDuplicateContentLengthHeaders() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 5\r\n"
                        + "Content-Length: 6\r\n"
                        + "\r\n"
                        + "hello");
        var exchange = conn.newExchange(getRequest(), RequestOptions.defaults());

        assertThrows(IOException.class, exchange::responseHeaders);
    }

    @Test
    void rejectsResponseWithBothTransferEncodingAndContentLength() throws IOException {
        // RFC 9112 6.1: a response carrying both Transfer-Encoding and Content-Length is malformed (a
        // request-smuggling vector). It must be rejected, and the connection must not be reused.
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Transfer-Encoding: chunked\r\n"
                        + "Content-Length: 5\r\n"
                        + "\r\n"
                        + "5\r\n"
                        + "hello\r\n"
                        + "0\r\n"
                        + "\r\n");
        var exchange = conn.newExchange(getRequest(), RequestOptions.defaults());

        assertThrows(IOException.class, exchange::responseBody);
        assertFalse(conn.isKeepAlive(), "Ambiguous framing must disable connection reuse");
    }

    @Test
    void readsFixedLengthResponseBodyAsChannel() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 5\r\n"
                        + "\r\n"
                        + "hello");
        var exchange = conn.newExchange(getRequest(), RequestOptions.defaults());
        var out = new ByteArrayOutputStream();

        Channels.newInputStream(exchange.responseBodyChannel()).transferTo(out);

        assertEquals("hello", out.toString(java.nio.charset.StandardCharsets.US_ASCII));
    }

    @Test
    void responseBodyChannelReleasesConnectionAtEof() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 5\r\n"
                        + "\r\n"
                        + "hello"
                        + "HTTP/1.1 204 No Content\r\n"
                        + "Content-Length: 0\r\n"
                        + "\r\n");

        var first = conn.newExchange(getRequest(), RequestOptions.defaults());
        var channel = first.responseBodyChannel();
        ByteBuffer dst = ByteBuffer.allocate(16);
        assertEquals(5, channel.read(dst));
        assertEquals(-1, channel.read(dst.clear()));

        var second = conn.newExchange(getRequest(), RequestOptions.defaults());
        assertEquals(204, second.responseStatusCode());
        second.close();
    }

    @Test
    void responseBodyChannelCloseDrainsOnlyRemainingFixedLengthBytes() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 5\r\n"
                        + "\r\n"
                        + "hello"
                        + "HTTP/1.1 204 No Content\r\n"
                        + "Content-Length: 0\r\n"
                        + "\r\n");

        var first = conn.newExchange(getRequest(), RequestOptions.defaults());
        var channel = first.responseBodyChannel();
        ByteBuffer dst = ByteBuffer.allocate(2);
        assertEquals(2, channel.read(dst));
        channel.close();

        var second = conn.newExchange(getRequest(), RequestOptions.defaults());
        assertEquals(204, second.responseStatusCode());
        second.close();
    }

    @Test
    void responseBodyChannelThrowsOnPrematureEof() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 5\r\n"
                        + "\r\n"
                        + "he");

        var exchange = conn.newExchange(getRequest(), RequestOptions.defaults());
        var channel = exchange.responseBodyChannel();
        ByteBuffer dst = ByteBuffer.allocate(16);
        assertEquals(2, channel.read(dst));

        assertThrows(IOException.class, () -> channel.read(dst.clear()));
        assertThrows(IOException.class, channel::close);
    }

    @Test
    void exposesCachedContentHeaders() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: text/plain\r\n"
                        + "Content-Length: 5\r\n"
                        + "\r\n"
                        + "hello");
        var exchange = conn.newExchange(getRequest(), RequestOptions.defaults());

        assertEquals("text/plain", exchange.responseHeaders().contentType());
        assertEquals(5L, exchange.responseHeaders().contentLength());
        exchange.close();
    }

    @Test
    void discardsFixedLengthBodyWithoutOpeningResponseStream() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 5\r\n"
                        + "\r\n"
                        + "hello"
                        + "HTTP/1.1 204 No Content\r\n"
                        + "Content-Length: 0\r\n"
                        + "\r\n");

        var first = conn.newExchange(getRequest(), RequestOptions.defaults());
        assertEquals(200, first.responseStatusCode());
        first.discardResponseBody();

        var second = conn.newExchange(getRequest(), RequestOptions.defaults());
        assertEquals(204, second.responseStatusCode());
        second.close();
    }

    @Test
    void discardsChunkedBodyWithoutOpeningResponseStream() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Transfer-Encoding: chunked\r\n"
                        + "\r\n"
                        + "5;ignored=extension\r\n"
                        + "hello\r\n"
                        + "0\r\n"
                        + "Trailer: value\r\n"
                        + "\r\n"
                        + "HTTP/1.1 204 No Content\r\n"
                        + "Content-Length: 0\r\n"
                        + "\r\n");

        var first = conn.newExchange(getRequest(), RequestOptions.defaults());
        assertEquals(200, first.responseStatusCode());
        first.discardResponseBody();

        var second = conn.newExchange(getRequest(), RequestOptions.defaults());
        assertEquals(204, second.responseStatusCode());
        second.close();
    }

    @Test
    void headResponseIgnoresContentLengthWhenCreatingBody() throws IOException {
        var conn = connection(
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 5\r\n"
                        + "\r\n"
                        + "HTTP/1.1 204 No Content\r\n"
                        + "Content-Length: 0\r\n"
                        + "\r\n");

        var first = conn.newExchange(headRequest(), RequestOptions.defaults());
        assertEquals(-1, first.responseBody().read());

        var second = conn.newExchange(getRequest(), RequestOptions.defaults());
        assertEquals(204, second.responseStatusCode());
        second.close();
    }

    @Test
    void noBodyStatusIgnoresContentLengthWhenDiscarding() throws IOException {
        var conn = connection(
                "HTTP/1.1 204 No Content\r\n"
                        + "Content-Length: 5\r\n"
                        + "\r\n"
                        + "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 0\r\n"
                        + "\r\n");

        var first = conn.newExchange(getRequest(), RequestOptions.defaults());
        assertEquals(204, first.responseStatusCode());
        first.discardResponseBody();

        var second = conn.newExchange(getRequest(), RequestOptions.defaults());
        assertEquals(200, second.responseStatusCode());
        second.close();
    }

    @Test
    void expectContinueFinalResponseSkipsRequestBodyAndReturnsResponse() throws IOException {
        var socket = new H1ConnectionTest.FakeSocket(
                "HTTP/1.1 413 Payload Too Large\r\n"
                        + "Content-Length: 0\r\n"
                        + "\r\n");
        var conn = new H1Connection(ConnectionTransport.of(socket), TEST_ROUTE, READ_TIMEOUT);
        var request = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("https://example.com/test"))
                .setHeaders(HttpHeaders.of(Map.of("Expect", List.of("100-continue"))))
                .setBody(DataStream.ofString("request-body"));

        var exchange = conn.newExchange(request, RequestOptions.defaults());
        exchange.writeRequestBody(request.body());

        assertEquals(413, exchange.responseStatusCode());
        assertFalse(socket.outputString().contains("request-body"));
        exchange.close();
    }

    @Test
    void expectContinueOverrideTrueAddsHeaderAndWaitsForContinue() throws IOException {
        // Server replies 100 Continue, then the final 200 once the body is sent.
        var socket = new H1ConnectionTest.FakeSocket(
                "HTTP/1.1 100 Continue\r\n"
                        + "\r\n"
                        + "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 0\r\n"
                        + "\r\n");
        var conn = new H1Connection(ConnectionTransport.of(socket), TEST_ROUTE, READ_TIMEOUT);
        // Request does NOT carry an Expect header; the override forces it.
        var request = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("https://example.com/test"))
                .setBody(DataStream.ofString("request-body"));
        var options = RequestOptions.builder().expectContinue(true).build();

        var exchange = conn.newExchange(request, options);
        exchange.writeRequestBody(request.body());

        assertEquals(200, exchange.responseStatusCode());
        var written = socket.outputString();
        assertTrue(written.toLowerCase().contains("expect: 100-continue"), "Expect header should be on the wire");
        // 100 Continue was received, so the body is sent.
        assertTrue(written.contains("request-body"));
        exchange.close();
    }

    @Test
    void expectContinueOverrideFalseStripsHeaderAndSkipsHandshake() throws IOException {
        // Only a final response is queued: if the client wrongly waited for 100 Continue it would
        // consume this 200 as the interim response and misbehave. It must send the body immediately.
        var socket = new H1ConnectionTest.FakeSocket(
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: 0\r\n"
                        + "\r\n");
        var conn = new H1Connection(ConnectionTransport.of(socket), TEST_ROUTE, READ_TIMEOUT);
        // Request carries Expect: 100-continue; the override suppresses it.
        var request = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("https://example.com/test"))
                .setHeaders(HttpHeaders.of(Map.of("Expect", List.of("100-continue"))))
                .setBody(DataStream.ofString("request-body"));
        var options = RequestOptions.builder().expectContinue(false).build();

        var exchange = conn.newExchange(request, options);
        exchange.writeRequestBody(request.body());

        assertEquals(200, exchange.responseStatusCode());
        var written = socket.outputString();
        assertFalse(written.toLowerCase().contains("expect:"), "Expect header should be suppressed");
        assertTrue(written.contains("request-body"));
        exchange.close();
    }

    private static final String OK_RESPONSE = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n";

    // Mirrors a request whose headers were replaced after the body was set, dropping framing headers.
    private static HttpRequest postWithoutFramingHeaders(DataStream body) {
        return HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("https://example.com/test"))
                .setBody(body)
                .setHeaders(HttpHeaders.ofModifiable())
                .toUnmodifiable();
    }

    private static String sendAndCapture(HttpRequest request) throws IOException {
        var socket = new H1ConnectionTest.FakeSocket(OK_RESPONSE);
        var conn = new H1Connection(ConnectionTransport.of(socket), TEST_ROUTE, READ_TIMEOUT);
        var exchange = conn.newExchange(request, RequestOptions.defaults());
        exchange.writeRequestBody(request.body());
        assertEquals(200, exchange.responseStatusCode());
        exchange.close();
        return socket.outputString();
    }

    private static String headerBlock(String written) {
        return written.substring(0, written.indexOf("\r\n\r\n") + 2).toLowerCase();
    }

    @Test
    void addsContentLengthForKnownLengthBodyWithoutFramingHeaders() throws IOException {
        var request = postWithoutFramingHeaders(DataStream.ofString("hello"));
        assertFalse(request.headers().hasHeader("content-length"));

        var written = sendAndCapture(request);

        assertTrue(headerBlock(written).contains("\r\ncontent-length: 5\r\n"), written);
        assertFalse(headerBlock(written).contains("transfer-encoding"), written);
        assertTrue(written.endsWith("\r\n\r\nhello"), written);
    }

    @Test
    void usesChunkedEncodingForUnknownLengthBodyWithoutFramingHeaders() throws IOException {
        var body = DataStream.ofInputStream(new ByteArrayInputStream("hello".getBytes()));
        assertFalse(body.hasKnownLength());
        var request = postWithoutFramingHeaders(body);

        var written = sendAndCapture(request);

        assertTrue(headerBlock(written).contains("\r\ntransfer-encoding: chunked\r\n"), written);
        assertFalse(headerBlock(written).contains("content-length"), written);
        assertTrue(written.endsWith("\r\n\r\n5\r\nhello\r\n0\r\n\r\n"), written);
    }

    @Test
    void keepsExistingContentLengthWithoutDuplicating() throws IOException {
        var request = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("https://example.com/test"))
                .setBody(DataStream.ofString("hello"));

        var headers = headerBlock(sendAndCapture(request));

        assertEquals(headers.indexOf("content-length:"), headers.lastIndexOf("content-length:"), headers);
        assertTrue(headers.contains("\r\ncontent-length: 5\r\n"), headers);
    }

    @Test
    void explicitChunkedEncodingWinsOverContentLength() throws IOException {
        // E.g. an interceptor opting into chunked encoding on a request that already carries Content-Length.
        // RFC 9112 Section 6.3: Transfer-Encoding overrides Content-Length, and a sender must not send both.
        var request = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("https://example.com/test"))
                .setBody(DataStream.ofString("hello"))
                .setHeader("Transfer-Encoding", "chunked")
                .toUnmodifiable();
        assertTrue(request.headers().hasHeader("content-length"));

        var written = sendAndCapture(request);

        assertTrue(headerBlock(written).contains("\r\ntransfer-encoding: chunked\r\n"), written);
        assertFalse(headerBlock(written).contains("content-length"), written);
        assertTrue(written.endsWith("\r\n\r\n5\r\nhello\r\n0\r\n\r\n"), written);
    }

    private static HttpRequest withTransferEncodings(DataStream body, String... values) {
        var request = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("https://example.com/test"))
                .setBody(body);
        for (var value : values) {
            request.addHeader("Transfer-Encoding", value);
        }
        return request.toUnmodifiable();
    }

    @Test
    void chunksBodyWhenFinalTransferCodingIsChunked() throws IOException {
        // RFC 9112 Section 6.1: chunked must be the final coding, and it frames the body.
        for (var request : new HttpRequest[] {
                withTransferEncodings(DataStream.ofString("hello"), "gzip, chunked"),
                withTransferEncodings(DataStream.ofString("hello"), "gzip", "chunked"),
                withTransferEncodings(DataStream.ofString("hello"), "Chunked")}) {
            var written = sendAndCapture(request);

            assertFalse(headerBlock(written).contains("content-length"), written);
            assertTrue(written.endsWith("\r\n\r\n5\r\nhello\r\n0\r\n\r\n"), written);
        }
    }

    @Test
    void rejectsTransferEncodingWhoseFinalCodingIsNotChunked() throws IOException {
        // Without chunked last the body can't be framed, and Content-Length must not be sent with Transfer-Encoding.
        assertRejectedBeforeWriting(withTransferEncodings(DataStream.ofString("hello"), "gzip"));
        assertRejectedBeforeWriting(withTransferEncodings(DataStream.ofString("hello"), "chunked, gzip"));
        assertRejectedBeforeWriting(withTransferEncodings(DataStream.ofString("hello"), "chunked", "gzip"));
        var withLength = withTransferEncodings(DataStream.ofString("hello"), "gzip")
                .toModifiable()
                .setHeader("Content-Length", "5")
                .toUnmodifiable();
        assertRejectedBeforeWriting(withLength);
    }

    @Test
    void sendsZeroContentLengthForEmptyRequestWhoseMethodDefinesContent() throws IOException {
        // RFC 9110 Section 8.6: a user agent should send Content-Length when the method defines a meaning for content.
        for (var method : new String[] {"POST", "PUT", "PATCH"}) {
            var request = HttpRequest.create()
                    .setMethod(method)
                    .setUri(SmithyUri.of("https://example.com/test"))
                    .toUnmodifiable();

            var headers = headerBlock(sendAndCapture(request));

            assertTrue(headers.contains("\r\ncontent-length: 0\r\n"), method + ": " + headers);
            assertFalse(headers.contains("transfer-encoding"), method + ": " + headers);
        }
    }

    @Test
    void sendsNoContentLengthForEmptyRequestWhoseMethodDoesNotDefineContent() throws IOException {
        // Methods are case-sensitive (RFC 9110 Section 9.1), so "post" isn't POST.
        for (var method : new String[] {"GET", "DELETE", "HEAD", "post"}) {
            var request = HttpRequest.create()
                    .setMethod(method)
                    .setUri(SmithyUri.of("https://example.com/test"))
                    .toUnmodifiable();

            var headers = headerBlock(sendAndCapture(request));

            assertFalse(headers.contains("content-length"), method + ": " + headers);
        }
    }

    @Test
    void contentLengthIsKeptForUnknownLengthBody() throws IOException {
        // The caller knows the length when the stream doesn't (e.g. a modeled Content-Length with an InputStream).
        var body = DataStream.ofInputStream(new ByteArrayInputStream("hello".getBytes()));
        var request = HttpRequest.create()
                .setMethod("PUT")
                .setUri(SmithyUri.of("https://example.com/test"))
                .setBody(body)
                .setHeader("Content-Length", "5")
                .toUnmodifiable();

        var written = sendAndCapture(request);

        assertTrue(headerBlock(written).contains("\r\ncontent-length: 5\r\n"), written);
        assertFalse(headerBlock(written).contains("transfer-encoding"), written);
        assertTrue(written.endsWith("\r\n\r\nhello"), written);
    }

    private static HttpRequest withContentLengths(DataStream body, String... values) {
        var request = HttpRequest.create()
                .setMethod("PUT")
                .setUri(SmithyUri.of("https://example.com/test"))
                .setBody(body);
        request.removeHeader("Content-Length");
        for (var value : values) {
            request.addHeader("Content-Length", value);
        }
        return request.toUnmodifiable();
    }

    private static DataStream unknownLength(String data) {
        return DataStream.ofInputStream(new ByteArrayInputStream(data.getBytes()));
    }

    private static void assertSingleContentLength(String written, String expected) {
        var headers = headerBlock(written);
        assertTrue(headers.contains("\r\ncontent-length: " + expected + "\r\n"), headers);
        assertEquals(headers.indexOf("content-length:"), headers.lastIndexOf("content-length:"), headers);
    }

    @Test
    void callerSuppliedBodyHonorsExplicitContentLength() throws IOException {
        // Low-level use: the caller declares the length and supplies the body through writeRequestBody, so
        // request.body() is empty and must not override the caller's Content-Length.
        var request = HttpRequest.create()
                .setMethod("PUT")
                .setUri(SmithyUri.of("https://example.com/test"))
                .setHeader("Content-Length", "5")
                .toUnmodifiable();
        var socket = new H1ConnectionTest.FakeSocket(OK_RESPONSE);
        var conn = new H1Connection(ConnectionTransport.of(socket), TEST_ROUTE, READ_TIMEOUT);

        var exchange = conn.newExchange(request, RequestOptions.defaults());
        exchange.writeRequestBody(DataStream.ofString("hello"));
        assertEquals(200, exchange.responseStatusCode());
        exchange.close();

        var written = socket.outputString();
        assertSingleContentLength(written, "5");
        assertTrue(written.endsWith("\r\n\r\nhello"), written);
    }

    @Test
    void matchingContentLengthIsSentVerbatim() throws IOException {
        // A numerically equal value is kept as written, since a custom signer may have signed it.
        var request = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("https://example.com/test"))
                .setBody(DataStream.ofString("hello"))
                .setHeader("Content-Length", "0005")
                .toUnmodifiable();

        assertSingleContentLength(sendAndCapture(request), "0005");
    }

    @Test
    void longPaddedContentLengthIsAcceptedAndSentVerbatim() throws IOException {
        var padded = "0".repeat(30) + "5";
        var request = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("https://example.com/test"))
                .setBody(DataStream.ofString("hello"))
                .setHeader("Content-Length", padded)
                .toUnmodifiable();

        assertSingleContentLength(sendAndCapture(request), padded);
    }

    @Test
    void rejectsContentLengthThatOverflows() throws IOException {
        assertRejectedBeforeWriting(withContentLengths(unknownLength("hello"), "9".repeat(20)));
    }

    @Test
    void rejectsConflictingContentLengthsForKnownLengthBody() throws IOException {
        assertRejectedBeforeWriting(withContentLengths(DataStream.ofString("hello"), "5", "99"));
    }

    @Test
    void rejectedRequestLeavesConnectionUsable() throws IOException {
        var socket = new H1ConnectionTest.FakeSocket(OK_RESPONSE);
        var conn = new H1Connection(ConnectionTransport.of(socket), TEST_ROUTE, READ_TIMEOUT);
        var invalid = withContentLengths(unknownLength("hello"), "5", "6");
        assertThrows(IllegalArgumentException.class, () -> conn.newExchange(invalid, RequestOptions.defaults()));

        // Nothing was written, so the connection can carry the next request.
        var exchange = conn.newExchange(getRequest(), RequestOptions.defaults());
        assertEquals(200, exchange.responseStatusCode());
        exchange.close();
    }

    @Test
    void repeatedEqualContentLengthsAreSentOnceForUnknownLengthBody() throws IOException {
        var written = sendAndCapture(withContentLengths(unknownLength("hello"), "5", "5"));

        assertSingleContentLength(written, "5");
        assertTrue(written.endsWith("\r\n\r\nhello"), written);
    }

    @Test
    void commaSeparatedEqualContentLengthsAreSentOnceForUnknownLengthBody() throws IOException {
        var written = sendAndCapture(withContentLengths(unknownLength("hello"), "5, 5"));

        assertSingleContentLength(written, "5");
    }

    @Test
    void rejectsConflictingContentLengthsForUnknownLengthBody() throws IOException {
        assertRejectedBeforeWriting(withContentLengths(unknownLength("hello"), "5", "6"));
        assertRejectedBeforeWriting(withContentLengths(unknownLength("hello"), "5, 6"));
    }

    @Test
    void rejectsInvalidContentLengthForUnknownLengthBody() throws IOException {
        assertRejectedBeforeWriting(withContentLengths(unknownLength("hello"), "abc"));
        assertRejectedBeforeWriting(withContentLengths(unknownLength("hello"), "-1"));
        assertRejectedBeforeWriting(withContentLengths(unknownLength("hello"), "+5"));
    }

    private static void assertRejectedBeforeWriting(HttpRequest request) throws IOException {
        var socket = new H1ConnectionTest.FakeSocket(OK_RESPONSE);
        var conn = new H1Connection(ConnectionTransport.of(socket), TEST_ROUTE, READ_TIMEOUT);

        assertThrows(IllegalArgumentException.class, () -> conn.newExchange(request, RequestOptions.defaults()));
        assertEquals("", socket.outputString());
    }

    @Test
    void addsNoFramingHeadersForBodylessRequest() throws IOException {
        var headers = headerBlock(sendAndCapture(getRequest()));

        assertFalse(headers.contains("content-length"), headers);
        assertFalse(headers.contains("transfer-encoding"), headers);
    }

    @Test
    void unwrapsIoExceptionFromHeaderConsumer() throws IOException {
        var socket = new H1ConnectionTest.FakeSocket("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n") {
            @Override
            public OutputStream getOutputStream() {
                return new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        throw new IOException("boom");
                    }

                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        throw new IOException("boom");
                    }
                };
            }
        };
        var conn = new H1Connection(ConnectionTransport.of(socket), TEST_ROUTE, READ_TIMEOUT);
        var request = HttpRequest.create()
                .setMethod("GET")
                .setUri(SmithyUri.of("https://example.com/test"))
                .setHeaders(HttpHeaders.of(Map.of("X-Big", List.of("x".repeat(9000)))));

        var thrown = assertThrows(IOException.class, () -> conn.newExchange(request, RequestOptions.defaults()));
        assertEquals("boom", thrown.getMessage());
    }

    @Test
    void rejectsRequestLineInjectionViaMethod() throws IOException {
        // A method containing CR/LF would inject extra bytes into the request line. RFC 7230 method =
        // token, so it must be rejected before being written.
        var socket = new H1ConnectionTest.FakeSocket("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n");
        var conn = new H1Connection(ConnectionTransport.of(socket), TEST_ROUTE, READ_TIMEOUT);
        var request = HttpRequest.create()
                .setMethod("GET\r\nX-Injected: 1\r\nGET")
                .setUri(SmithyUri.of("https://example.com/test"));

        assertThrows(IllegalArgumentException.class,
                () -> conn.newExchange(request, RequestOptions.defaults()));
        // Nothing malformed reached the wire.
        assertFalse(socket.outputString().contains("X-Injected"));
    }

    @Test
    void rejectsMethodWithSpace() throws IOException {
        var socket = new H1ConnectionTest.FakeSocket("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n");
        var conn = new H1Connection(ConnectionTransport.of(socket), TEST_ROUTE, READ_TIMEOUT);
        var request = HttpRequest.create()
                .setMethod("GET ")
                .setUri(SmithyUri.of("https://example.com/test"));

        assertThrows(IllegalArgumentException.class,
                () -> conn.newExchange(request, RequestOptions.defaults()));
    }

    @Test
    void writesRawPathAndQueryInRequestLine() throws IOException {
        var socket = new H1ConnectionTest.FakeSocket("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n");
        var conn = new H1Connection(ConnectionTransport.of(socket), TEST_ROUTE, READ_TIMEOUT);
        var request = HttpRequest.create()
                .setMethod("GET")
                .setUri(SmithyUri.of("https://example.com/a%2Fb?prefix=x%2Fy"));

        var exchange = conn.newExchange(request, RequestOptions.defaults());
        exchange.responseStatusCode();

        assertTrue(socket.outputString().startsWith("GET /a%2Fb?prefix=x%2Fy HTTP/1.1\r\n"));
        exchange.close();
    }

}
