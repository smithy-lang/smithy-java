/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.locks.Condition;
import javax.net.ssl.SSLSession;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.http.api.ModifiableHttpHeaders;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.server.ConnectionInfo;
import software.amazon.smithy.java.server.core.ServerExchange;
import software.amazon.smithy.java.server.core.ServerHttpException;

/**
 * One HTTP/2 stream: a request and its response, running on its own virtual thread.
 *
 * <p>Fields marked as guarded are read and written under the connection's lock. The connection's reader queues
 * request data here and signals; this stream's thread takes it, and returns flow-control window to the peer as it
 * does, so a stream holds at most its window of unread data.
 */
final class Http2Stream implements ServerExchange, ConnectionInfo, Runnable {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(Http2Stream.class);
    private static final ByteBuffer EMPTY = ByteBuffer.allocate(0);
    private static final byte[] NO_BYTES = new byte[0];
    private static final int PREALLOCATION_CAP = 64 * 1024;

    private final Http2Connection connection;
    final int id;
    private final String method;
    private final String path;
    private final String rawQuery;
    private final HttpHeaders headers;
    /** The request's content-length, or -1 if it has none. */
    final long declaredLength;

    // Guarded by the connection's lock.
    final Condition changed;
    final ArrayDeque<byte[]> chunks = new ArrayDeque<>(4);
    private int chunkOffset;
    long received;
    boolean remoteClosed;
    boolean peerReset;
    boolean resetSent;
    IOException failure;
    int receiveWindow = Http2Connection.STREAM_WINDOW;
    private int unacknowledged;
    long sendWindow;

    /** The tick at which this stream's thread began to wait for the peer, or 0. Read by the sweeper. */
    volatile int waitingSince;
    private volatile boolean committed;
    private boolean responseEnded;
    private boolean bodyTaken;
    private boolean done;

    private Http2Stream(
            Http2Connection connection,
            int id,
            String method,
            String path,
            String rawQuery,
            HttpHeaders headers,
            long declaredLength,
            boolean endStream
    ) {
        this.connection = connection;
        this.id = id;
        this.method = method;
        this.path = path;
        this.rawQuery = rawQuery;
        this.headers = headers;
        this.declaredLength = declaredLength;
        this.remoteClosed = endStream;
        this.changed = connection.lock.newCondition();
    }

