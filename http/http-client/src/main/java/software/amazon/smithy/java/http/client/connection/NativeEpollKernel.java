/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import io.netty.channel.epoll.EpollAccess;
import io.netty.channel.epoll.EpollEventArray;
import io.netty.channel.unix.FileDescriptor;
import io.netty.channel.unix.Socket;
import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;

/**
 * Linux implementation of {@link EpollKernel} using Netty's native transport.
 * Netty reports {@code timerfd_settime} failures with an unchecked {@code ChannelException}.
 */
final class NativeEpollKernel implements EpollKernel {

    static final NativeEpollKernel INSTANCE = new NativeEpollKernel();

    static {
        // EpollKernel defines these flags as constants so tests can load it without the native library.
        if (EPOLLIN != EpollAccess.EPOLLIN
                || EPOLLOUT != EpollAccess.EPOLLOUT
                || EPOLLERR != EpollAccess.EPOLLERR
                || EPOLLRDHUP != EpollAccess.EPOLLRDHUP
                || EPOLLET != EpollAccess.EPOLLET) {
            throw new IllegalStateException("epoll flag values differ from the native transport");
        }
    }

    private NativeEpollKernel() {}

    @Override
    public Poller newPoller(int maxEvents) {
        FileDescriptor epoll = EpollAccess.newEpollCreate();
        EpollEventArray events = null;
        boolean owned = false;
        try {
            events = EpollAccess.newEventArray(maxEvents);
            Poller poller = new NativePoller(epoll, events);
            owned = true;
            return poller;
        } finally {
            if (!owned) {
                closeQuietly(epoll);
                if (events != null) {
                    EpollAccess.free(events);
                }
            }
        }
    }

    @Override
    public Descriptor newEventFd() {
        FileDescriptor fd = EpollAccess.newEventFd();
        return wrap(fd);
    }

    @Override
    public Descriptor newTimerFd() {
        FileDescriptor fd = EpollAccess.newTimerFd();
        return wrap(fd);
    }

    private static Descriptor wrap(FileDescriptor fd) {
        boolean owned = false;
        try {
            Descriptor descriptor = new NativeDescriptor(fd);
            owned = true;
            return descriptor;
        } finally {
            if (!owned) {
                closeQuietly(fd);
            }
        }
    }

    private static void closeQuietly(FileDescriptor fd) {
        try {
            fd.close();
        } catch (IOException ignore) {
            // A descriptor close failure must not prevent cleanup of the event buffer.
        }
    }

    @Override
    public void eventFdWrite(int fd, long value) {
        EpollAccess.eventFdWrite(fd, value);
    }

    @Override
    public void eventFdRead(int fd) {
        EpollAccess.eventFdRead(fd);
    }

    @Override
    public Sock newSocket() {
        Socket socket = Socket.newSocketStream();
        boolean owned = false;
        try {
            Sock sock = new NativeSock(socket);
            owned = true;
            return sock;
        } finally {
            if (!owned) {
                closeQuietly(socket);
            }
        }
    }

    private static final class NativeDescriptor implements Descriptor {
        private final FileDescriptor fd;

        NativeDescriptor(FileDescriptor fd) {
            this.fd = fd;
        }

        @Override
        public int intValue() {
            return fd.intValue();
        }

        @Override
        public void close() throws IOException {
            fd.close();
        }
    }

    private static final class NativePoller implements Poller {
        private final FileDescriptor epoll;
        private final int epfd;
        private final EpollEventArray events;
        private boolean closed;

        NativePoller(FileDescriptor epoll, EpollEventArray events) {
            this.epoll = epoll;
            this.epfd = epoll.intValue();
            this.events = events;
        }

        @Override
        public void add(int fd, int flags) throws IOException {
            EpollAccess.epollCtlAdd(epfd, fd, flags);
        }

        @Override
        public void modify(int fd, int flags) throws IOException {
            EpollAccess.epollCtlMod(epfd, fd, flags);
        }

        @Override
        public void remove(int fd) throws IOException {
            EpollAccess.epollCtlDel(epfd, fd);
        }

        @Override
        public int await(int timeoutMs) throws IOException {
            return EpollAccess.epollWait(epoll, events, timeoutMs);
        }

        @Override
        public int awaitNanos(Descriptor timer, int nanos) throws IOException {
            return EpollAccess.epollWait(epoll, events, ((NativeDescriptor) timer).fd, 0, nanos);
        }

        @Override
        public int fd(int index) {
            return EpollAccess.fd(events, index);
        }

        @Override
        public int events(int index) {
            return EpollAccess.events(events, index);
        }

        @Override
        public synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            closeQuietly(epoll);
            EpollAccess.free(events);
        }
    }

    private static final class NativeSock implements Sock {
        private final Socket socket;

        NativeSock(Socket socket) {
            this.socket = socket;
        }

        @Override
        public int intValue() {
            return socket.intValue();
        }

        @Override
        public void setTcpNoDelay(boolean on) throws IOException {
            socket.setTcpNoDelay(on);
        }

        @Override
        public void setKeepAlive(boolean on) throws IOException {
            socket.setKeepAlive(on);
        }

        @Override
        public void setReceiveBufferSize(int bytes) throws IOException {
            socket.setReceiveBufferSize(bytes);
        }

        @Override
        public void setSendBufferSize(int bytes) throws IOException {
            socket.setSendBufferSize(bytes);
        }

        @Override
        public boolean connect(SocketAddress remote) throws IOException {
            return socket.connect(remote);
        }

        @Override
        public boolean finishConnect() throws IOException {
            return socket.finishConnect();
        }

        @Override
        public boolean isConnected() {
            return socket.remoteAddress() != null; // Netty returns null when getpeername fails
        }

        @Override
        public int recvAddress(long base, int pos, int limit) throws IOException {
            return socket.recvAddress(base, pos, limit);
        }

        @Override
        public int sendAddress(long base, int pos, int limit) throws IOException {
            return socket.sendAddress(base, pos, limit);
        }

        @Override
        public long writev(ByteBuffer[] buffers, int offset, int length, long maxBytes) throws IOException {
            return socket.writev(buffers, offset, length, maxBytes);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
