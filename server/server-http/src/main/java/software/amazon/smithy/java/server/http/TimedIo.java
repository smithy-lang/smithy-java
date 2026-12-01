/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.net.SocketAddress;
import software.amazon.smithy.java.server.core.ServerExchange;

/**
 * A transport whose reads and writes are bounded in time without a timer per operation.
 *
 * <p>Reads and writes carry no socket timeout, because a timed read arms and cancels a timer for every request.
 * Instead, before a thread waits on the socket it publishes a record of what it is waiting for and since which tick
 * of the server's clock, packed into one word: {@code (tick << 2) | state}. The server's sweeper closes transports
 * whose wait is too old.
 *
 * <p>The sweeper may only time out the wait it looked at. It claims the record with a compare-and-set to
 * {@code TIMED_OUT} before closing the transport; the waiting thread ends every wait with a compare-and-set back
 * to {@code BUSY}, and if that fails the wait was claimed. A claim is final: afterwards no read or write starts,
 * so nothing is sent on a connection that has been given up, and a connection that has moved on is never closed
 * for an old wait.
 *
 * <p>There is one record for the reading side and one for the writing side, so that one thread may read while
 * another writes, as HTTP/2 and bidirectional streaming need. At most one thread reads and at most one thread
 * writes at a time; callers arrange that.
 */
final class TimedIo {

    static final int BUSY = 0;
    static final int IDLE = 1;
    static final int READING = 2;
    static final int WRITING = 3;
    private static final long TIMED_OUT = -1L;

    private static final VarHandle READ_WAIT;
    private static final VarHandle WRITE_WAIT;

