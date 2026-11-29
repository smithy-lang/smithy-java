/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.epoll;

import io.netty.channel.unix.Socket;
import java.io.IOException;
import java.net.InetSocketAddress;

/**
 * A listening socket whose {@link #accept} parks the calling thread until a connection arrives and returns it as
 * an {@link EpollChannel} registered with the same runtime.
 */
public final class EpollServerChannel implements AutoCloseable {

    private final EpollRuntime runtime;
    private final EpollChannel listener;
    private final InetSocketAddress localAddress;

    private EpollServerChannel(EpollRuntime runtime, EpollChannel listener, InetSocketAddress localAddress) {
        this.runtime = runtime;
        this.listener = listener;
        this.localAddress = localAddress;
    }

    /**
     * Bind and listen.
     *
     * @param runtime the epoll runtime that delivers readiness for this socket and the connections it accepts
     * @param address the address to bind; port 0 picks a free port, reported by {@link #localAddress()}
     * @param backlog the listen backlog
     */
    public static EpollServerChannel listen(EpollRuntime runtime, InetSocketAddress address, int backlog)
            throws IOException {
        Socket socket = Socket.newSocketStream();
        boolean ok = false;
        try {
            socket.setReuseAddress(true);
            socket.bind(address);
            socket.listen(backlog);
            InetSocketAddress bound = socket.localAddress();
            EpollChannel listener = EpollChannel.listening(runtime, socket);
            ok = true;
            return new EpollServerChannel(runtime, listener, bound);
        } finally {
            if (!ok) {
                try {
                    socket.close();
                } catch (IOException ignore) {
                    // best effort
                }
            }
        }
    }

    /**
     * Wait for and accept one connection.
     *
     * @param options socket options applied to the accepted connection
     * @throws java.nio.channels.ClosedChannelException once this channel has been closed
     */
    public EpollChannel accept(EpollChannel.SocketOptions options) throws IOException {
        return EpollChannel.accepted(runtime, listener.acceptSocket(), options);
    }

    /** The address the socket is bound to. */
    public InetSocketAddress localAddress() {
        return localAddress;
    }

    /** Stop listening. A thread waiting in {@link #accept} fails with ClosedChannelException. */
    @Override
    public void close() {
        listener.close();
    }
}
