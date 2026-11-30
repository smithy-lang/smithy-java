/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLException;

/**
 * The bytes of one open-loop connection: the socket itself, or TLS over it. It never blocks on a non-blocking
 * channel, and works on a blocking one too, where every call runs to its end.
 */
abstract class Link {

    final SocketChannel channel;

    Link(SocketChannel channel) {
        this.channel = channel;
    }

    static Link open(SocketChannel channel, Wire wire, InetSocketAddress server) {
        return wire.tls() ? new Tls(channel, wire, wire.newEngine(server)) : new Plain(channel);
    }

    /** Closes the socket and frees whatever the link holds outside the heap. */
    void close() throws IOException {
        channel.close();
    }

    /** What the connection negotiated, for the record of a run. */
    String describe() {
        return "plaintext";
    }

    /**
     * Advances the handshake as far as it goes without waiting.
     *
     * @return 0 when it is finished, otherwise the selection interest it is waiting for
     */
    abstract int handshake() throws IOException;

    /**
     * Reads application bytes into {@code dst}.
     *
     * @return the number read; 0 only if a read of the socket returned nothing, so whatever comes next arrives
     *         after this call; -1 at the end of the stream
     */
    abstract int read(ByteBuffer dst) throws IOException;

    /**
     * Writes application bytes from {@code src}, and whatever an earlier call left unwritten.
     *
     * @return true if all of {@code src} has gone to the socket; false if the socket would take no more
     */
    abstract boolean write(ByteBuffer src) throws IOException;

    private static final class Plain extends Link {
        Plain(SocketChannel channel) {
            super(channel);
        }

        @Override
        int handshake() {
            return 0;
        }

        @Override
        int read(ByteBuffer dst) throws IOException {
            return channel.read(dst);
        }

        @Override
        boolean write(ByteBuffer src) throws IOException {
            channel.write(src);
            return !src.hasRemaining();
        }
    }

    private static final class Tls extends Link {
        private static final ByteBuffer NOTHING = ByteBuffer.allocate(0);

        private final Wire wire;
        private final SSLEngine engine;
        /** Ciphertext from the server not yet unwrapped. In read mode between calls. */
        private final ByteBuffer netIn;
        /** Ciphertext not yet taken by the socket. In read mode between calls. */
        private final ByteBuffer netOut;
        /** For plaintext the handshake produces, which is none. */
        private ByteBuffer handshakeSink;
        private boolean begun;
        private final AtomicBoolean released = new AtomicBoolean();

        Tls(SocketChannel channel, Wire wire, SSLEngine engine) {
            super(channel);
            this.wire = wire;
            this.engine = engine;
            int packet = engine.getSession().getPacketBufferSize();
            this.netIn = ByteBuffer.allocateDirect(packet);
            this.netIn.limit(0);
            this.netOut = ByteBuffer.allocateDirect(packet);
            this.netOut.limit(0);
        }

        @Override
        int handshake() throws IOException {
            if (!begun) {
                begun = true;
                engine.beginHandshake();
                handshakeSink = ByteBuffer.allocate(engine.getSession().getApplicationBufferSize());
            }
            while (true) {
                if (!flush()) {
                    return SelectionKey.OP_WRITE;
                }
                HandshakeStatus status = engine.getHandshakeStatus();
                switch (status) {
                    case NEED_WRAP -> {
                        netOut.clear();
                        SSLEngineResult result = engine.wrap(NOTHING, netOut);
                        netOut.flip();
                        if (result.getStatus() != SSLEngineResult.Status.OK) {
                            throw new SSLException("TLS handshake: wrap gave " + result.getStatus());
                        }
                    }
                    case NEED_UNWRAP, NEED_UNWRAP_AGAIN -> {
                        handshakeSink.clear();
                        SSLEngineResult result = engine.unwrap(netIn, handshakeSink);
                        switch (result.getStatus()) {
                            case OK -> {
                                // progress; look at the status again
                            }
                            case BUFFER_UNDERFLOW -> {
                                int n = fill();
                                if (n < 0) {
                                    throw new EOFException("The server closed the connection during the handshake");
                                }
                                if (n == 0) {
                                    return SelectionKey.OP_READ;
                                }
                            }
                            default -> throw new SSLException("TLS handshake: unwrap gave " + result.getStatus());
                        }
                    }
                    case NEED_TASK -> runTasks();
                    case FINISHED, NOT_HANDSHAKING -> {
                        wire.checkNegotiated(engine.getApplicationProtocol());
                        handshakeSink = null;
                        return 0;
                    }
                    default -> throw new SSLException("TLS handshake: unexpected status " + status);
                }
            }
        }

        @Override
        void close() throws IOException {
            try {
                channel.close();
            } finally {
                // Once: a connection can be closed by its owner and by a deadline.
                if (released.compareAndSet(false, true)) {
                    Wire.release(engine);
                }
            }
        }

        @Override
        String describe() {
            var session = engine.getSession();
            return session.getProtocol() + " " + session.getCipherSuite();
        }

        private void runTasks() {
            Runnable task;
            while ((task = engine.getDelegatedTask()) != null) {
                task.run();
            }
        }

        /** Reads ciphertext behind what is buffered. Returns what the socket's read returned. */
        private int fill() throws IOException {
            netIn.compact();
            try {
                if (!netIn.hasRemaining()) {
                    throw new SSLException("TLS record larger than the buffer");
                }
                return channel.read(netIn);
            } finally {
                netIn.flip();
            }
        }

        private boolean flush() throws IOException {
            if (netOut.hasRemaining()) {
                channel.write(netOut);
            }
            return !netOut.hasRemaining();
        }

        @Override
        int read(ByteBuffer dst) throws IOException {
            while (true) {
                SSLEngineResult result = engine.unwrap(netIn, dst);
                switch (result.getStatus()) {
                    case OK -> {
                        if (result.bytesProduced() > 0) {
                            return result.bytesProduced();
                        }
                        // A record with no application data, such as a session ticket. Look for the next one.
                        HandshakeStatus status = result.getHandshakeStatus();
                        if (status == HandshakeStatus.NEED_TASK) {
                            runTasks();
                        } else if (status == HandshakeStatus.NEED_WRAP) {
                            throw new SSLException("The server asked for a TLS key update, which the load "
                                    + "generator does not answer");
                        }
                    }
                    case BUFFER_UNDERFLOW -> {
                        int n = fill();
                        if (n <= 0) {
                            return n;
                        }
                    }
                    case BUFFER_OVERFLOW -> throw new SSLException("The read buffer is smaller than a TLS record");
                    case CLOSED -> {
                        return -1;
                    }
                    default -> throw new SSLException("Unexpected unwrap status " + result.getStatus());
                }
            }
        }

        @Override
        boolean write(ByteBuffer src) throws IOException {
            while (true) {
                if (!flush()) {
                    return false;
                }
                if (!src.hasRemaining()) {
                    return true;
                }
                netOut.clear();
                SSLEngineResult result;
                try {
                    result = engine.wrap(src, netOut);
                } finally {
                    netOut.flip();
                }
                if (result.getStatus() != SSLEngineResult.Status.OK) {
                    throw new SSLException("TLS wrap gave " + result.getStatus());
                }
            }
        }
    }
}