    static {
        try {
            var lookup = MethodHandles.lookup();
            READ_WAIT = lookup.findVarHandle(TimedIo.class, "readWait", long.class);
            WRITE_WAIT = lookup.findVarHandle(TimedIo.class, "writeWait", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final HttpServer server;
    private final Transport transport;
    @SuppressWarnings("unused")
    private long readWait = BUSY;
    @SuppressWarnings("unused")
    private long writeWait = BUSY;
    /** Set once a wait on either side has been claimed. Read before every operation. */
    private volatile boolean timedOut;
    /** See {@link #remoteAddressText()}. */
    private volatile String remoteAddressText;
    private boolean outputShutdown;

    TimedIo(HttpServer server, Transport transport) {
        this.server = server;
        this.transport = transport;
    }

    /** The server's clock, for callers that measure several reads from one starting point. */
    int tick() {
        return server.tick;
    }

    /** Whether a wait was timed out. The connection must stop. */
    boolean timedOut() {
        return timedOut;
    }

    /**
     * Reads at least one byte.
     *
     * @param state {@link #IDLE} while waiting for a new request, {@link #READING} otherwise
     * @param since the tick the wait is measured from. A request head is measured from its first byte, so a peer
     *        that trickles bytes cannot keep it open; other reads are measured from when they start.
     * @return bytes read, or -1 at the end of the stream
     */
    int read(byte[] buffer, int offset, int length, int state, int since) throws IOException {
        if (timedOut) {
            throw new IOException("Connection timed out");
        }
        long record = ((long) since << 2) | state;
        READ_WAIT.setOpaque(this, record);
        int n;
        try {
            n = transport.read(buffer, offset, length);
        } catch (IOException e) {
            endWait(READ_WAIT, record);
            throw e;
        }
        if (!endWait(READ_WAIT, record)) {
            throw new IOException("Timed out waiting to read");
        }
        return n;
    }

    /**
     * Performs the TLS handshake under one read deadline for all of it.
     *
     * @return the application protocol negotiated with ALPN, or an empty string
     */
    String handshake(TlsTransport tls) throws IOException {
        long record = ((long) server.tick << 2) | READING;
        READ_WAIT.setOpaque(this, record);
        String protocol;
        try {
            protocol = tls.handshake();
        } catch (IOException | RuntimeException e) {
            endWait(READ_WAIT, record);
            throw e;
        }
        if (!endWait(READ_WAIT, record)) {
            throw new IOException("Timed out during the TLS handshake");
        }
        return protocol;
    }

    /**
     * Reads at least one byte with no time limit of its own, for a connection that decides for itself when it is
     * idle or stalled (HTTP/2, whose reader legitimately waits while requests are being handled).
     */
    int readUntimed(byte[] buffer, int offset, int length) throws IOException {
        if (timedOut) {
            throw new IOException("Connection timed out");
        }
        return transport.read(buffer, offset, length);
    }

    /** Gives the connection up: no further read or write starts, and the transport is closed. */
    void timeOut() {
        timedOut = true;
        transport.close();
    }

    /** Times out a stalled write only. */
    void sweepWrites(int tick, int readTicks) {
        if (expired(WRITE_WAIT, tick, readTicks, readTicks)) {
            timeOut();
        }
    }

    /** Writes all the bytes. A peer that stops reading is timed out like a stalled read. */
    void write(byte[] buffer, int offset, int length) throws IOException {
        if (timedOut) {
            throw new IOException("Connection timed out");
        }
        long record = ((long) server.tick << 2) | WRITING;
        WRITE_WAIT.setOpaque(this, record);
        try {
            transport.write(buffer, offset, length);
        } catch (IOException e) {
            endWait(WRITE_WAIT, record);
            throw e;
        }
        if (!endWait(WRITE_WAIT, record)) {
            throw new IOException("Timed out waiting to write");
        }
    }

    private boolean endWait(VarHandle wait, long record) {
        if (wait.compareAndSet(this, record, (long) BUSY)) {
            return true;
        }
        timedOut = true;
        return false;
    }

    /** Called by the sweeper once per tick. Closing the transport fails the waits the connection is in. */
    void sweep(int tick, int idleTicks, int readTicks) {
        if (expired(READ_WAIT, tick, idleTicks, readTicks) || expired(WRITE_WAIT, tick, idleTicks, readTicks)) {
            timedOut = true;
            transport.close();
        }
    }

    private boolean expired(VarHandle wait, int tick, int idleTicks, int readTicks) {
        long record = (long) wait.getOpaque(this);
        if (record == BUSY || record == TIMED_OUT) {
            return false;
        }
        int waited = tick - (int) (record >> 2);
        return waited > ((record & 3) == IDLE ? idleTicks : readTicks) && wait.compareAndSet(this, record, TIMED_OUT);
    }

    /**
     * Closes the transport if its reader is waiting for a new request and nothing is being written, for shutdown.
     *
     * @return whether it was idle and is now closed
     */
    boolean closeIfIdle() {
        long record = (long) READ_WAIT.getOpaque(this);
        if ((record & 3) == IDLE && (long) WRITE_WAIT.getOpaque(this) == BUSY
                && READ_WAIT.compareAndSet(this, record, TIMED_OUT)) {
            timedOut = true;
            transport.close();
            return true;
        }
        return false;
    }

    /** Ends the output stream. Done at most once: a second shutdown of the same socket is an error. */
    void shutdownOutput() {
        if (outputShutdown || timedOut) {
            return;
        }
        outputShutdown = true;
        // Over TLS this writes a close notification, which a peer that is not reading can stall like any other
        // write: it is on the write deadline, unless a write already in progress is.
        long record = ((long) server.tick << 2) | WRITING;
        boolean timed = WRITE_WAIT.compareAndSet(this, (long) BUSY, record);
        try {
            transport.shutdownOutput();
        } catch (IOException e) {
            // The peer is gone; closing follows.
        } finally {
            if (timed) {
                endWait(WRITE_WAIT, record);
            }
        }
    }

    /** Closes the transport. Returns once the socket is closed, whoever closes it. */
    void close() {
        transport.close();
    }

    boolean isClosed() {
        return transport.isClosed();
    }

    SocketAddress remoteAddress() {
        return transport.remoteAddress();
    }

    SocketAddress localAddress() {
        return transport.localAddress();
    }

    /**
     * The peer's address as text, or null if there is none. Made the first time it is asked for and kept for the
     * life of the connection. Requests that ask first at the same moment, on one HTTP/2 connection, may each make
     * it; the texts are equal.
     */
    String remoteAddressText() {
        String text = remoteAddressText;
        if (text == null) {
            SocketAddress address = transport.remoteAddress();
            // Empty stands for "asked, and there is none".
            text = address == null ? "" : ServerExchange.addressText(address);
            remoteAddressText = text;
        }
        return text.isEmpty() ? null : text;
    }

    Transport transport() {
        return transport;
    }
}
