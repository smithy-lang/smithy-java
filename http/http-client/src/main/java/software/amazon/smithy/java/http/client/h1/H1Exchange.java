/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.h1;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.List;
import software.amazon.smithy.java.http.api.HeaderName;
import software.amazon.smithy.java.http.api.HeaderUtils;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.http.api.ModifiableHttpHeaders;
import software.amazon.smithy.java.http.client.HttpExchange;
import software.amazon.smithy.java.http.client.connection.Route;
import software.amazon.smithy.java.io.datastream.DataStream;

/**
 * HTTP/1.1 exchange implementation, handling a single request/response over a connection.
 *
 * <h2>Request/Response Flow</h2>
 * <p>HTTP/1.1 allows one active exchange per connection. This class enforces the client-side ordering:
 * <ol>
 *   <li>Request line and headers are written when the exchange is initialized</li>
 *   <li>Request body is written via {@link #writeRequestBody(DataStream)}, unless a final Expect response skips it</li>
 *   <li>Final response is read via {@link #responseStatusCode()}, {@link #responseHeaders()}, {@link #responseBody()}</li>
 * </ol>
 *
 * <h2>Expect: 100-continue</h2>
 * <p>When the request includes {@code Expect: 100-continue}, the client:
 * <ol>
 *   <li>Sends headers and waits for 100 Continue response</li>
 *   <li>If server sends 100, proceeds to send body</li>
 *   <li>If server sends 4xx/5xx, skips body transmission</li>
 *   <li>If server doesn't respond within timeout, proceeds anyway</li>
 * </ol>
 *
 * <h2>Proxy Support</h2>
 * <p>When used through a non-tunneled HTTP proxy, requests are formatted with absolute URIs instead of relative paths:
 * <ul>
 *   <li>Direct/tunneled: {@code GET /users HTTP/1.1}</li>
 *   <li>HTTP proxy: {@code GET http://api.example.com/users HTTP/1.1}</li>
 * </ul>
 *
 * <h2>Transfer Encoding</h2>
 * <p>Supports both chunked transfer encoding and fixed Content-Length for request and response bodies.
 */
final class H1Exchange implements HttpExchange {

    private static final int MAX_RESPONSE_HEADER_COUNT = 512;
    private static final long DEFAULT_CONTINUE_TIMEOUT_MS = 1000; // 1 second

