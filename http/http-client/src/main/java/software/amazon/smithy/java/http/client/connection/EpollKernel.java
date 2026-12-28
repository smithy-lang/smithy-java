/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;

/**
 * Linux epoll, eventfd, timerfd, and socket operations for the transport.
 * {@link NativeEpollKernel} forwards each call to Netty. Tests run the transport on a simulated kernel.
 * Descriptor allocation can throw an unchecked {@code ChannelException} when the process runs out of descriptors.
 */
interface EpollKernel {

    int EPOLLIN = 0x001;
    int EPOLLOUT = 0x004;
    int EPOLLERR = 0x008;
    int EPOLLHUP = 0x010;
    int EPOLLRDHUP = 0x2000;
    int EPOLLET = 1 << 31;

    /** Create an epoll set that can report up to {@code maxEvents} events per wait. */
    Poller newPoller(int maxEvents) throws IOException;

    /** Create an eventfd with a zero counter. */
    Descriptor newEventFd() throws IOException;

    Descriptor newTimerFd() throws IOException;

    /** A positive write makes the eventfd readable until a read clears its counter. */
    void eventFdWrite(int fd, long value);

    /** Reset the counter of an eventfd to zero. */
    void eventFdRead(int fd);

    Sock newSocket() throws IOException;

    /** An eventfd or timerfd. */
    interface Descriptor {
        int intValue();

        void close() throws IOException;
    }

    /** One epoll set and its shared event buffer. Use one waiting thread at a time. */
    interface Poller {
        void add(int fd, int flags) throws IOException;

        void modify(int fd, int flags) throws IOException;

        void remove(int fd) throws IOException;

        /**
         * Block until a registered descriptor has an event or the timeout passes.
         *
         * @param timeoutMs {@code -1} waits indefinitely, {@code 0} polls
         * @return the number of events, readable through {@link #fd} and {@link #events}
         */
        int await(int timeoutMs) throws IOException;

        /**
         * Register {@code timer} in this set before calling. Its expiration appears in the batch as a ready descriptor.
         */
        int awaitNanos(Descriptor timer, int nanos) throws IOException;

        /** The descriptor at {@code index} in the last batch. */
        int fd(int index);

        /** The event flags at {@code index} in the last batch. */
        int events(int index);

        /** Release the set and its event buffer. Ignore close errors. Repeated calls have no effect. */
        void close();
    }

    /** A non-blocking stream socket. */
    interface Sock {
        int intValue();

        void setTcpNoDelay(boolean on) throws IOException;

        void setKeepAlive(boolean on) throws IOException;

        void setReceiveBufferSize(int bytes) throws IOException;

        void setSendBufferSize(int bytes) throws IOException;

        /** @return true if connected at once, false if the connect is in progress */
        boolean connect(SocketAddress remote) throws IOException;

        /**
         * Read the pending error of the socket ({@code SO_ERROR}). It is zero during the handshake too, so a
         * true result does not show that the connect is complete. See {@link #isConnected}.
         *
         * @return true if the socket has no pending error
         * @throws IOException if the connect failed
         */
        boolean finishConnect() throws IOException;

        /** @return true if the socket has a peer ({@code getpeername} succeeds), false during the handshake */
        boolean isConnected();

        /** @return bytes read, 0 for {@code EAGAIN}, -1 at end of stream */
        int recvAddress(long base, int pos, int limit) throws IOException;

        /** @return bytes written, 0 for {@code EAGAIN} */
        int sendAddress(long base, int pos, int limit) throws IOException;

        /** @return bytes written, 0 for {@code EAGAIN} */
        long writev(ByteBuffer[] buffers, int offset, int length, long maxBytes) throws IOException;

        void close() throws IOException;
    }
}
