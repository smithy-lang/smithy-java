/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;

/**
 * Blocking socket adapter for a simulated peer. It supports stream I/O, read timeouts, and output shutdown.
 * A zero linger time requests an abortive close.
 */
final class SimulatedPeerSocket extends Socket {

    private final SimulatedEpollKernel.SimulatedSock connection;
    private volatile int readTimeoutMs;
    private volatile boolean abortOnClose;
    private volatile boolean closed;

    SimulatedPeerSocket(SimulatedEpollKernel.SimulatedSock connection) {
        this.connection = connection;
    }

    @Override
    public InputStream getInputStream() {
        return new InputStream() {
            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] target, int offset, int length) throws IOException {
                if (closed) {
                    throw new SocketException("Socket closed");
                }
                return length == 0 ? 0 : connection.peerRead(target, offset, length, readTimeoutMs);
            }
        };
    }

    @Override
    public OutputStream getOutputStream() {
        return new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                write(new byte[] {(byte) value}, 0, 1);
            }

            @Override
            public void write(byte[] source, int offset, int length) throws IOException {
                if (closed) {
                    throw new SocketException("Socket closed");
                }
                connection.peerWrite(source, offset, length);
            }
        };
    }

    @Override
    public void setSoTimeout(int timeoutMs) {
        readTimeoutMs = timeoutMs;
    }

    @Override
    public void setTcpNoDelay(boolean on) {}

    @Override
    public void setSoLinger(boolean on, int linger) {
        abortOnClose = on && linger == 0;
    }

    @Override
    public void shutdownOutput() {
        connection.peerShutdownOutput();
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public synchronized void close() {
        if (!closed) {
            closed = true;
            if (abortOnClose) {
                connection.peerReset();
            } else {
                connection.peerClose();
            }
        }
    }
}