    // Pre-allocated byte arrays for constant HTTP strings
    private static final byte[] HTTP_1_1_CRLF = " HTTP/1.1\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CRLF = "\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] COLON_SPACE = ": ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HOST_HEADER = "Host: ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CONTENT_LENGTH_HEADER = "content-length: ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CHUNKED_HEADER = "transfer-encoding: chunked\r\n"
            .getBytes(StandardCharsets.US_ASCII);

    private static final HttpHeaders.HeaderWithValueConsumer<UnsyncBufferedOutputStream> WRITE_HEADER =
            H1Exchange::writeHeader;

    private static final HttpHeaders.HeaderWithValueConsumer<UnsyncBufferedOutputStream> WRITE_NON_LENGTH_HEADER =
            (out, name, value) -> {
                if (!HeaderName.CONTENT_LENGTH.name().equals(name)) {
                    writeHeader(out, name, value);
                }
            };

    // RFC 7230 token characters (method = token). Used to validate the request method before it is
    // written raw into the request line, so a hostile method string cannot inject CR/LF (request-line
    // injection). Marks each valid tchar as true.
    private static final boolean[] METHOD_TOKEN_CHARS = new boolean[128];

    static {
        for (char c = 'a'; c <= 'z'; c++) {
            METHOD_TOKEN_CHARS[c] = true;
        }
        for (char c = 'A'; c <= 'Z'; c++) {
            METHOD_TOKEN_CHARS[c] = true;
        }
        for (char c = '0'; c <= '9'; c++) {
            METHOD_TOKEN_CHARS[c] = true;
        }
        for (char c : "!#$%&'*+-.^_`|~".toCharArray()) {
            METHOD_TOKEN_CHARS[c] = true;
        }
    }

    private final H1Connection connection;
    private final Route route;
    private final byte[] responseLineBuffer = new byte[H1Connection.RESPONSE_LINE_BUFFER_SIZE];

    private HttpRequest request;
    private OutputStream requestOut;
    private InputStream responseIn;
    private ChunkedInputStream chunkedResponseIn; // Reference for trailer access
    private HttpHeaders responseHeaders;
    private HttpVersion responseVersion;
    private long responseContentLength = -1;
    private boolean responseChunked;
    // Keep-alive override from the response Connection header: null = not specified (use protocol
    // default), TRUE = keep-alive, FALSE = close. Set by captureControlHeader alongside the other
    // response header fields.
    private Boolean responseKeepAlive;
    private int statusCode = -1;
    private boolean requestWritten = false;
    private boolean expectContinueHandled = false;
    private boolean closed;
    private byte[] chunkedRequestBuffer;
    // Request framing, resolved by resolveRequestFraming before anything is written: whether the body is sent with
    // chunked transfer encoding, the single Content-Length value to send (null for none), and whether the request's
    // own Content-Length headers are replaced by that value.
    private boolean requestChunked;
    private String requestContentLength;
    private boolean replaceContentLength;

    /**
     * Create a reusable HTTP/1.1 exchange.
     *
     * @param connection the HTTP/1.1 connection to use
     * @param route the route this connection is for (needed for proxy formatting)
     */
    H1Exchange(H1Connection connection, Route route) {
        this.connection = connection;
        this.route = route;
    }

    /**
     * Initializes this exchange for the next request on the connection.
     *
     * <p>Immediately writes request line and headers to the connection.
     *
     * @param request the HTTP request to send
     * @return this reusable exchange
     * @throws IOException if writing request line or headers fails
     */
    H1Exchange init(HttpRequest request) throws IOException {
        this.request = request;
        this.requestOut = null;
        this.responseIn = null;
        this.chunkedResponseIn = null;
        this.responseHeaders = null;
        this.responseVersion = null;
        this.responseContentLength = -1;
        this.responseChunked = false;
        this.responseKeepAlive = null;
        this.statusCode = -1;
        this.requestWritten = false;
        this.expectContinueHandled = false;
        this.closed = false;
        // Validate framing before writing, so an invalid request leaves nothing in the connection's buffer.
        resolveRequestFraming(request);

        // Write request line and headers directly to output buffer
        UnsyncBufferedOutputStream out = connection.getOutputStream();
        writeRequestLine(out);
        writeHeaders(out, request.headers());

        // Only flush if no body - otherwise body write will flush
        if (request.body() == null || request.body().contentLength() == 0) {
            out.flush();
            requestWritten = true;
        }

        return this;
    }

    @Override
    public HttpRequest request() {
        return request;
    }

    OutputStream requestBody() {
        if (requestOut == null) {
            UnsyncBufferedOutputStream socketOut = connection.getOutputStream();
            var headers = request.headers();

            // Handle Expect: 100-continue before creating output stream
            String expectHeader = headers.firstValue(HeaderName.EXPECT);
            if (expectHeader != null && expectHeader.equalsIgnoreCase("100-continue")) {
                try {
                    handleExpectContinue();
                } catch (IOException e) {
                    // Wrap exception for later throwing when writing
                    requestOut = new FailingOutputStream(e);
                    return requestOut;
                }
                if (requestWritten) {
                    requestOut = OutputStream.nullOutputStream();
                    return requestOut;
                }
            }

            if (requestChunked) {
                requestOut = new ChunkedOutputStream(socketOut, chunkedRequestBuffer());
            } else {
                requestOut = new NonClosingOutputStream(socketOut);
            }
        }
        return requestOut;
    }

    @Override
    public void writeRequestBody(DataStream body) throws IOException {
        try (OutputStream out = requestBody()) {
            if (body != null) {
                // Use writeTo, not asInputStream().transferTo: a body can flush per message via writeTo,
                // which for a chunked request sends each message as its own chunk. transferTo would
                // coalesce them, deadlocking a send-then-await-reply event protocol.
                body.writeTo(out);
            }
        }
    }

    @Override
    public InputStream responseBody() throws IOException {
        if (responseIn == null) {
            ensureRequestComplete();
            if (statusCode == -1) {
                parseStatusLineAndHeaders();
            }
            responseIn = createResponseStream();
        }
        return responseIn;
    }

    @Override
    public ReadableByteChannel responseBodyChannel() throws IOException {
        if (responseIn != null) {
            return Channels.newChannel(responseIn);
        }

        ensureRequestComplete();
        if (statusCode == -1) {
            parseStatusLineAndHeaders();
        }

        if (responseChunked || responseContentLength < 0) {
            return Channels.newChannel(responseBody());
        }

        if (noBodyResponseStatus(statusCode) || "HEAD".equalsIgnoreCase(request.method())) {
            return new FixedLengthResponseChannel(this,
                    connection.getInputStream(),
                    connection.getReadableChannel(),
                    0);
        }

        return new FixedLengthResponseChannel(this,
                connection.getInputStream(),
                connection.getReadableChannel(),
                responseContentLength);
    }

    @Override
    public void discardResponseBody() throws IOException {
        if (responseIn != null) {
            try {
                responseIn.transferTo(OutputStream.nullOutputStream());
            } finally {
                responseIn.close();
            }
            return;
        }

        ensureRequestComplete();
        if (statusCode == -1) {
            parseStatusLineAndHeaders();
        }

        if (noBodyResponseStatus(statusCode) || "HEAD".equalsIgnoreCase(request.method())) {
            close();
        } else if (responseChunked) {
            discardChunkedResponseBody(connection.getInputStream());
            close();
        } else if (responseContentLength >= 0) {
            connection.getInputStream().discard(responseContentLength);
            close();
        } else {
            responseIn = createResponseStream();
            try {
                responseIn.transferTo(OutputStream.nullOutputStream());
            } finally {
                responseIn.close();
            }
        }
    }

    @Override
    public void setRequestTrailers(HttpHeaders trailers) {
        if (!(requestOut instanceof ChunkedOutputStream cos)) {
            throw new IllegalStateException("Request trailers require chunked transfer encoding");
        }
        cos.setTrailers(trailers);
    }

    @Override
    public HttpHeaders responseHeaders() throws IOException {
        if (responseHeaders == null) {
            ensureRequestComplete();
            parseStatusLineAndHeaders();
        }
        return responseHeaders;
    }

    @Override
    public int responseStatusCode() throws IOException {
        if (statusCode == -1) {
            ensureRequestComplete();
            parseStatusLineAndHeaders();
        }
        return statusCode;
    }

    @Override
    public HttpVersion responseVersion() throws IOException {
        if (responseVersion == null) {
            ensureRequestComplete();
            parseStatusLineAndHeaders();
        }
        return responseVersion;
    }

    @Override
    public void close() throws IOException {
        if (!closed) {
            closed = true;
            try {
                if (responseIn != null) {
                    responseIn.close();
                }
                if (requestOut != null) {
                    requestOut.close();
                }
            } finally {
                connection.releaseExchange();
            }
        }
    }

    void responseBodyClosed() throws IOException {
        if (!closed) {
            closed = true;
            try {
                if (requestOut != null) {
                    requestOut.close();
                }
            } finally {
                connection.releaseExchange();
            }
        }
    }

    /**
     * Get trailer headers from chunked transfer encoding response.
     *
     * <p>Trailers are only available for chunked responses after the entire
     * response body has been read. For non-chunked responses, this returns null.
     *
     * @return trailer headers, or null if no trailers were received
     */
    @Override
    public HttpHeaders responseTrailerHeaders() {
        // Trailers are only available from chunked responses
        if (chunkedResponseIn != null) {
            return chunkedResponseIn.getTrailers();
        }
        return null;
    }

    /**
     * Handle Expect: 100-continue negotiation.
     *
     * <p>Waits up to N seconds for 100 Continue response:
     * <ul>
     *   <li>100 Continue → proceed with body</li>
     *   <li>417 Expectation Failed → throw exception</li>
     *   <li>Other response → parse as final response, skip body</li>
     *   <li>Timeout → proceed with body anyway</li>
     * </ul>
     *
     * @throws IOException if error response received or I/O fails
     */
    private void handleExpectContinue() throws IOException {
        if (expectContinueHandled) {
            return;
        }
        expectContinueHandled = true;

        // The request line and headers were buffered in init() but not flushed (a body is present, and
        // the body write normally flushes). For Expect: 100-continue we must put the headers on the wire
        // now -- otherwise the server never sees the request, never sends the interim 100, and we block
        // until the read times out (which, on the epoll transport, closes the connection).
        connection.getOutputStream().flush();

        UnsyncBufferedInputStream in = connection.getInputStream();

        // Set socket timeout for 100-continue response
        int originalTimeout;
        try {
            originalTimeout = connection.getSocketTimeout();
            connection.setSocketTimeout((int) DEFAULT_CONTINUE_TIMEOUT_MS);
        } catch (IOException e) {
            // Can't set timeout - proceed without waiting
            return;
        }

        try {
            // Try to read 100 Continue response
            int lineLen = readLine(in);

            if (lineLen <= 0) {
                // Timeout waiting for response - proceed with body
                return;
            }

            int code = parseStatusLine(responseLineBuffer, lineLen);

            if (code == 100) {
                // 100 Continue received - read and discard headers, proceed with body
                while (readLine(in) > 0) {
                    // Skip header lines until empty line
                }
            } else {
                // Server sent final response without 100 Continue
                // Parse as final response, must not send body
                parseStatusAndHeaders(code, in);
                requestWritten = true; // Skip body transmission
            }
        } catch (SocketTimeoutException e) {
            // Timeout waiting for 100 Continue - proceed with body anyway
            // Some servers don't support 100-continue and just ignore it
        } finally {
            // Restore original timeout
            try {
                connection.setSocketTimeout(originalTimeout);
            } catch (IOException ignored) {}
        }
    }

    private int readLine(UnsyncBufferedInputStream in) throws IOException {
        return in.readLine(responseLineBuffer, H1Connection.RESPONSE_LINE_BUFFER_SIZE);
    }

    // RFC 7230: method = token. Reject anything else (in particular CR/LF and SP) before it is written
    // raw into the request line, so an attacker-controlled method can't inject extra request-line bytes.
    private static void validateMethod(String method) {
        if (method.isEmpty()) {
            throw new IllegalArgumentException("HTTP method must not be empty");
        }
        for (int i = 0; i < method.length(); i++) {
            char c = method.charAt(i);
            if (c >= 128 || !METHOD_TOKEN_CHARS[c]) {
                throw new IllegalArgumentException("Invalid character in HTTP method: " + method);
            }
        }
    }

    private void writeRequestLine(UnsyncBufferedOutputStream out) throws IOException {
        String method = request.method();
        validateMethod(method);
        out.writeAscii(method);
        out.write(' ');

        var uri = request.uri();
        if ("CONNECT".equals(request.method())) {
            // CONNECT uses authority-form: host:port
            out.writeAscii(uri.getHost());
            int port = uri.getPort();
            if (port != -1) {
                out.write(':');
                out.writeAscii(Integer.toString(port));
            }
        } else if (isHttpProxyWithoutTunnel()) {
            out.writeAscii(uri.toString());
        } else {
            String path = uri.getPath();
            if (path.isEmpty()) {
                out.write('/');
            } else {
                out.writeAscii(path);
            }

            String query = uri.getQuery();
            if (query != null && !query.isEmpty()) {
                out.write('?');
                out.writeAscii(query);
            }
        }

        out.write(HTTP_1_1_CRLF);
    }

    /**
     * Check if this request is going through an HTTP proxy without a tunnel.
     *
     * @return true if absolute URI format is needed
     */
    private boolean isHttpProxyWithoutTunnel() {
        return route != null && (route.usesProxy() && !route.isSecure());
    }

    private void writeHeaders(UnsyncBufferedOutputStream out, HttpHeaders headers) throws IOException {
        // Ensure Host header is present
        if (headers.firstValue(HeaderName.HOST) == null) {
            var uri = request.uri();
            out.write(HOST_HEADER);
            out.writeAscii(uri.getHost());
            int port = uri.getPort();
            // Include port only if non-default for the scheme
            if (port != -1 && port != defaultPort(uri.getScheme())) {
                out.write(':');
                out.writeAscii(Integer.toString(port));
            }
            out.write(CRLF);
        }

        try {
            headers.forEachEntry(out, replaceContentLength ? WRITE_NON_LENGTH_HEADER : WRITE_HEADER);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }

        if (requestContentLength != null) {
            out.write(CONTENT_LENGTH_HEADER);
            out.writeAscii(requestContentLength);
            out.write(CRLF);
        } else if (requestChunked && headers.firstValue(HeaderName.TRANSFER_ENCODING) == null) {
            out.write(CHUNKED_HEADER);
        }

        // Blank line to end headers
        out.write(CRLF);
    }

    private static void writeHeader(UnsyncBufferedOutputStream out, String name, String value) {
        try {
            out.writeAscii(name);
            out.write(COLON_SPACE);
            out.writeAscii(value);
            out.write(CRLF);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Resolve how the request body is framed (RFC 9112 Section 6.3), so exactly one validated framing is sent.
     *
     * <ul>
     *   <li>Transfer-Encoding is sent as-is and its final coding must be chunked (RFC 9112 Section 6.1), which frames
     *   the body. It overrides Content-Length, and a sender must not send both.</li>
     *   <li>The caller's Content-Length is honored, since the body may be supplied through
     *   {@link #writeRequestBody} or {@link #requestBody()} rather than {@code request.body()}. Its values, including
     *   comma-separated lists, must all be the same non-negative integer (RFC 9110 Section 8.6), and the first is sent
     *   once as written. {@code DefaultHttpClient} reconciles it with the body it sends.</li>
     *   <li>Without either, Content-Length is added for a body of known length, and chunked encoding is used for one
     *   of unknown length. An empty POST, PUT, or PATCH gets Content-Length: 0.</li>
     * </ul>
     *
     * @throws IllegalArgumentException if the request has conflicting or invalid Content-Length values, or a
     *     Transfer-Encoding whose final coding isn't chunked.
     */
    private void resolveRequestFraming(HttpRequest request) {
        var headers = request.headers();
        List<String> contentLengths = headers.allValues(HeaderName.CONTENT_LENGTH);
        List<String> transferEncodings = headers.allValues(HeaderName.TRANSFER_ENCODING);
        DataStream body = request.body();
        long bodyLength = body == null ? 0 : body.contentLength();

        replaceContentLength = !contentLengths.isEmpty();
        requestContentLength = null;
        requestChunked = false;
        if (!transferEncodings.isEmpty()) {
            // Anything else leaves the body unframed, since Content-Length is dropped with Transfer-Encoding.
            if (!endsWithChunked(transferEncodings)) {
                throw new IllegalArgumentException(
                        "Request Transfer-Encoding must end with chunked: " + transferEncodings);
            }
            requestChunked = true;
        } else if (!contentLengths.isEmpty()) {
            requestContentLength = validatedContentLength(contentLengths);
        } else if (bodyLength > 0) {
            requestContentLength = Long.toString(bodyLength);
        } else if (bodyLength < 0) {
            requestChunked = true;
        } else if (definesContent(request.method())) {
            // RFC 9110 Section 8.6: send Content-Length when the method defines a meaning for content, even if empty.
            // Some servers reject such a request without it (411 Length Required).
            requestContentLength = "0";
        }
    }

    private static boolean endsWithChunked(List<String> transferEncodings) {
        String last = transferEncodings.get(transferEncodings.size() - 1);
        return "chunked".equalsIgnoreCase(last.substring(last.lastIndexOf(',') + 1).strip());
    }

    // Methods are case-sensitive (RFC 9110 Section 9.1).
    private static boolean definesContent(String method) {
        return "POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method);
    }

    /**
     * Validate Content-Length values, each possibly a comma-separated list, that must all be the same non-negative
     * integer (RFC 9110 Section 8.6). Returns the first value as written, so a padded value is sent unchanged.
     */
    private static String validatedContentLength(List<String> values) {
        if (HeaderUtils.parseContentLength(values) < 0) {
            throw new IllegalArgumentException("Invalid or conflicting Content-Length values: " + values);
        }
        String first = values.get(0);
        int comma = first.indexOf(',');
        return (comma < 0 ? first : first.substring(0, comma)).strip();
    }

    private void ensureRequestComplete() throws IOException {
        if (!requestWritten) {
            if (requestOut != null) {
                requestOut.close();
            }
            connection.getOutputStream().flush();
            requestWritten = true;
        }
    }

    private byte[] chunkedRequestBuffer() {
        if (chunkedRequestBuffer == null) {
            chunkedRequestBuffer = new byte[ChunkedOutputStream.DEFAULT_CHUNK_SIZE];
        }
        return chunkedRequestBuffer;
    }

    private void parseStatusLineAndHeaders() throws IOException {
        // If we already parsed during Expect: 100-continue, return
        if (statusCode != -1) {
            return;
        }

        UnsyncBufferedInputStream in = connection.getInputStream();

        try {
            // Loop to skip 1xx interim responses (RFC 9110 Section 15.2)
            // Examples: 100 Continue, 103 Early Hints
            int code;
            do {
                int lineLen = readLine(in);
                if (lineLen <= 0) {
                    throw new IOException("Empty HTTP response from " + request.uri());
                }
                code = parseStatusLine(responseLineBuffer, lineLen);

                if (code >= 100 && code < 200) {
                    // Skip 1xx interim response headers
                    while (readLine(in) > 0) {
                        // Discard header lines until empty line
                    }
                }
            } while (code >= 100 && code < 200);

            parseStatusAndHeaders(code, in);
        } catch (SocketTimeoutException e) {
            connection.markInactive();
            throw new SocketTimeoutException("Read timeout while waiting for HTTP response headers from "
                    + request.uri() + " (check read timeout configuration)");
        }
    }

    /**
     * Parse status line. Expects "HTTP/1.x NNN ...".
     * Sets responseVersion and returns status code.
     * Also detects HTTP/1.0 and disables keep-alive (HTTP/1.0 defaults to close).
     */
    private int parseStatusLine(byte[] buf, int len) throws IOException {
        // Validate HTTP version - must be "HTTP/1.0" or "HTTP/1.1".
        // Minimum valid status line: "HTTP/1.x NNN" = 12 bytes
        if (len < 12
                || buf[0] != 'H'
                || buf[1] != 'T'
                || buf[2] != 'T'
                || buf[3] != 'P'
                || buf[4] != '/'
                || buf[5] != '1'
                || buf[6] != '.'
                || buf[8] != ' ') {
            throw new IOException("Malformed HTTP response status line: "
                    + new String(buf, 0, len, StandardCharsets.US_ASCII));
        }

        byte minor = buf[7];
        if (minor == '1') {
            responseVersion = HttpVersion.HTTP_1_1;
        } else if (minor == '0') {
            responseVersion = HttpVersion.HTTP_1_0;
            connection.setKeepAlive(false); // HTTP/1.0 defaults to Connection: close
        } else {
            throw new IOException("Unsupported HTTP version: HTTP/1." + (char) minor);
        }

        // Parse 3-digit status code directly from bytes (positions 9, 10, 11)
        byte c1 = buf[9];
        byte c2 = buf[10];
        byte c3 = buf[11];

        if (c1 < '0' || c1 > '9' || c2 < '0' || c2 > '9' || c3 < '0' || c3 > '9') {
            throw new IOException("Invalid status code in HTTP response: "
                    + new String(buf, 0, len, StandardCharsets.US_ASCII));
        }

        return ((c1 - '0') * 100) + ((c2 - '0') * 10) + (c3 - '0');
    }

    private void parseStatusAndHeaders(int code, UnsyncBufferedInputStream in) throws IOException {
        this.statusCode = code;
        if (statusCode < 100 || statusCode > 599) {
            throw new IOException("Invalid HTTP status code: " + statusCode);
        }

        ModifiableHttpHeaders headers = HttpHeaders.ofModifiable();
        int headerCount = 0;

        int lineLen;
        while ((lineLen = readLine(in)) > 0) {
            headerCount++;
            if (headerCount > MAX_RESPONSE_HEADER_COUNT) {
                throw new IOException("Too many HTTP headers: " + headerCount
                        + " exceeds maximum of " + MAX_RESPONSE_HEADER_COUNT);
            }

            int colon = H1Utils.findHeaderColon(responseLineBuffer, lineLen);
            if (colon <= 0) {
                throw new IOException("Invalid header line: "
                        + new String(responseLineBuffer, 0, lineLen, StandardCharsets.US_ASCII));
            }
            int valueStart = H1Utils.headerValueStart(responseLineBuffer, colon, lineLen);
            int valueEnd = H1Utils.headerValueEnd(responseLineBuffer, valueStart, lineLen);
            String name = H1Utils.parseHeaderLine(responseLineBuffer, colon, valueStart, valueEnd, headers);
            captureControlHeader(responseLineBuffer, valueStart, valueEnd, name);
        }

        this.responseHeaders = headers;

        if (responseKeepAlive != null) {
            connection.setKeepAlive(responseKeepAlive);
        }
    }

    // Records the content-length, transfer-encoding, and connection (keep-alive) response headers into
    // the corresponding instance fields. Other headers (including content-type) are still parsed into
    // responseHeaders by the caller; they just don't drive transport behavior, so they are ignored here.
    private void captureControlHeader(byte[] line, int valueStart, int valueEnd, String name) throws IOException {
        switch (name) {
            case "content-length" -> {
                long length = parseContentLength(line, valueStart, valueEnd);
                if (responseContentLength >= 0 && responseContentLength != length) {
                    throw new IOException("Conflicting Content-Length headers: "
                            + responseContentLength + " and " + length);
                }
                responseContentLength = length;
            }
            case "transfer-encoding" -> responseChunked = containsChunked(line, valueStart, valueEnd);
            case "connection" -> {
                if (equalsIgnoreCase(line, valueStart, valueEnd, "close")) {
                    responseKeepAlive = Boolean.FALSE;
                } else if (equalsIgnoreCase(line, valueStart, valueEnd, "keep-alive")) {
                    responseKeepAlive = Boolean.TRUE;
                }
            }
            default -> {
            }
        }
    }

    private static boolean isOWS(byte b) {
        return b == ' ' || b == '\t';
    }

    private static long parseContentLength(byte[] line, int start, int end) throws IOException {
        if (start == end) {
            throw new IOException("Invalid empty Content-Length header");
        }
        long result = 0;
        for (int i = start; i < end; i++) {
            byte b = line[i];
            if (b < '0' || b > '9') {
                throw new IOException("Invalid Content-Length header: "
                        + new String(line, start, end - start, StandardCharsets.US_ASCII));
            }
            result = result * 10 + (b - '0');
            if (result < 0) {
                throw new IOException("Invalid Content-Length header: value overflow");
            }
        }
        return result;
    }

    private InputStream createResponseStream() throws IOException {
        UnsyncBufferedInputStream socketIn = connection.getInputStream();

        // No body for certain status codes or HEAD response, regardless of Content-Length.
        if (noBodyResponseStatus(statusCode) || "HEAD".equalsIgnoreCase(request.method())) {
            return new FixedLengthResponseInputStream(this, socketIn, 0);
        }

        // RFC 9112 6.1: a message with both Transfer-Encoding and Content-Length is malformed (a request
        // smuggling vector). Reject it, and don't reuse the connection -- its framing is ambiguous, so any
        // leftover bytes would desync the next exchange on this connection.
        if (responseChunked && responseContentLength >= 0) {
            connection.setKeepAlive(false);
            throw new IOException("Response has both Transfer-Encoding and Content-Length headers");
        }

        if (responseChunked) {
            chunkedResponseIn = new ChunkedInputStream(socketIn, this, responseLineBuffer);
            return chunkedResponseIn;
        }

        if (responseContentLength >= 0) {
            return new FixedLengthResponseInputStream(this, socketIn, responseContentLength);
        }

        // Read until close for close-delimited responses.
        connection.setKeepAlive(false);
        return new CloseReleasingResponseInputStream(this, socketIn);
    }

    /**
     * Fast check for "chunked" token in transfer-encoding value.
     */
    private static boolean containsChunked(byte[] value, int start, int end) {
        int len = end - start;
        if (len < 7) {
            return false;
        }

        // Fast path: exact match
        if (len == 7 && equalsIgnoreCase(value, start, end, "chunked")) {
            return true;
        }

        int tokenStart = start;
        for (int i = start; i <= end; i++) {
            if (i == end || value[i] == ',') {
                int tokenEnd = i;
                while (tokenStart < tokenEnd && isOWS(value[tokenStart])) {
                    tokenStart++;
                }
                while (tokenEnd > tokenStart && isOWS(value[tokenEnd - 1])) {
                    tokenEnd--;
                }
                if (tokenEnd - tokenStart == 7 && equalsIgnoreCase(value, tokenStart, tokenEnd, "chunked")) {
                    return true;
                }
                tokenStart = i + 1;
            }
        }

        return false;
    }

    private static boolean equalsIgnoreCase(byte[] bytes, int start, int end, String expected) {
        if (end - start != expected.length()) {
            return false;
        }
        for (int i = 0; i < expected.length(); i++) {
            byte b = bytes[start + i];
            char c = expected.charAt(i);
            if ((b | 0x20) != c) {
                return false;
            }
        }
        return true;
    }

    private void discardChunkedResponseBody(UnsyncBufferedInputStream in) throws IOException {
        for (;;) {
            int lineLen = readLine(in);
            long chunkSize = parseChunkSize(responseLineBuffer, lineLen);

            if (chunkSize == 0) {
                discardTrailers(in);
                return;
            }

            in.discard(chunkSize);
            readChunkCrlf(in);
        }
    }

    private void discardTrailers(UnsyncBufferedInputStream in) throws IOException {
        int trailerCount = 0;
        while (readLine(in) > 0) {
            trailerCount++;
            if (trailerCount > MAX_RESPONSE_HEADER_COUNT) {
                throw new IOException("Too many HTTP trailers: " + trailerCount
                        + " exceeds maximum of " + MAX_RESPONSE_HEADER_COUNT);
            }
        }
    }

    private static long parseChunkSize(byte[] line, int lineLen) throws IOException {
        if (lineLen <= 0) {
            throw new IOException("Empty chunk size line");
        }

        int sizeEnd = lineLen;
        for (int i = 0; i < lineLen; i++) {
            byte b = line[i];
            if (b == ';' || isOWS(b)) {
                sizeEnd = i;
                break;
            }
        }

        if (sizeEnd == 0) {
            throw new IOException("Missing chunk size");
        }

        long value = 0;
        for (int i = 0; i < sizeEnd; i++) {
            byte b = line[i];
            int digit;
            if (b >= '0' && b <= '9') {
                digit = b - '0';
            } else if (b >= 'a' && b <= 'f') {
                digit = 10 + (b - 'a');
            } else if (b >= 'A' && b <= 'F') {
                digit = 10 + (b - 'A');
            } else {
                throw new IOException("Invalid hex character in chunk size: " + (char) b);
            }
            if ((value & 0xF000_0000_0000_0000L) != 0) {
                throw new IOException("HTTP/1.1 chunk size overflow");
            }
            value = (value << 4) | digit;
        }
        return value;
    }

    private static void readChunkCrlf(UnsyncBufferedInputStream in) throws IOException {
        int cr = in.read();
        int lf = in.read();
        if (cr == -1 || lf == -1) {
            throw new IOException("Unexpected end of stream: expected CRLF after chunk data");
        }
        if (cr != '\r' || lf != '\n') {
            throw new IOException(String.format("Expected CRLF after chunk data, got 0x%02X 0x%02X", cr, lf));
        }
    }

    /**
     * Check if status code indicates no response body per RFC 9110 Section 6.4.1.
     */
    private static boolean noBodyResponseStatus(int statusCode) {
        return statusCode == 204 || statusCode == 304 || (statusCode >= 100 && statusCode < 200);
    }

    /**
     * Get default port for scheme (80 for http or unknown, 443 for https).
     */
    private static int defaultPort(String scheme) {
        return "https".equalsIgnoreCase(scheme) ? 443 : 80;
    }
}
