/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import software.amazon.smithy.java.http.api.HeaderName;
import software.amazon.smithy.java.http.api.Http1Syntax;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.http.api.ModifiableHttpHeaders;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.server.ConnectionInfo;
import software.amazon.smithy.java.server.core.ServerExchange;
import software.amazon.smithy.java.server.core.ServerHttpException;

/**
 * One HTTP/1.1 connection, running on its own virtual thread.
 *
 * <p>The connection is also the {@link ServerExchange} for each of its requests, one after another, so a request
 * allocates no exchange. The thread reads a request head into the connection's input buffer, calls the pipeline,
 * which reads the body and writes the response through this object, and loops.
 *
 * <h2>Buffers</h2>
 * <ul>
 *     <li>The input buffer holds request heads and whatever else arrived with them. It is reused, so the head is
 *     valid only until the exchange ends.</li>
 *     <li>A request body is copied or read into an array of its own that is never reused: deserialized values may
 *     be views of it.</li>
 *     <li>The output buffer holds the response head and small bodies, so a typical response is one write.</li>
 * </ul>
 *
 * <h2>Parsing</h2>
 * Strict: lines end in CRLF, no whitespace before a header's colon, no folded headers, no control characters, one
 * {@code Host}, and never both {@code Content-Length} and {@code Transfer-Encoding}. Anything else is rejected and
 * the connection closed, so that this server and a proxy in front of it cannot disagree about where a request ends.
 */
final class Http1Connection implements Runnable, ServerExchange, ConnectionInfo {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(Http1Connection.class);

    private static final int INITIAL_BUFFER = 8 * 1024;
    /** Bodies up to this size are copied behind the head and sent in the same write. */
    private static final int INLINE_BODY_MAX = 32 * 1024;
    /** A declared body is never allocated in one piece beyond this before its bytes arrive. */
    private static final int PREALLOCATION_CAP = 64 * 1024;
    /** An unread request body up to this size is discarded to keep the connection; a larger one closes it. */
    private static final long DRAIN_LIMIT = 64 * 1024;
    private static final int MAX_CHUNK_LINE = 256;
    private static final int MAX_TRAILER_BYTES = 8 * 1024;
    private static final ByteBuffer EMPTY = ByteBuffer.allocate(0);

    private static final String CONTENT_LENGTH = HeaderName.CONTENT_LENGTH.name();
    private static final String TRANSFER_ENCODING = HeaderName.TRANSFER_ENCODING.name();
    private static final String CONNECTION = HeaderName.CONNECTION.name();
    private static final String EXPECT = HeaderName.EXPECT.name();
    private static final String HOST = HeaderName.HOST.name();

    private static final byte[] HTTP_1_1 = ascii("HTTP/1.1 ");
    private static final byte[] CRLF = ascii("\r\n");
    private static final byte[] CONTENT_LENGTH_LINE = ascii("content-length: ");
    private static final byte[] CHUNKED_LINE = ascii("transfer-encoding: chunked\r\n");
    private static final byte[] CLOSE_LINE = ascii("connection: close\r\n");
    private static final byte[] CONTINUE = ascii("HTTP/1.1 100 Continue\r\n\r\n");
    private static final byte[] LAST_CHUNK = ascii("0\r\n\r\n");
    private static final byte[][] STATUS_LINES = new byte[600][];
    private static final String[] METHODS = {"POST", "GET", "PUT", "DELETE", "HEAD", "PATCH", "OPTIONS"};
    private static final byte[][] METHOD_BYTES = new byte[METHODS.length][];

    private static final HttpHeaders.HeaderWithValueConsumer<Http1Connection> HEADER_WRITER =
            Http1Connection::putHeader;

    static {
        status(200, "OK");
        status(201, "Created");
        status(202, "Accepted");
        status(204, "No Content");
        status(301, "Moved Permanently");
        status(302, "Found");
        status(304, "Not Modified");
        status(400, "Bad Request");
        status(401, "Unauthorized");
        status(403, "Forbidden");
        status(404, "Not Found");
        status(405, "Method Not Allowed");
        status(406, "Not Acceptable");
        status(408, "Request Timeout");
        status(409, "Conflict");
        status(413, "Content Too Large");
        status(414, "URI Too Long");
        status(415, "Unsupported Media Type");
        status(417, "Expectation Failed");
        status(429, "Too Many Requests");
        status(431, "Request Header Fields Too Large");
        status(500, "Internal Server Error");
        status(501, "Not Implemented");
        status(503, "Service Unavailable");
        status(505, "HTTP Version Not Supported");
        for (int i = 0; i < METHODS.length; i++) {
            METHOD_BYTES[i] = ascii(METHODS[i]);
        }
    }

