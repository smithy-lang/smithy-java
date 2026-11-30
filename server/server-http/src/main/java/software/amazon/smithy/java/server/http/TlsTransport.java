/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.locks.ReentrantLock;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;

/**
 * TLS over another transport, with an {@link SSLEngine}. Blocking, like the transport it wraps: the handshake and
 * every read and write run on the calling virtual thread.
 *
 * <p>One thread may read while another writes. Writes are serialised by a lock, which a reader also takes when the
 * engine asks it to send something (a handshake message or a key update).
 */
final class TlsTransport extends Transport {

    private final Transport inner;
    private final SSLEngine engine;
    /** Ciphertext read from the peer and not yet unwrapped. Kept in read mode between calls. */
    private final ByteBuffer netIn;
    /** Plaintext unwrapped and not yet taken by the reader. Kept in read mode between calls. */
    private final ByteBuffer appIn;
    /** Ciphertext to send. Used only under {@link #writeLock}. */
    private final ByteBuffer netOut;
    private final ReentrantLock writeLock = new ReentrantLock();
    private boolean inboundDone;
    private volatile boolean closed;

    TlsTransport(Transport inner, SSLEngine engine) {
        this.inner = inner;
        this.engine = engine;
        SSLSession session = engine.getSession();
        this.netIn = ByteBuffer.allocate(session.getPacketBufferSize());
        this.netIn.limit(0);
        this.appIn = ByteBuffer.allocate(session.getApplicationBufferSize());
        this.appIn.limit(0);
        this.netOut = ByteBuffer.allocate(session.getPacketBufferSize());
    }

    /**
     * Performs the handshake.
     *
     * @return the application protocol negotiated with ALPN, or an empty string if none was
     */
    String handshake() throws IOException {
        engine.beginHandshake();
        ByteBuffer empty = ByteBuffer.allocate(0);
        while (true) {
            HandshakeStatus status = engine.getHandshakeStatus();
            switch (status) {
                case NEED_UNWRAP, NEED_UNWRAP_AGAIN -> {
                    if (!unwrapInto(appIn, true)) {
                        throw new EOFException("Connection closed during the TLS handshake");
                    }
                }
                case NEED_WRAP -> wrapAndSend(empty);
                case NEED_TASK -> runTasks();
                case FINISHED, NOT_HANDSHAKING -> {
                    String protocol = engine.getApplicationProtocol();
                    return protocol == null ? "" : protocol;
                }
                default -> throw new SSLException("Unexpected handshake status " + status);
            }
        }
    }

    SSLSession session() {
        return engine.getSession();
    }

    private void runTasks() {
        Runnable task;
        while ((task = engine.getDelegatedTask()) != null) {
            task.run();
        }
    }

    /**
     * Unwraps one record into {@code target}, reading from the peer as needed.
     *
     * @param target a buffer in read mode with its remaining plaintext; new plaintext is appended
     * @param handshaking whether to return as soon as the handshake has made progress
     * @return false at the end of the stream
     */
    private boolean unwrapInto(ByteBuffer target, boolean handshaking) throws IOException {
        while (true) {
            // Switch the target to write mode after what it still holds.
            int readPosition = target.position();
            int readLimit = target.limit();
            target.position(readLimit).limit(target.capacity());
            SSLEngineResult result;
            try {
                result = engine.unwrap(netIn, target);
            } finally {
                target.limit(target.position()).position(readPosition);
            }
            switch (result.getStatus()) {
                case OK -> {
                    HandshakeStatus status = result.getHandshakeStatus();
                    if (status == HandshakeStatus.NEED_TASK) {
                        runTasks();
                        status = engine.getHandshakeStatus();
                    }
                    if (handshaking) {
                        return true;
                    }
                    if (status == HandshakeStatus.NEED_WRAP) {
                        // The engine has something to send from the reading side, such as a key update.
                        wrapAndSend(ByteBuffer.allocate(0));
                    }
                    if (result.bytesProduced() > 0) {
                        return true;
                    }
                }
                case BUFFER_UNDERFLOW -> {
                    if (!fillNetIn()) {
                        return false;
                    }
                }
                case BUFFER_OVERFLOW -> {
                    if (target.hasRemaining()) {
                        // The caller must take what is there before more can be unwrapped.
                        return true;
                    }
                    throw new SSLException("TLS record larger than the application buffer");
                }
                case CLOSED -> {
                    inboundDone = true;
                    return false;
                }
                default -> throw new SSLException("Unexpected unwrap status " + result.getStatus());
            }
        }
    }

    /** Reads more ciphertext behind what is already buffered. */
    private boolean fillNetIn() throws IOException {
        netIn.compact();
        try {
            if (!netIn.hasRemaining()) {
                // The buffer holds the largest record TLS allows and the engine still wants more: the record
                // announces a length no record may have. Reading on would read nothing, forever.
                throw new SSLException("TLS record larger than the protocol allows");
            }
            if (closed) {
                throw new IOException("Connection closed");
            }
            int n = inner.read(netIn.array(), netIn.arrayOffset() + netIn.position(), netIn.remaining());
            if (n < 0) {
                return false;
            }
            netIn.position(netIn.position() + n);
            return true;
        } finally {
            netIn.flip();
        }
    }

    private void wrapAndSend(ByteBuffer source) throws IOException {
        writeLock.lock();
        try {
            do {
                netOut.clear();
                SSLEngineResult result = engine.wrap(source, netOut);
                switch (result.getStatus()) {
                    case OK -> {
                        if (result.getHandshakeStatus() == HandshakeStatus.NEED_TASK) {
                            runTasks();
                        }
                    }
                    case CLOSED -> {
                        if (netOut.position() == 0) {
                            throw new IOException("TLS connection closed");
                        }
                    }
                    default -> throw new SSLException("Unexpected wrap status " + result.getStatus());
                }
                if (netOut.position() > 0) {
                    inner.write(netOut.array(), netOut.arrayOffset(), netOut.position());
                }
            } while (source.hasRemaining());
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) {
            return 0;
        }
        while (!appIn.hasRemaining()) {
            if (inboundDone) {
                return -1;
            }
            appIn.position(0).limit(0);
            if (!unwrapInto(appIn, false) && !appIn.hasRemaining()) {
                return -1;
            }
        }
        int n = Math.min(length, appIn.remaining());
        appIn.get(buffer, offset, n);
        return n;
    }

    @Override
    void write(byte[] buffer, int offset, int length) throws IOException {
        wrapAndSend(ByteBuffer.wrap(buffer, offset, length));
    }

    @Override
    void shutdownOutput() throws IOException {
        // close_notify is a courtesy. If another thread is in the middle of a write, the peer is not taking it
        // and would not take this either: the stream is ended without it rather than waiting behind that write.
        if (writeLock.tryLock()) {
            try {
                engine.closeOutbound();
                netOut.clear();
                engine.wrap(ByteBuffer.allocate(0), netOut);
                if (netOut.position() > 0) {
                    inner.write(netOut.array(), netOut.arrayOffset(), netOut.position());
                }
            } finally {
                writeLock.unlock();
            }
        }
        inner.shutdownOutput();
    }

    @Override
    void close() {
        closed = true;
        inner.close();
    }

    @Override
    boolean isClosed() {
        return closed || inner.isClosed();
    }

    @Override
    SocketAddress remoteAddress() {
        return inner.remoteAddress();
    }

    @Override
    SocketAddress localAddress() {
        return inner.localAddress();
    }
}
