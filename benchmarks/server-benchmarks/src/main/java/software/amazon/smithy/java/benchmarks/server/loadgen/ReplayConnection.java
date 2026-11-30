/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * One keep-alive connection that writes pre-serialized request bytes and frames the response, in any of the
 * modes of {@link Wire}. The request is always given as HTTP/1.1 bytes; on an HTTP/2 connection it is sent as
 * the equivalent frames. One request at a time, no pipelining and one stream. Not thread-safe.
 */
public final class ReplayConnection implements Closeable {

    private static final int CONNECT_TIMEOUT_MILLIS = 5_000;
    /** A server that stops answering fails the run instead of hanging it. */
    private static final int READ_TIMEOUT_MILLIS = 30_000;

    /** Upper bound for one checked exchange, covering the write as well as the read. */
    static final int EXCHANGE_TIMEOUT_MILLIS = 60_000;

    private static final ScheduledExecutorService DEADLINES = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "replay-deadline");
        thread.setDaemon(true);
        return thread;
    });

    /** The socket, or the TLS link over it: closing it ends any read or write in progress. */
    private final Closeable connection;
    private final OutputStream out;
    private final InputStream in;
    /** Reads HTTP/1.1 responses. Null on an HTTP/2 connection. */
    private final Http1ResponseReader reader;
    /** Null on an HTTP/1.1 connection. */
    private final Http2Framing http2;
    private final boolean tls;
    private final byte[] frameBytes;
    /** The HTTP/1.1 bytes last sent on an HTTP/2 connection, and what they are in HTTP/2. */
    private byte[] lastRequest;
    private Http2Framing.Request lastHttp2Request;
    private long lastWriteNanos;
    private long lastResponseNanos;

    private ReplayConnection(Closeable connection, InputStream in, OutputStream out, Wire wire) throws IOException {
        this.connection = connection;
        this.out = out;
        this.in = in;
        this.tls = wire.tls();
        if (wire.http2()) {
            this.reader = null;
            this.http2 = new Http2Framing();
            this.frameBytes = new byte[32 * 1024];
            // The connection is ready for a request once the server's settings have arrived.
            write(http2.preface());
            while (!http2.ready()) {
                readFrames();
            }
            ByteBuffer acknowledgement = http2.pendingControl();
            if (acknowledgement != null) {
                write(acknowledgement);
            }
        } else {
            this.reader = new Http1ResponseReader(in);
            this.http2 = null;
            this.frameBytes = null;
        }
    }

    /** Opens an HTTP/1.1 plaintext connection. */
    public static ReplayConnection open(InetSocketAddress server) throws IOException {
        return open(server, Wire.HTTP);
    }

    public static ReplayConnection open(InetSocketAddress server, Wire wire) throws IOException {
        if (wire.tls()) {
            // TLS runs on the same engine as in the open loop, over a blocking channel. A channel read has no
            // timeout: a run watches for stalls and closes the connections, and an exchange has its deadline.
            Link link = wire.openBlocking(server, CONNECT_TIMEOUT_MILLIS);
            try {
                return new ReplayConnection(link::close, new LinkInput(link), new LinkOutput(link), wire);
            } catch (IOException | RuntimeException e) {
                link.close();
                throw e;
            }
        }
        Socket socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.connect(server, CONNECT_TIMEOUT_MILLIS);
            socket.setSoTimeout(READ_TIMEOUT_MILLIS);
            return new ReplayConnection(socket, socket.getInputStream(), socket.getOutputStream(), wire);
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    /** Reads application bytes from a blocking link. */
    private static final class LinkInput extends InputStream {
        private final Link link;
        private final byte[] one = new byte[1];
        /** A TLS record is unwrapped whole, whatever the caller asks for. In read mode between calls. */
        private final ByteBuffer unwrapped = ByteBuffer.allocate(32 * 1024).limit(0);

        LinkInput(Link link) {
            this.link = link;
        }

        @Override
        public int available() {
            return unwrapped.remaining();
        }

        @Override
        public int read() throws IOException {
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (!unwrapped.hasRemaining()) {
                unwrapped.clear();
                int n;
                try {
                    n = link.read(unwrapped);
                } finally {
                    unwrapped.flip();
                }
                if (n < 0) {
                    return -1;
                }
            }
            int n = Math.min(length, unwrapped.remaining());
            unwrapped.get(bytes, offset, n);
            return n;
        }
    }

    /** Writes application bytes to a blocking link. */
    private static final class LinkOutput extends OutputStream {
        private final Link link;

        LinkOutput(Link link) {
            this.link = link;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            if (!link.write(ByteBuffer.wrap(bytes, offset, length))) {
                throw new IOException("A blocking write did not write everything");
            }
        }
    }

    private void write(ByteBuffer bytes) throws IOException {
        out.write(bytes.array(), bytes.arrayOffset() + bytes.position(), bytes.remaining());
    }

    /**
     * Reads once from the connection and takes the frames read.
     *
     * @return true if the awaited response ended
     */
    private boolean readFrames() throws IOException {
        int n = in.read(frameBytes);
        if (n < 0) {
            throw new EOFException("The server closed the connection");
        }
        ByteBuffer read = ByteBuffer.wrap(frameBytes, 0, n);
        boolean ended = false;
        // A response's last frame can be followed by frames that belong to no stream.
        while (read.hasRemaining()) {
            ended |= http2.feed(read);
        }
        return ended;
    }

    /** Starts a request on an HTTP/2 connection and returns its frames. */
    private ByteBuffer http2Request(byte[] request) throws IOException {
        if (request != lastRequest) {
            lastHttp2Request = Http2Framing.Request.of(request, tls);
            lastRequest = request;
        }
        return http2.request(lastHttp2Request);
    }

    /**
     * Sends the request and discards the response.
     *
     * @return the response status code
     * @throws IOException on a framing error, or if the server asks to close the connection
     */
    public int replay(byte[] request, boolean headRequest) throws IOException {
        if (http2 != null) {
            // Frames that belong to no stream, such as a window update, may be waiting: they are not a response.
            while (in.available() > 0) {
                if (readFrames()) {
                    throw new IOException("The server sent a response to no request");
                }
            }
            ByteBuffer frames = http2Request(request);
            lastWriteNanos = System.nanoTime();
            write(frames);
            while (!readFrames()) {
                // more frames to come
            }
            lastResponseNanos = System.nanoTime();
            return http2.status();
        }
        // One request, one response. Bytes waiting before a request is sent mean the server answered more often
        // than it was asked, and every later response would be taken for the wrong request.
        if (reader.hasUnreadBytes() || in.available() > 0) {
            throw new IOException("The server sent bytes that belong to no request; responses on this connection "
                    + "can no longer be matched to requests");
        }
        // The latency of a request runs from here, just before its bytes are written, until its response has
        // been read to the end. The check above and the caller's checks of the response are outside it.
        lastWriteNanos = System.nanoTime();
        out.write(request);
        int status = reader.skip(headRequest);
        lastResponseNanos = System.nanoTime();
        if (reader.connectionClose()) {
            throw new IOException("The server closed the connection after a response (status " + status
                    + "); replay needs keep-alive");
        }
        return status;
    }

    /**
     * Sends the request and returns the whole response. Used for checked requests outside a run, where nothing
     * else would notice a server that stops reading: the whole exchange must finish within
     * {@link #EXCHANGE_TIMEOUT_MILLIS}.
     */
    public RawResponse exchange(byte[] request, boolean headRequest) throws IOException {
        ScheduledFuture<?> deadline = closeAfterDeadline();
        try {
            if (http2 != null) {
                http2.capture(true);
                try {
                    write(http2Request(request));
                    while (!readFrames()) {
                        // more frames to come
                    }
                    return http2.response();
                } finally {
                    http2.capture(false);
                }
            }
            out.write(request);
            return reader.read(headRequest);
        } catch (IOException e) {
            throw timedOutOr(deadline, e);
        } finally {
            deadline.cancel(false);
        }
    }

    /** Closes {@code target} after a time, unless the returned future is cancelled first. */
    static ScheduledFuture<?> closeAfter(Closeable target, int millis) {
        return DEADLINES.schedule(() -> {
            try {
                target.close();
            } catch (IOException e) {}
        }, millis, TimeUnit.MILLISECONDS);
    }

    /** A read has a socket timeout but a write does not, so the deadline is enforced by closing the socket. */
    private ScheduledFuture<?> closeAfterDeadline() {
        return closeAfter(connection, EXCHANGE_TIMEOUT_MILLIS);
    }

    private static IOException timedOutOr(ScheduledFuture<?> deadline, IOException e) {
        return deadline.isDone() && !deadline.isCancelled()
                ? new IOException("The exchange did not finish within " + EXCHANGE_TIMEOUT_MILLIS + " ms", e)
                : e;
    }

    /** {@link System#nanoTime} just before the last {@link #replay} wrote its request. */
    public long lastWriteNanos() {
        return lastWriteNanos;
    }

    /** {@link System#nanoTime} when the last {@link #replay} had read its response to the end. */
    public long lastResponseNanos() {
        return lastResponseNanos;
    }

    /** Number of header lines in the last response read. */
    public int lastHeaderCount() {
        return http2 != null ? http2.headerCount() : reader.headerCount();
    }

    /** Body bytes of the last response read by {@link #replay}. */
    public long lastBodyBytes() {
        return http2 != null ? http2.bodyBytes() : reader.bodyBytes();
    }

    /** True if the server asked to close after the last response. */
    public boolean connectionClose() {
        return http2 == null && reader.connectionClose();
    }

    @Override
    public void close() throws IOException {
        connection.close();
    }
}