    /**
     * Builds a stream from a decoded request header list.
     *
     * @return the stream, or null if the request is malformed
     */
    static Http2Stream create(Http2Connection connection, int id, List<String> fields, boolean endStream) {
        String method = null;
        String target = null;
        String scheme = null;
        String authority = null;
        boolean regular = false;
        boolean hasHost = false;
        long declared = -1;
        ModifiableHttpHeaders headers = Http2Connection.newHeaders(fields.size() / 2 + 1);
        for (int i = 0; i + 1 < fields.size(); i += 2) {
            String name = fields.get(i);
            String value = fields.get(i + 1);
            if (name.isEmpty()) {
                return null;
            }
            if (name.charAt(0) == ':') {
                // Pseudo-headers come first, each at most once, and only the request ones.
                if (regular) {
                    return null;
                }
                switch (name) {
                    case ":method" -> {
                        if (method != null) {
                            return null;
                        }
                        method = value;
                    }
                    case ":path" -> {
                        if (target != null) {
                            return null;
                        }
                        target = value;
                    }
                    case ":scheme" -> {
                        if (scheme != null) {
                            return null;
                        }
                        scheme = value;
                    }
                    case ":authority" -> {
                        if (authority != null) {
                            return null;
                        }
                        authority = value;
                    }
                    default -> {
                        return null;
                    }
                }
                continue;
            }
            regular = true;
            for (int c = 0; c < name.length(); c++) {
                char ch = name.charAt(c);
                if (ch >= 'A' && ch <= 'Z' || ch <= 0x20 || ch >= 0x7F || ch == ':') {
                    return null;
                }
            }
            switch (name) {
                // Headers that describe an HTTP/1 connection are not allowed in HTTP/2.
                case "connection", "transfer-encoding", "keep-alive", "upgrade", "proxy-connection" -> {
                    return null;
                }
                case "te" -> {
                    if (!value.equals("trailers")) {
                        return null;
                    }
                }
                case "host" -> hasHost = true;
                case "content-length" -> {
                    long length = parseLength(value);
                    if (length < 0 || (declared >= 0 && declared != length)) {
                        return null;
                    }
                    declared = length;
                }
                default -> {
                    // an ordinary header
                }
            }
            try {
                headers.addHeader(name, value);
            } catch (RuntimeException e) {
                return null;
            }
        }
        if (method == null || target == null
                || scheme == null
                || method.isEmpty()
                || target.isEmpty()
                || method.equals("CONNECT")) {
            return null;
        }
        if (authority != null && !hasHost) {
            try {
                headers.addHeader(Http2Connection.HOST, authority);
            } catch (RuntimeException e) {
                return null;
            }
        }
        // The same rules as an HTTP/1 request target in origin form.
        if (target.charAt(0) != '/' && !target.equals("*")) {
            return null;
        }
        int query = -1;
        for (int i = 0; i < target.length(); i++) {
            char c = target.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == '#') {
                return null;
            }
            if (c == '?' && query < 0) {
                query = i;
            }
        }
        if (endStream && declared > 0) {
            return null;
        }
        return new Http2Stream(
                connection,
                id,
                method,
                query < 0 ? target : target.substring(0, query),
                query < 0 ? null : target.substring(query + 1),
                headers,
                declared,
                endStream);
    }

    private static long parseLength(String value) {
        if (value.isEmpty() || value.length() > 18) {
            return -1;
        }
        long length = 0;
        for (int i = 0; i < value.length(); i++) {
            int digit = value.charAt(i) - '0';
            if (digit < 0 || digit > 9) {
                return -1;
            }
            length = length * 10 + digit;
        }
        return length;
    }

    @Override
    public void run() {
        try {
            connection.server.handler.handle(this);
        } catch (Throwable t) {
            LOGGER.error("Request handling failed", t);
        }
        if (!committed) {
            try {
                respond(500, HttpHeaders.ofModifiable(), EMPTY);
            } catch (RuntimeException e) {
                LOGGER.debug("Could not send a failure response", e);
            }
        }
        terminate(false);
    }

    // ---------------------------------------------------------------- waiting, under the connection's lock

    void checkOpenLocked() throws IOException {
        if (failure != null) {
            throw new IOException(failure.getMessage());
        }
        if (peerReset) {
            throw new IOException("Stream reset by the peer");
        }
    }

    /**
     * Waits for request data, first sending any frames this thread has queued (window updates). They cannot be
     * written while the lock is held, and nothing else may send them soon: the reader may be waiting for the very
     * data the window update would allow. Returns with the lock held; the caller re-examines the stream.
     */
    private void awaitData() throws IOException {
        if (connection.hasQueuedControl()) {
            connection.lock.unlock();
            try {
                connection.flushControl();
            } finally {
                connection.lock.lock();
            }
            return;
        }
        await();
    }

    /** Waits for the reader to signal a change. The sweeper fails a stream that waits too long. */
    void await() {
        waitingSince = Math.max(1, connection.io.tick());
        try {
            changed.awaitUninterruptibly();
        } finally {
            waitingSince = 0;
        }
    }

    /**
     * Records that request data has been taken, and returns its window to the peer once enough has been. The frame
     * is queued here and sent after the lock is released.
     */
    void consumed(int bytes) throws IOException {
        if (bytes == 0) {
            return;
        }
        unacknowledged += bytes;
        if (!remoteClosed && unacknowledged >= Http2Connection.STREAM_WINDOW / 2) {
            receiveWindow += unacknowledged;
            connection.sendControl(Http2Connection.windowUpdate(id, unacknowledged));
            unacknowledged = 0;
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
        return HttpVersion.HTTP_2;
    }

    @Override
    public ConnectionInfo connection() {
        return this;
    }

    @Override
    public SocketAddress remoteAddress() {
        return connection.io.remoteAddress();
    }

    @Override
    public SocketAddress localAddress() {
        return connection.io.localAddress();
    }

    @Override
    public SSLSession tlsSession() {
        return connection.owner.tlsSession();
    }

    @Override
    public long contentLength() {
        if (declaredLength >= 0) {
            return declaredLength;
        }
        connection.lock.lock();
        try {
            return remoteClosed ? received : -1;
        } finally {
            connection.lock.unlock();
        }
    }

    private void takeBody() {
        if (bodyTaken) {
            throw new IllegalStateException("The request body was already taken");
        }
        bodyTaken = true;
    }

    @Override
    public ByteBuffer readBody(long maxBytes) {
        takeBody();
        if (declaredLength > maxBytes) {
            throw new ServerHttpException(413, "Request body too large");
        }
        byte[] body = null;
        int filled = 0;
        try {
            connection.lock.lock();
            try {
                while (true) {
                    byte[] chunk;
                    while ((chunk = chunks.poll()) != null) {
                        if ((long) filled + chunk.length > maxBytes) {
                            throw new ServerHttpException(413, "Request body too large");
                        }
                        if (body == null && chunks.isEmpty() && remoteClosed) {
                            // The whole body in one piece. The chunk is this request's own array.
                            return ByteBuffer.wrap(chunk);
                        }
                        if (body == null) {
                            long expected = declaredLength >= 0 ? declaredLength : chunk.length * 2L;
                            body = new byte[(int) Math.max(chunk.length, Math.min(expected, PREALLOCATION_CAP))];
                        } else if (filled + chunk.length > body.length) {
                            body = Arrays.copyOf(body, Math.max(filled + chunk.length, body.length * 2));
                        }
                        System.arraycopy(chunk, 0, body, filled, chunk.length);
                        filled += chunk.length;
                        consumed(chunk.length);
                    }
                    if (remoteClosed) {
                        break;
                    }
                    checkOpenLocked();
                    awaitData();
                }
            } finally {
                connection.lock.unlock();
                connection.flushControl();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return body == null ? EMPTY : ByteBuffer.wrap(body, 0, filled);
    }

    @Override
    public InputStream bodyStream() {
        takeBody();
        return new InputStream() {
            private final byte[] one = new byte[1];

            @Override
            public int read() throws IOException {
                int n = read(one, 0, 1);
                return n < 0 ? -1 : one[0] & 0xFF;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (len == 0) {
                    return 0;
                }
                connection.lock.lock();
                try {
                    while (true) {
                        byte[] chunk = chunks.peek();
                        if (chunk != null) {
                            int n = Math.min(len, chunk.length - chunkOffset);
                            System.arraycopy(chunk, chunkOffset, b, off, n);
                            chunkOffset += n;
                            if (chunkOffset == chunk.length) {
                                chunks.poll();
                                chunkOffset = 0;
                            }
                            consumed(n);
                            return n;
                        }
                        if (remoteClosed) {
                            return -1;
                        }
                        checkOpenLocked();
                        awaitData();
                    }
                } finally {
                    connection.lock.unlock();
                    connection.flushControl();
                }
            }
        };
    }

    // ---------------------------------------------------------------- ServerExchange: response

    @Override
    public boolean isCommitted() {
        return committed;
    }

    @Override
    public boolean isCancelled() {
        connection.lock.lock();
        try {
            return peerReset || failure != null;
        } finally {
            connection.lock.unlock();
        }
    }

    private boolean hasBody(int status) {
        return !"HEAD".equals(method) && status != 204 && status != 304;
    }

    @Override
    public void respond(int status, HttpHeaders responseHeaders, ByteBuffer body) {
        if (committed) {
            throw new IllegalStateException("Response already committed");
        }
        if (status < 100 || status > 999) {
            throw new IllegalArgumentException("Invalid status " + status);
        }
        int declared = body == null ? 0 : body.remaining();
        int length = hasBody(status) ? declared : 0;
        byte[] data = NO_BYTES;
        int offset = 0;
        if (length > 0) {
            if (body.hasArray()) {
                data = body.array();
                offset = body.arrayOffset() + body.position();
            } else {
                data = new byte[length];
                body.get(body.position(), data);
            }
        }
        try {
            // Take what window there is without waiting, so that a small response is one write.
            int granted = length == 0 ? 0 : connection.acquireSendWindow(this, length, false);
            committed = true;
            connection.writeHeaders(
                    this,
                    status,
                    responseHeaders,
                    status == 204 || status == 304 ? -1 : declared,
                    data,
                    offset,
                    granted,
                    granted == length);
            int sent = granted;
            while (sent < length) {
                int n = connection.acquireSendWindow(this, length - sent, true);
                connection.writeData(this, data, offset + sent, n, sent + n == length);
                sent += n;
            }
            responseEnded = true;
        } catch (IOException e) {
            committed = true;
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void respond(int status, HttpHeaders responseHeaders, DataStream body) {
        if (committed) {
            throw new IllegalStateException("Response already committed");
        }
        if (status < 100 || status > 999) {
            throw new IllegalArgumentException("Invalid status " + status);
        }
        long length = body.contentLength();
        boolean hasBody = hasBody(status);
        try (InputStream stream = body.asInputStream()) {
            committed = true;
            connection.writeHeaders(
                    this,
                    status,
                    responseHeaders,
                    status == 204 || status == 304 ? -1 : length,
                    NO_BYTES,
                    0,
                    0,
                    !hasBody);
            if (!hasBody) {
                responseEnded = true;
                return;
            }
            byte[] buffer = new byte[Http2Connection.MAX_FRAME_SIZE];
            long written = 0;
            while (true) {
                int n = stream.read(buffer, 0, buffer.length);
                if (n < 0) {
                    break;
                }
                written += n;
                if (length >= 0 && written > length) {
                    throw new IOException("Response body is longer than its declared " + length + " bytes");
                }
                int sent = 0;
                while (sent < n) {
                    int granted = connection.acquireSendWindow(this, n - sent, true);
                    connection.writeData(this, buffer, sent, granted, false);
                    sent += granted;
                }
            }
            if (length >= 0 && written != length) {
                throw new IOException("Response body was " + written + " bytes, declared " + length);
            }
            connection.writeData(this, NO_BYTES, 0, 0, true);
            responseEnded = true;
        } catch (IOException e) {
            committed = true;
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public boolean terminate(boolean awaitTransmission) {
        if (done) {
            return responseEnded;
        }
        done = true;
        boolean needReset;
        connection.lock.lock();
        try {
            // The response is over. If the peer is still sending the request, or the response was cut short, the
            // stream is reset so that the peer stops and knows.
            needReset = !resetSent && !peerReset && (!remoteClosed || !responseEnded);
            resetSent |= needReset;
        } finally {
            connection.lock.unlock();
        }
        if (needReset) {
            try {
                connection.sendControl(Http2Connection.reset(
                        id,
                        responseEnded ? Http2Connection.NO_ERROR : Http2Connection.INTERNAL_ERROR));
            } catch (IOException e) {
                LOGGER.debug("Could not reset a stream", e);
            }
        }
        connection.streamDone(this);
        return responseEnded;
    }
}
