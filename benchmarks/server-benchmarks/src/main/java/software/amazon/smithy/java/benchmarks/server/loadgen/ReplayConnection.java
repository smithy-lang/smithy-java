/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * One keep-alive HTTP/1.1 connection that writes pre-serialized request bytes and frames the response.
 * One request at a time, no pipelining. Not thread-safe.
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

    private final Socket socket;
    private final OutputStream out;
    private final InputStream in;
    private final Http1ResponseReader reader;
    private long lastWriteNanos;
    private long lastResponseNanos;

    private ReplayConnection(Socket socket) throws IOException {
        this.socket = socket;
        this.out = socket.getOutputStream();
        this.in = socket.getInputStream();
        this.reader = new Http1ResponseReader(in);
    }

    public static ReplayConnection open(InetSocketAddress server) throws IOException {
        var socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.connect(server, CONNECT_TIMEOUT_MILLIS);
            socket.setSoTimeout(READ_TIMEOUT_MILLIS);
            return new ReplayConnection(socket);
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    /**
     * Sends the request and discards the response.
     *
     * @return the response status code
     * @throws IOException on a framing error, or if the server asks to close the connection
     */
    public int replay(byte[] request, boolean headRequest) throws IOException {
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
            out.write(request);
            return reader.read(headRequest);
        } catch (IOException e) {
            throw timedOutOr(deadline, e);
        } finally {
            deadline.cancel(false);
        }
    }

    /** A read has a socket timeout but a write does not, so the deadline is enforced by closing the socket. */
    private ScheduledFuture<?> closeAfterDeadline() {
        return DEADLINES.schedule(() -> {
            try {
                socket.close();
            } catch (IOException e) {}
        }, EXCHANGE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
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
        return reader.headerCount();
    }

    /** Body bytes of the last response read by {@link #replay}. */
    public long lastBodyBytes() {
        return reader.bodyBytes();
    }

    /** True if the server asked to close after the last response. */
    public boolean connectionClose() {
        return reader.connectionClose();
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
