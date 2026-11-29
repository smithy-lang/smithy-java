/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketAddress;

/** A JDK socket. Blocking operations park the virtual thread through the JDK's poller. */
final class JdkTransport extends Transport {

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;

    JdkTransport(Socket socket) throws IOException {
        this.socket = socket;
        socket.setTcpNoDelay(true);
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
    }

    @Override
    int read(byte[] buffer, int offset, int length) throws IOException {
        return in.read(buffer, offset, length);
    }

    @Override
    void write(byte[] buffer, int offset, int length) throws IOException {
        out.write(buffer, offset, length);
    }

    @Override
    void shutdownOutput() throws IOException {
        socket.shutdownOutput();
    }

    @Override
    void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // nothing to do
        }
    }

    @Override
    boolean isClosed() {
        return socket.isClosed();
    }

    @Override
    SocketAddress remoteAddress() {
        return socket.getRemoteSocketAddress();
    }

    @Override
    SocketAddress localAddress() {
        return socket.getLocalSocketAddress();
    }
}