    private static void status(int code, String reason) {
        STATUS_LINES[code] = ascii("HTTP/1.1 " + code + " " + reason + "\r\n");
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private final HttpServer server;
    private final Socket socket;
    private InputStream socketIn;
    private OutputStream socketOut;

    // What the connection thread is waiting on the socket for, and since which tick of the server's clock, packed
    // into one word: (tick << 2) | state. Reads and writes carry no socket timeout, because a timed read arms and
    // cancels a timer for every request. Instead the connection publishes this record before it waits, and the
    // server's sweeper closes connections whose wait is too old.
    //
    // The sweeper may only time out the wait it looked at. It claims the record with a compare-and-set to
    // TIMED_OUT before closing the socket; the connection thread ends every wait with a compare-and-set back to
    // BUSY, and if that fails the wait was claimed and the connection stops. A connection that has moved on to
    // handling a request, or to another wait, is therefore never closed for an old one.
    private static final int BUSY = 0;
    private static final int IDLE = 1;
    private static final int READING = 2;
    private static final int WRITING = 3;
    private static final long TIMED_OUT = -1L;
    private static final VarHandle WAIT;

    static {
        try {
            WAIT = MethodHandles.lookup().findVarHandle(Http1Connection.class, "wait", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @SuppressWarnings("unused")
    private long wait = BUSY;
    /**
     * Set by the connection thread when it finds that one of its waits was claimed. From then on it starts no
     * other wait, so the claimed record is never overwritten and nothing more is read or written.
     */
    private boolean timedOut;
    private boolean outputShutdown;

    private byte[] in = new byte[INITIAL_BUFFER];
    private int pos;
    private int limit;
    private byte[] out = new byte[INITIAL_BUFFER];
    private int outPos;

    // The request being handled.
    private final Http1Headers headers = new Http1Headers();
    private String method;
    private String path;
    private String rawQuery;
    private HttpVersion version;
    private long contentLength;
    private boolean chunked;
    private boolean keepAlive;
    private boolean expectContinue;
    private boolean headRequest;
    private boolean committed;
    private boolean terminated;
    private boolean writeFailed;

    // Body reading. The body starts in the input buffer after the head and continues on the socket.
    private boolean bodyTaken;
    private boolean bodyDone;
    private long bodyRemaining;
    private long chunkRemaining;
    private byte[] bodyBuf;
    private int bodyPos;
    private int bodyLimit;
    private byte[] aux;
    private int drainSince = -1;

    // The last response head rendered from immutable headers, so a protocol's constant headers are encoded once.
    private HttpHeaders cachedHeaders;
    private byte[] cachedHeaderBytes;

    Http1Connection(HttpServer server, Socket socket) {
        this.server = server;
        this.socket = socket;
    }

    @Override
    public void run() {
        try {
            socketIn = socket.getInputStream();
            socketOut = socket.getOutputStream();
            while (readHead()) {
                try {
                    server.handler.handle(this);
                } catch (Throwable t) {
                    LOGGER.error("Request handling failed", t);
                    keepAlive = false;
                }
                if (!committed) {
                    keepAlive = false;
                    writeSimple(500);
                }
                // The pipeline terminates the exchange itself; this covers a handler that did not.
                if (!terminated) {
                    terminate(false);
                }
                if (!keepAlive || server.draining) {
                    break;
                }
            }
        } catch (IOException | UncheckedIOException e) {
            LOGGER.debug("Connection closed", e);
        } catch (Throwable t) {
            LOGGER.error("Connection failed", t);
        } finally {
            lingerBeforeClose();
            HttpServer.closeQuietly(socket);
            server.connectionClosed(this);
        }
    }

    /** Closes the connection if it is waiting for a request, for shutdown. */
    void closeIfIdle() {
        long record = (long) WAIT.getOpaque(this);
        if ((record & 3) == IDLE && WAIT.compareAndSet(this, record, TIMED_OUT)) {
            HttpServer.closeQuietly(socket);
        }
    }

    /** Called by the sweeper once per tick. Closing the socket fails the wait the connection thread is in. */
    void sweep(int tick, int idleTicks, int readTicks) {
        long record = (long) WAIT.getOpaque(this);
        if (record == BUSY || record == TIMED_OUT) {
            return;
        }
        int waited = tick - (int) (record >> 2);
        if (waited > ((record & 3) == IDLE ? idleTicks : readTicks) && WAIT.compareAndSet(this, record, TIMED_OUT)) {
            HttpServer.closeQuietly(socket);
        }
    }

    /**
     * Reads from the socket, publishing what the read is waiting for so the sweeper can time it out.
     *
     * @param since the tick the wait is measured from. A request head is measured from its first byte, so a client
     *        that trickles bytes cannot keep it open; other reads are measured from when they start.
     */
    private int read(byte[] buffer, int offset, int length, int state, int since) throws IOException {
        if (timedOut) {
            throw new IOException("Connection timed out");
        }
        long record = ((long) since << 2) | state;
        WAIT.setOpaque(this, record);
        int n;
        try {
            n = socketIn.read(buffer, offset, length);
        } catch (IOException e) {
            endWait(record);
            throw e;
        }
        if (!endWait(record)) {
            throw new IOException("Timed out waiting to read");
        }
        return n;
    }

    /** Writes to the socket. A peer that stops reading is timed out by the sweeper like a stalled read. */
    private void write(byte[] buffer, int offset, int length) throws IOException {
        if (timedOut) {
            writeFailed = true;
            throw new IOException("Connection timed out");
        }
        long record = ((long) server.tick << 2) | WRITING;
        WAIT.setOpaque(this, record);
        try {
            socketOut.write(buffer, offset, length);
        } catch (IOException e) {
            endWait(record);
            writeFailed = true;
            throw e;
        }
        if (!endWait(record)) {
            writeFailed = true;
            throw new IOException("Timed out waiting to write");
        }
    }

    /**
     * Ends a wait.
     *
     * @return false if the sweeper claimed it. The record then stays TIMED_OUT for good.
     */
    private boolean endWait(long record) {
        if (WAIT.compareAndSet(this, record, (long) BUSY)) {
            return true;
        }
        timedOut = true;
        keepAlive = false;
        return false;
    }

    void forceClose() {
        HttpServer.closeQuietly(socket);
    }

    // ---------------------------------------------------------------- request head

    /**
     * Reads and parses the next request head.
     *
     * @return false if the connection should close: the peer closed it, it timed out, or the request was rejected.
     */
    private boolean readHead() throws IOException {
        if (pos == limit) {
            pos = 0;
            limit = 0;
        }
        // Tolerate empty lines before the request line.
        int scan = pos;
        int headEnd;
        // The tick at which this head's first byte was seen; sampled only if the head needs another read.
        int headSince = -1;
        while (true) {
            while (limit - pos >= 2 && in[pos] == '\r' && in[pos + 1] == '\n') {
                pos += 2;
                scan = pos;
            }
            headEnd = findHeadEnd(scan);
            if (headEnd >= 0) {
                break;
            }
            scan = Math.max(pos, limit - 3);
            int buffered = limit - pos;
            if (buffered >= server.maxHeaderBytes) {
                return reject(tooLarge(pos));
            }
            if (limit == in.length) {
                if (pos > 0) {
                    System.arraycopy(in, pos, in, 0, buffered);
                    scan -= pos;
                    pos = 0;
                    limit = buffered;
                } else {
                    in = Arrays.copyOf(in, Math.min(in.length * 2, server.maxHeaderBytes + 4));
                }
            }
            int n;
            if (buffered == 0 && headSince < 0) {
                // Between requests: this is the idle wait. The head's clock starts when its first byte arrives.
                n = read(in, limit, in.length - limit, IDLE, server.tick);
                headSince = server.tick;
            } else {
                if (headSince < 0) {
                    headSince = server.tick;
                }
                n = read(in, limit, in.length - limit, READING, headSince);
            }
            if (n < 0) {
                return false;
            }
            limit += n;
        }
        int headStart = pos;
        pos = headEnd;
        if (headEnd - headStart > server.maxHeaderBytes) {
            return reject(tooLarge(headStart));
        }
        return parseHead(headStart, headEnd);
    }

    /** 414 if the request line alone is over the limit, 431 if the headers took it over. */
    private int tooLarge(int headStart) {
        int end = Math.min(limit, headStart + server.maxHeaderBytes);
        return indexOf((byte) '\n', headStart, end) < 0 ? 414 : 431;
    }

    /** @return the index just past the blank line that ends the head, or -1 if it has not arrived. */
    private int findHeadEnd(int from) {
        byte[] b = in;
        for (int i = from, end = limit - 3; i < end; i++) {
            if (b[i] == '\r' && b[i + 1] == '\n' && b[i + 2] == '\r' && b[i + 3] == '\n') {
                return i + 4;
            }
        }
        return -1;
    }

    private int indexOf(byte value, int from, int to) {
        byte[] b = in;
        for (int i = from; i < to; i++) {
            if (b[i] == value) {
                return i;
            }
        }
        return -1;
    }

    private boolean parseHead(int start, int end) throws IOException {
        byte[] b = in;
        headers.reset(b);
        committed = false;
        terminated = false;
        writeFailed = false;
        bodyTaken = false;
        bodyDone = false;
        chunked = false;
        expectContinue = false;
        contentLength = -1;
        chunkRemaining = 0;

        // Request line: METHOD SP target SP HTTP/1.x CRLF
        int lineEnd = lineEnd(start, end);
        if (lineEnd < 0) {
            return reject(400);
        }
        int sp1 = indexOf((byte) ' ', start, lineEnd);
        if (sp1 <= start) {
            return reject(400);
        }
        int sp2 = indexOf((byte) ' ', sp1 + 1, lineEnd);
        if (sp2 < 0 || sp2 == sp1 + 1 || lineEnd - sp2 - 1 != 8) {
            return reject(400);
        }
        if (!parseMethod(start, sp1) || !parseTarget(sp1 + 1, sp2)) {
            return reject(400);
        }
        int v = sp2 + 1;
        if (b[v] != 'H' || b[v + 1] != 'T' || b[v + 2] != 'T' || b[v + 3] != 'P' || b[v + 4] != '/') {
            return reject(400);
        }
        if (b[v + 5] != '1' || b[v + 6] != '.') {
            return reject(505);
        }
        if (b[v + 7] == '1') {
            version = HttpVersion.HTTP_1_1;
            keepAlive = true;
        } else if (b[v + 7] == '0') {
            version = HttpVersion.HTTP_1_0;
            keepAlive = false;
        } else {
            return reject(505);
        }

        // Header lines up to the blank line.
        int hosts = 0;
        boolean hasLength = false;
        int line = lineEnd + 2;
        while (line < end - 2) {
            int le = lineEnd(line, end);
            if (le < 0) {
                return reject(400);
            }
            int colon = line;
            while (colon < le && Http1Syntax.isTokenChar(b[colon])) {
                colon++;
            }
            // Rejects an empty name, whitespace before the colon and folded lines.
            if (colon == line || colon == le || b[colon] != ':') {
                return reject(400);
            }
            int vs = colon + 1;
            int ve = le;
            while (vs < ve && (b[vs] == ' ' || b[vs] == '\t')) {
                vs++;
            }
            while (ve > vs && (b[ve - 1] == ' ' || b[ve - 1] == '\t')) {
                ve--;
            }
            for (int i = vs; i < ve; i++) {
                int c = b[i] & 0xFF;
                if ((c < 0x20 && c != '\t') || c == 0x7F) {
                    return reject(400);
                }
            }
            // Canonical names of well-known headers are constants, so these equals calls hit on identity.
            String name = HeaderName.canonicalize(b, line, colon - line);
            headers.add(name, vs, ve);

            if (name.equals(CONTENT_LENGTH)) {
                long length = parseLength(vs, ve);
                if (length < 0 || (hasLength && length != contentLength)) {
                    return reject(400);
                }
                hasLength = true;
                contentLength = length;
            } else if (name.equals(TRANSFER_ENCODING)) {
                if (!Http1Syntax.equalsIgnoreCase(b, vs, ve, "chunked") || chunked) {
                    return reject(501);
                }
                chunked = true;
            } else if (name.equals(CONNECTION)) {
                if (Http1Syntax.containsToken(b, vs, ve, "close")) {
                    keepAlive = false;
                } else if (version == HttpVersion.HTTP_1_0 && Http1Syntax.containsToken(b, vs, ve, "keep-alive")) {
                    keepAlive = true;
                }
            } else if (name.equals(EXPECT)) {
                if (!Http1Syntax.equalsIgnoreCase(b, vs, ve, "100-continue")) {
                    return reject(417);
                }
                expectContinue = version == HttpVersion.HTTP_1_1;
            } else if (name.equals(HOST)) {
                hosts++;
            }
            line = le + 2;
        }
        if (hosts > 1 || (hosts == 0 && version == HttpVersion.HTTP_1_1)) {
            return reject(400);
        }
        if (chunked) {
            // A request with both is a smuggling vector: never guess which one a proxy honoured.
            if (hasLength || version == HttpVersion.HTTP_1_0) {
                return reject(400);
            }
            contentLength = -1;
        } else if (!hasLength) {
            contentLength = 0;
        }
        bodyRemaining = chunked ? -1 : contentLength;
        if (contentLength == 0) {
            bodyDone = true;
            expectContinue = false;
        }
        bodyBuf = in;
        bodyPos = pos;
        bodyLimit = limit;
        return true;
    }

    /**
     * @return the index of the CR that ends the line starting at {@code from}, or -1 if the line contains a bare CR
     *         or LF.
     */
    private int lineEnd(int from, int end) {
        byte[] b = in;
        for (int i = from; i < end - 1; i++) {
            byte c = b[i];
            if (c == '\r') {
                return b[i + 1] == '\n' ? i : -1;
            }
            if (c == '\n') {
                return -1;
            }
        }
        return -1;
    }

    private boolean parseMethod(int start, int end) {
        byte[] b = in;
        int length = end - start;
        outer: for (int m = 0; m < METHOD_BYTES.length; m++) {
            byte[] candidate = METHOD_BYTES[m];
            if (candidate.length != length) {
                continue;
            }
            for (int i = 0; i < length; i++) {
                if (b[start + i] != candidate[i]) {
                    continue outer;
                }
            }
            method = METHODS[m];
            headRequest = m == 4;
            return true;
        }
        for (int i = start; i < end; i++) {
            if (!Http1Syntax.isTokenChar(b[i])) {
                return false;
            }
        }
        method = new String(b, start, length, StandardCharsets.US_ASCII);
        headRequest = false;
        return true;
    }

    private boolean parseTarget(int start, int end) {
        byte[] b = in;
        // The whole target is validated before any of it is dropped: no controls, spaces, non-ASCII or fragment.
        for (int i = start; i < end; i++) {
            int c = b[i] & 0xFF;
            if (c <= 0x20 || c >= 0x7F || c == '#') {
                return false;
            }
        }
        if (b[start] != '/') {
            if (end - start == 1 && b[start] == '*') {
                path = "*";
                rawQuery = null;
                return true;
            }
            // absolute-form: "http://" or "https://", a non-empty authority, then an optional path and query.
            int authority;
            if (end - start > 7 && Http1Syntax.equalsIgnoreCase(b, start, start + 7, "http://")) {
                authority = start + 7;
            } else if (end - start > 8 && Http1Syntax.equalsIgnoreCase(b, start, start + 8, "https://")) {
                authority = start + 8;
            } else {
                return false;
            }
            int targetStart = authority;
            while (targetStart < end && b[targetStart] != '/' && b[targetStart] != '?') {
                targetStart++;
            }
            if (!Http1Syntax.isValidAuthority(b, authority, targetStart)) {
                return false;
            }
            if (targetStart == end || b[targetStart] == '?') {
                // No path: it is "/". Keep the query.
                path = "/";
                rawQuery = targetStart == end
                        ? null
                        : new String(b, targetStart + 1, end - targetStart - 1, StandardCharsets.ISO_8859_1);
                return true;
            }
            start = targetStart;
        }
        int query = -1;
        for (int i = start; i < end; i++) {
            if (b[i] == '?') {
                query = i;
                break;
            }
        }
        int pathEnd = query < 0 ? end : query;
        // A keep-alive client usually calls the same operation again: reuse the string and its cached hash.
        String previous = path;
        if (previous == null || !sameBytes(previous, start, pathEnd)) {
            path = new String(b, start, pathEnd - start, StandardCharsets.ISO_8859_1);
        }
        if (query < 0) {
            rawQuery = null;
        } else {
            String previousQuery = rawQuery;
            if (previousQuery == null || !sameBytes(previousQuery, query + 1, end)) {
                rawQuery = new String(b, query + 1, end - query - 1, StandardCharsets.ISO_8859_1);
            }
        }
        return true;
    }

    private boolean sameBytes(String value, int start, int end) {
        int length = end - start;
        if (value.length() != length) {
            return false;
        }
        byte[] b = in;
        for (int i = 0; i < length; i++) {
            if (value.charAt(i) != b[start + i]) {
                return false;
            }
        }
        return true;
    }

    private long parseLength(int start, int end) {
        int length = end - start;
        if (length == 0 || length > 18) {
            return -1;
        }
        long value = 0;
        byte[] b = in;
        for (int i = start; i < end; i++) {
            int digit = b[i] - '0';
            if (digit < 0 || digit > 9) {
                return -1;
            }
            value = value * 10 + digit;
        }
        return value;
    }

    /** Answers a request the engine will not pass on, and closes the connection. Always returns false. */
    private boolean reject(int status) {
        writeSimple(status);
        return false;
    }

    private void writeSimple(int status) {
        try {
            outPos = 0;
            putStatusLine(status);
            put(CONTENT_LENGTH_LINE);
            put((byte) '0');
            put(CRLF);
            put(CLOSE_LINE);
            put(CRLF);
            write(out, 0, outPos);
            committed = true;
        } catch (IOException e) {
            LOGGER.debug("Could not write a {} response", status, e);
        }
    }

    // ---------------------------------------------------------------- ServerExchange: request

    @Override
    public String method() {
        return method;
    }

    @Override
    public String path() {
        return path;
    }

    @Override
    public String rawQuery() {
        return rawQuery;
    }

    @Override
    public HttpHeaders headers() {
        return headers;
    }

    @Override
    public HttpVersion version() {
        return version;
    }

    @Override
    public ConnectionInfo connection() {
        return this;
    }

    @Override
    public SocketAddress remoteAddress() {
        return socket.getRemoteSocketAddress();
    }

    @Override
    public SocketAddress localAddress() {
        return socket.getLocalSocketAddress();
    }

    @Override
    public long contentLength() {
        return contentLength;
    }

    @Override
    public ByteBuffer readBody(long maxBytes) {
        takeBody();
        if (bodyDone) {
            return EMPTY;
        }
        try {
            return chunked ? readChunkedBody(maxBytes) : readFixedBody(maxBytes);
        } catch (MalformedBodyException e) {
            keepAlive = false;
            throw new ServerHttpException(400, "Malformed request body");
        } catch (IOException e) {
            keepAlive = false;
            throw new UncheckedIOException(e);
        }
    }

    /** The request body's framing is invalid: the client's error, and the end of the connection. */
    private static final class MalformedBodyException extends IOException {
        MalformedBodyException(String message) {
            super(message);
        }
    }

    private void takeBody() {
        if (bodyTaken) {
            throw new IllegalStateException("The request body was already taken");
        }
        bodyTaken = true;
        if (expectContinue) {
            expectContinue = false;
            try {
                write(CONTINUE, 0, CONTINUE.length);
            } catch (IOException e) {
                keepAlive = false;
                throw new UncheckedIOException(e);
            }
        }
    }

    private ByteBuffer readFixedBody(long maxBytes) throws IOException {
        if (contentLength > maxBytes) {
            // The limit is checked before anything is read. The unread body is dealt with when the exchange ends.
            throw new ServerHttpException(413, "Request body too large");
        }
        int length = (int) contentLength;
        // The array belongs to the request. A large declared length is not trusted until the bytes arrive.
        byte[] body = new byte[Math.min(length, PREALLOCATION_CAP)];
        int buffered = Math.min(bodyLimit - bodyPos, length);
        if (buffered > body.length) {
            body = new byte[length];
        }
        System.arraycopy(bodyBuf, bodyPos, body, 0, buffered);
        bodyPos += buffered;
        int filled = buffered;
        if (filled < length) {
            while (filled < length) {
                if (filled == body.length) {
                    body = Arrays.copyOf(body, (int) Math.min(length, body.length * 2L));
                }
                int n = read(body, filled, body.length - filled, READING, bodySince());
                if (n < 0) {
                    throw new EOFException("Connection closed before the request body was complete");
                }
                filled += n;
            }
        }
        bodyRemaining = 0;
        bodyDone = true;
        return ByteBuffer.wrap(body);
    }

    private ByteBuffer readChunkedBody(long maxBytes) throws IOException {
        byte[] body = new byte[1024];
        int filled = 0;
        while (true) {
            if (filled == body.length) {
                body = Arrays.copyOf(body, body.length * 2);
            }
            int n = readBodyBytes(body, filled, body.length - filled);
            if (n < 0) {
                break;
            }
            filled += n;
            if (filled > maxBytes) {
                throw new ServerHttpException(413, "Request body too large");
            }
        }
        return ByteBuffer.wrap(body, 0, filled);
    }

    @Override
    public InputStream bodyStream() {
        takeBody();
        return new BodyStream();
    }

    /**
     * Reads decoded body bytes.
     *
     * @return the number read, at least 1, or -1 at the end of the body
     */
    private int readBodyBytes(byte[] dst, int off, int len) throws IOException {
        if (bodyDone) {
            return -1;
        }
        if (len == 0) {
            return 0;
        }
        if (!chunked) {
            int want = (int) Math.min(len, bodyRemaining);
            int buffered = bodyLimit - bodyPos;
            int n;
            if (buffered > 0) {
                n = Math.min(want, buffered);
                System.arraycopy(bodyBuf, bodyPos, dst, off, n);
                bodyPos += n;
            } else {
                n = read(dst, off, want, READING, bodySince());
                if (n < 0) {
                    throw new EOFException("Connection closed before the request body was complete");
                }
            }
            bodyRemaining -= n;
            if (bodyRemaining == 0) {
                bodyDone = true;
            }
            return n;
        }
        if (chunkRemaining == 0) {
            chunkRemaining = readChunkSize();
            if (chunkRemaining == 0) {
                skipTrailers();
                bodyDone = true;
                return -1;
            }
        }
        int want = (int) Math.min(len, chunkRemaining);
        if (bodyPos == bodyLimit) {
            fillBody();
        }
        int n = Math.min(want, bodyLimit - bodyPos);
        System.arraycopy(bodyBuf, bodyPos, dst, off, n);
        bodyPos += n;
        chunkRemaining -= n;
        if (chunkRemaining == 0 && (bodyByte() != '\r' || bodyByte() != '\n')) {
            throw new MalformedBodyException("Malformed chunk");
        }
        return n;
    }

    /** Reads "chunk-size [ chunk-ext ] CRLF". Anything else after the size is a framing error. */
    private long readChunkSize() throws IOException {
        long size = 0;
        int digits = 0;
        int c;
        while (true) {
            c = bodyByte();
            int digit = Http1Syntax.hexDigit(c);
            if (digit < 0) {
                break;
            }
            if (++digits > 15) {
                throw new MalformedBodyException("Chunk too large");
            }
            size = (size << 4) | digit;
        }
        if (digits == 0) {
            throw new MalformedBodyException("Malformed chunk size");
        }
        // chunk-ext = *( ";" name [ "=" ( token / quoted-string ) ] ), skipped but checked. Every byte of the
        // line counts against a small budget as it is read, so a peer cannot keep a request open by trickling
        // an endless extension.
        int consumed = 0;
        while (c == ';') {
            int nameLength = 0;
            while (Http1Syntax.isTokenChar(c = chunkLineByte(++consumed))) {
                nameLength++;
            }
            if (nameLength == 0) {
                throw new MalformedBodyException("Malformed chunk extension");
            }
            if (c == '=') {
                c = chunkLineByte(++consumed);
                if (c == '"') {
                    while ((c = chunkLineByte(++consumed)) != '"') {
                        if (c == '\\') {
                            c = chunkLineByte(++consumed);
                        }
                        if (c < 0x20 && c != '\t' || c == 0x7F) {
                            throw new MalformedBodyException("Malformed chunk extension");
                        }
                    }
                    c = chunkLineByte(++consumed);
                } else {
                    int valueLength = 0;
                    while (Http1Syntax.isTokenChar(c)) {
                        valueLength++;
                        c = chunkLineByte(++consumed);
                    }
                    if (valueLength == 0) {
                        throw new MalformedBodyException("Malformed chunk extension");
                    }
                }
            }
        }
        if (c != '\r' || bodyByte() != '\n') {
            throw new MalformedBodyException("Malformed chunk size");
        }
        return size;
    }

    /** Reads one byte of a chunk-size line's extensions, failing once the line is over its budget. */
    private int chunkLineByte(int consumed) throws IOException {
        if (consumed > MAX_CHUNK_LINE) {
            throw new MalformedBodyException("Chunk extensions too long");
        }
        return bodyByte();
    }

    /** Reads and discards the trailer section. Each line must be a well-formed field line. */
    private void skipTrailers() throws IOException {
        // Every byte of the section counts against the budget, including colons and line ends.
        int total = 0;
        while (true) {
            int c = bodyByte();
            total++;
            if (c == '\r') {
                // The blank line that ends the section counts too.
                if (bodyByte() != '\n' || ++total > MAX_TRAILER_BYTES) {
                    throw new MalformedBodyException("Malformed trailers");
                }
                return;
            }
            // field-name ":" field-value CRLF
            int nameLength = 0;
            while (c != ':') {
                if (!Http1Syntax.isTokenChar(c) || ++total > MAX_TRAILER_BYTES) {
                    throw new MalformedBodyException("Malformed trailers");
                }
                nameLength++;
                c = bodyByte();
            }
            if (nameLength == 0) {
                throw new MalformedBodyException("Malformed trailers");
            }
            while ((c = bodyByte()) != '\r') {
                if (c < 0x20 && c != '\t' || c == 0x7F || ++total > MAX_TRAILER_BYTES) {
                    throw new MalformedBodyException("Malformed trailers");
                }
            }
            total += 2;
            if (bodyByte() != '\n' || total > MAX_TRAILER_BYTES) {
                throw new MalformedBodyException("Malformed trailers");
            }
        }
    }

    /** Body reads are timed one by one, except while discarding a body, which has one deadline for all of it. */
    private int bodySince() {
        return drainSince >= 0 ? drainSince : server.tick;
    }

    private int bodyByte() throws IOException {
        if (bodyPos == bodyLimit) {
            fillBody();
        }
        return bodyBuf[bodyPos++] & 0xFF;
    }

    /**
     * Refills the body reader. It never refills the input buffer, which still holds the head the request's headers
     * are a view of.
     */
    private void fillBody() throws IOException {
        if (aux == null) {
            aux = new byte[4096];
        }
        int n = read(aux, 0, aux.length, READING, bodySince());
        if (n < 0) {
            throw new EOFException("Connection closed before the request body was complete");
        }
        bodyBuf = aux;
        bodyPos = 0;
        bodyLimit = n;
    }

    /**
     * Ends the request: discards what is left of its body and hands any bytes of the next request back to the input
     * buffer.
     *
     * @return false if the connection cannot be reused
     */
    private boolean finishBody() {
        drainSince = server.tick;
        try {
            if (!bodyDone) {
                if (expectContinue) {
                    // The client is still waiting for 100 Continue and may never send the body.
                    return false;
                }
                if (!chunked && bodyRemaining > DRAIN_LIMIT) {
                    return false;
                }
                byte[] scratch = aux != null && bodyBuf != aux ? aux : new byte[4096];
                long drained = 0;
                while (true) {
                    int n = readBodyBytes(scratch, 0, scratch.length);
                    if (n < 0) {
                        break;
                    }
                    drained += n;
                    if (drained > DRAIN_LIMIT) {
                        return false;
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("Could not discard the request body", e);
            return false;
        } finally {
            drainSince = -1;
        }
        if (bodyBuf == in) {
            pos = bodyPos;
            limit = bodyLimit;
        } else {
            int leftover = bodyLimit - bodyPos;
            if (leftover > in.length) {
                in = new byte[leftover];
            }
            System.arraycopy(bodyBuf, bodyPos, in, 0, leftover);
            pos = 0;
            limit = leftover;
        }
        return true;
    }

    private final class BodyStream extends InputStream {
        private final byte[] one = new byte[1];

        @Override
        public int read() throws IOException {
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            try {
                return readBodyBytes(b, off, len);
            } catch (IOException e) {
                keepAlive = false;
                throw e;
            }
        }
    }

    // ---------------------------------------------------------------- ServerExchange: response

    @Override
    public boolean isCommitted() {
        return committed;
    }

    @Override
    public boolean terminate(boolean awaitTransmission) {
        if (!terminated) {
            terminated = true;
            // Writes are synchronous, so the response is already out or has failed. What is left is the request
            // body. If the connection is to be reused, the rest of it is discarded, within a bound. If it is not,
            // nothing is read: the response is finished by closing the output side now, so that whoever is told
            // the request is complete, and whoever is waiting for its permit, does not wait on the peer.
            if (keepAlive && !server.draining && !finishBody()) {
                keepAlive = false;
            }
            if (!keepAlive || server.draining) {
                keepAlive = false;
                shutdownOutput();
            }
        }
        return committed && !writeFailed;
    }

    /**
     * Before closing a connection that still has request bytes arriving, reads and discards a bounded amount for
     * a bounded time. Closing with unread data makes the kernel send a reset, which can destroy a response the
     * peer has not read yet. The response and the request's permit are already done with by now.
     */
    private void lingerBeforeClose() {
        if (bodyDone || writeFailed || timedOut || !committed || socket.isClosed()) {
            return;
        }
        // The peer gets the response and the end of the stream at once; only the socket lingers.
        shutdownOutput();
        try {
            byte[] scratch = new byte[4096];
            // At most about two ticks, whatever the read timeout is.
            int since = server.tick - Math.max(0, server.readTicks - 2);
            long discarded = 0;
            while (discarded < DRAIN_LIMIT) {
                int n = read(scratch, 0, scratch.length, READING, since);
                if (n < 0) {
                    return;
                }
                discarded += n;
            }
        } catch (IOException e) {
            // The peer went away or the deadline passed: close.
        }
    }

    /** Ends the response stream. Done at most once: a second shutdown of the same socket is an error. */
    private void shutdownOutput() {
        if (outputShutdown || writeFailed || timedOut) {
            return;
        }
        outputShutdown = true;
        try {
            socket.shutdownOutput();
        } catch (IOException e) {
            LOGGER.debug("Could not close the output side", e);
        }
    }

    @Override
    public void respond(int status, HttpHeaders responseHeaders, ByteBuffer body) {
        if (committed) {
            throw new IllegalStateException("Response already committed");
        }
        boolean hasBody = !headRequest && status != 204 && status != 304;
        int length = body == null ? 0 : body.remaining();
        outPos = 0;
        putHead(status, responseHeaders, status == 204 || status == 304 ? -1 : length, false);
        committed = true;
        try {
            if (!hasBody || length == 0) {
                write(out, 0, outPos);
            } else if (length <= INLINE_BODY_MAX) {
                ensure(length);
                body.get(body.position(), out, outPos, length);
                write(out, 0, outPos + length);
            } else {
                write(out, 0, outPos);
                if (body.hasArray()) {
                    write(body.array(), body.arrayOffset() + body.position(), length);
                } else {
                    var copy = body.duplicate();
                    byte[] chunk = new byte[INLINE_BODY_MAX];
                    while (copy.hasRemaining()) {
                        int n = Math.min(chunk.length, copy.remaining());
                        copy.get(chunk, 0, n);
                        write(chunk, 0, n);
                    }
                }
            }
        } catch (IOException e) {
            keepAlive = false;
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void respond(int status, HttpHeaders responseHeaders, DataStream body) {
        if (committed) {
            throw new IllegalStateException("Response already committed");
        }
        long length = body.contentLength();
        boolean hasBody = !headRequest && status != 204 && status != 304;
        boolean useChunks = length < 0 && version == HttpVersion.HTTP_1_1 && hasBody;
        if (length < 0 && !useChunks) {
            // HTTP/1.0 has no chunking: the end of the connection ends the body.
            keepAlive = false;
        }
        outPos = 0;
        putHead(status, responseHeaders, length, useChunks);
        committed = true;
        try (InputStream stream = body.asInputStream()) {
            write(out, 0, outPos);
            if (!hasBody) {
                return;
            }
            // Room for the chunk size line in front of the data and the CRLF behind it.
            byte[] buffer = new byte[16 * 1024];
            int dataStart = 10;
            long written = 0;
            while (true) {
                int n = stream.read(buffer, dataStart, buffer.length - dataStart - 2);
                if (n < 0) {
                    break;
                }
                if (n == 0) {
                    continue;
                }
                written += n;
                if (length >= 0 && written > length) {
                    // Never send a byte past the declared length: the peer would read it as the next response.
                    throw new IOException("Response body is longer than its declared " + length + " bytes");
                }
                if (useChunks) {
                    int start = dataStart - 2;
                    buffer[start] = '\r';
                    buffer[start + 1] = '\n';
                    int size = n;
                    do {
                        int digit = size & 0xF;
                        buffer[--start] = (byte) (digit < 10 ? '0' + digit : 'a' + digit - 10);
                        size >>>= 4;
                    } while (size != 0);
                    buffer[dataStart + n] = '\r';
                    buffer[dataStart + n + 1] = '\n';
                    write(buffer, start, dataStart - start + n + 2);
                } else {
                    write(buffer, dataStart, n);
                }
            }
            if (useChunks) {
                write(LAST_CHUNK, 0, LAST_CHUNK.length);
            } else if (length >= 0 && written != length) {
                throw new IOException("Response body was " + written + " bytes, declared " + length);
            }
        } catch (IOException e) {
            // The response's framing is broken or unknown: the connection cannot carry another one.
            keepAlive = false;
            writeFailed = true;
            throw new UncheckedIOException(e);
        } catch (RuntimeException e) {
            keepAlive = false;
            writeFailed = true;
            throw e;
        }
    }

    /**
     * Renders the response head into the output buffer.
     *
     * @param length the content length, or -1 to send none
     */
    private void putHead(int status, HttpHeaders responseHeaders, long length, boolean useChunks) {
        putStatusLine(status);
        if (responseHeaders == cachedHeaders) {
            put(cachedHeaderBytes);
        } else {
            int start = outPos;
            responseHeaders.forEachEntry(this, HEADER_WRITER);
            if (!(responseHeaders instanceof ModifiableHttpHeaders)) {
                cachedHeaders = responseHeaders;
                cachedHeaderBytes = Arrays.copyOfRange(out, start, outPos);
            }
        }
        if (useChunks) {
            put(CHUNKED_LINE);
        } else if (length >= 0) {
            put(CONTENT_LENGTH_LINE);
            putLong(length);
            put(CRLF);
        }
        if (!keepAlive || server.draining) {
            keepAlive = false;
            put(CLOSE_LINE);
        }
        put(CRLF);
    }

    private void putStatusLine(int status) {
        byte[] line = status >= 0 && status < STATUS_LINES.length ? STATUS_LINES[status] : null;
        if (line != null) {
            put(line);
        } else {
            put(HTTP_1_1);
            putLong(status);
            put((byte) ' ');
            put(CRLF);
        }
    }

    private void putHeader(String name, String value) {
        // Framing is the engine's: it knows the body's length and whether the connection stays open.
        int length = name.length();
        if ((length == 14 && name.equalsIgnoreCase(CONTENT_LENGTH))
                || (length == 17 && name.equalsIgnoreCase(TRANSFER_ENCODING))
                || (length == 10 && name.equalsIgnoreCase(CONNECTION))) {
            return;
        }
        ensure(length + value.length() + 4);
        byte[] o = out;
        int p = outPos;
        for (int i = 0; i < length; i++) {
            char c = name.charAt(i);
            o[p++] = c < 256 && Http1Syntax.isTokenChar(c) ? (byte) c : (byte) '-';
        }
        o[p++] = ':';
        o[p++] = ' ';
        for (int i = 0, n = value.length(); i < n; i++) {
            char c = value.charAt(i);
            // A header value can never end a line: that would let a value inject headers or a second response.
            o[p++] = c == '\r' || c == '\n' || c == 0 ? (byte) ' ' : c > 255 ? (byte) '?' : (byte) c;
        }
        o[p++] = '\r';
        o[p++] = '\n';
        outPos = p;
    }

    private void ensure(int extra) {
        int needed = outPos + extra;
        if (needed > out.length) {
            out = Arrays.copyOf(out, Math.max(needed, out.length * 2));
        }
    }

    private void put(byte[] bytes) {
        ensure(bytes.length);
        System.arraycopy(bytes, 0, out, outPos, bytes.length);
        outPos += bytes.length;
    }

    private void put(byte value) {
        ensure(1);
        out[outPos++] = value;
    }

    private void putLong(long value) {
        ensure(20);
        if (value == 0) {
            out[outPos++] = '0';
            return;
        }
        int digits = 0;
        for (long v = value; v != 0; v /= 10) {
            digits++;
        }
        int p = outPos + digits;
        outPos = p;
        for (long v = value; v != 0; v /= 10) {
            out[--p] = (byte) ('0' + v % 10);
        }
    }
}
