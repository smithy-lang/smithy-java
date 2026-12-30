/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import io.netty.channel.ChannelException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.foreign.MemorySegment;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

/**
 * Applies Netty's socket and eventfd conventions to {@link LinuxModel} for transport tests.
 * A bounded wait arms a timerfd. If another event ends the wait early, the timer stays armed.
 * Timers use the real clock.
 *
 * <p>{@link #violations()} records socket calls on stale descriptors and events reported under stale numbers.
 * It records a read of the event buffer of an epoll set that is closed.
 * An event under a stale number is not recorded for the descriptor that its epoll set added last: the caller
 * still waits for that one.
 * It also records eventfd operations on a descriptor of the wrong type or on a closed descriptor.
 *
 * <p>The simulator cannot identify the caller's intended socket from the arguments to {@code epoll_ctl}.
 * It can also miss an unexpected event from a socket that still owns its descriptor number.
 * A simulated wait releases a virtual thread's carrier. These tests cannot detect carrier exhaustion in native waits.
 */
final class SimulatedEpollKernel implements EpollKernel {

    static final InetSocketAddress REFUSING =
            InetSocketAddress.createUnresolved("refusing.invalid", 1);
    static final InetSocketAddress STALLING =
            InetSocketAddress.createUnresolved("stalling.invalid", 1);

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final LinuxModel model = new LinuxModel();
    private final Map<LinuxModel.TimerFd, Long> armedTimers = new HashMap<>();
    private final List<String> violations = new ArrayList<>();
    private boolean holdHandshakes;
    private final ArrayDeque<SimulatedSock> connections = new ArrayDeque<>();

    private Predicate<Thread> heldReturns; // a wait of a matching thread does not return its events yet
    private int waitsHeld;
    private int blocked;
    private int failingControl;
    private int failingControls;

    /** Netty's limit on the buffers of one gathering write ({@code IOV_MAX}). */
    private static final int IOV_MAX = 1024;

    private void enter() {
        lock.lock();
        if (fireDueTimers()) {
            changed.signalAll();
        }
    }

    // ---------------------------------------------------------------------
    // Test controls
    // ---------------------------------------------------------------------

    /** When enabled, new handshakes stay pending unless the simulator refuses them. */
    void holdHandshakes(boolean value) {
        enter();
        try {
            holdHandshakes = value;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Stop matching threads between the kernel and their caller: a wait that has its events does not return
     * until {@link #releaseReturns()}. The real kernel fixes the events of a wait when the call returns, and
     * the caller handles them later. A test uses this to act in between.
     */
    void holdReturns(Predicate<Thread> threads) {
        enter();
        try {
            heldReturns = threads;
        } finally {
            lock.unlock();
        }
    }

    /** The number of threads that are blocked in a wait now. */
    int blockedWaits() {
        enter();
        try {
            return blocked;
        } finally {
            lock.unlock();
        }
    }

    /** Wait until a thread is held with the events of its wait. */
    void awaitHeldReturn(long timeoutMs) throws InterruptedException {
        enter();
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (waitsHeld == 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) {
                    throw new AssertionError("no wait returned events to a held thread");
                }
                changed.awaitNanos(remaining);
            }
        } finally {
            lock.unlock();
        }
    }

    void releaseReturns() {
        enter();
        try {
            heldReturns = null;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** The events that the epoll sets of this kernel watch {@code fd} for, all sets together; 0 if none does. */
    int interest(int fd) {
        enter();
        try {
            int events = 0;
            LinuxModel.File file = model.fileAt(fd);
            if (file != null) {
                for (LinuxModel.Item item : file.watchers) {
                    events |= item.events;
                }
            }
            return events;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Make the next {@code times} calls of {@code epoll_ctl} with this operation fail and change nothing.
     * The real {@code EPOLL_CTL_ADD} fails like this when the user has no epoll watches left. A removal of
     * a descriptor that is in the set does not fail on Linux.
     */
    void failControls(int op, int times) {
        enter();
        try {
            failingControl = op;
            failingControls = times;
        } finally {
            lock.unlock();
        }
    }

    /** Wait for the armed timers to expire before the script continues. */
    void settle() {
        enter();
        try {
            long wait = nextTimer();
            while (wait != Long.MAX_VALUE) {
                changed.awaitNanos(wait);
                fireDueTimers();
                wait = nextTimer();
            }
            changed.signalAll();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            lock.unlock();
        }
    }

    SimulatedSock accept(long timeoutMs) throws IOException {
        enter();
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (connections.isEmpty()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) {
                    throw new SocketTimeoutException("no connection to accept");
                }
                changed.awaitNanos(remaining);
            }
            return connections.removeFirst();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted in accept");
        } finally {
            lock.unlock();
        }
    }

    void limitDescriptors(int n) {
        enter();
        try {
            model.limitDescriptors(n);
        } finally {
            lock.unlock();
        }
    }

    int openDescriptors() {
        enter();
        try {
            return model.openDescriptors();
        } finally {
            lock.unlock();
        }
    }

    /** Keep the file open after its descriptor closes. Run the returned action once to release the reference. */
    Runnable hold(int fd) {
        enter();
        try {
            LinuxModel.File file = model.hold(fd);
            if (file == null) {
                throw new AssertionError("fd " + fd + " is not open");
            }
            return () -> {
                enter();
                try {
                    model.release(file);
                    changed.signalAll();
                } finally {
                    lock.unlock();
                }
            };
        } finally {
            lock.unlock();
        }
    }

    List<String> violations() {
        enter();
        try {
            return List.copyOf(violations);
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------------
    // EpollKernel
    // ---------------------------------------------------------------------

    @Override
    public Poller newPoller(int maxEvents) {
        enter();
        try {
            int fd = model.epollCreate();
            if (fd < 0) {
                throw new ChannelException("epoll_create: " + errno(-fd));
            }
            return new SimulatedPoller(fd, (LinuxModel.Epoll) model.fileAt(fd), maxEvents);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Descriptor newEventFd() {
        enter();
        try {
            int fd = model.eventfd();
            if (fd < 0) {
                throw new ChannelException("eventfd: " + errno(-fd));
            }
            return new SimulatedDescriptor(fd, model.fileAt(fd));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Descriptor newTimerFd() {
        enter();
        try {
            int fd = model.timerfd();
            if (fd < 0) {
                throw new ChannelException("timerfd_create: " + errno(-fd));
            }
            return new SimulatedDescriptor(fd, model.fileAt(fd));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void eventFdWrite(int fd, long value) {
        enter();
        try {
            if (!(model.fileAt(fd) instanceof LinuxModel.EventFd)) {
                violations.add("an eventfd write to fd " + fd + ", which is " + describe(model.fileAt(fd)));
                throw new IllegalStateException("eventfd_write: " + errno(LinuxModel.EBADF));
            }
            model.eventfdWrite(fd, value);
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void eventFdRead(int fd) {
        enter();
        try {
            if (!(model.fileAt(fd) instanceof LinuxModel.EventFd)) {
                violations.add("an eventfd read from fd " + fd + ", which is " + describe(model.fileAt(fd)));
                throw new IllegalStateException("eventfd_read: " + errno(LinuxModel.EBADF));
            }
            int result = model.eventfdRead(fd);
            if (result < 0) {
                // Netty throws an unchecked exception when an eventfd read would block.
                throw new IllegalStateException("eventfd_read: " + errno(-result));
            }
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Sock newSocket() {
        enter();
        try {
            int fd = model.socket();
            if (fd < 0) {
                throw new ChannelException("socket: " + errno(-fd));
            }
            return new SimulatedSock(fd, (LinuxModel.Tcp) model.fileAt(fd));
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------------
    // Callers hold the lock when they access model state.
    // ---------------------------------------------------------------------

    private static String errno(int error) {
        return switch (error) {
            case LinuxModel.EPERM -> "Operation not permitted";
            case LinuxModel.ENOENT -> "No such file or directory";
            case LinuxModel.EBADF -> "Bad file descriptor";
            case LinuxModel.EAGAIN -> "Resource temporarily unavailable";
            case LinuxModel.EEXIST -> "File exists";
            case LinuxModel.EINVAL -> "Invalid argument";
            case LinuxModel.EMFILE -> "Too many open files";
            case LinuxModel.EPIPE -> "Broken pipe";
            case LinuxModel.ENOTSOCK -> "Socket operation on non-socket";
            case LinuxModel.ECONNRESET -> "Connection reset by peer";
            case LinuxModel.ENOTCONN -> "Transport endpoint is not connected";
            case LinuxModel.ECONNREFUSED -> "Connection refused";
            default -> "error " + error;
        };
    }

    private static MemorySegment at(long address, int length) {
        return MemorySegment.ofAddress(address).reinterpret(length);
    }

    private static String describe(LinuxModel.File file) {
        if (file == null) {
            return "closed";
        }
        return file instanceof LinuxModel.Tcp ? "a socket"
                : file instanceof LinuxModel.EventFd ? "an eventfd"
                        : file instanceof LinuxModel.TimerFd ? "a timerfd"
                                : "an epoll set";
    }

    private boolean fireDueTimers() {
        if (armedTimers.isEmpty()) {
            return false;
        }
        boolean fired = false;
        long now = System.nanoTime();
        var it = armedTimers.entrySet().iterator();
        while (it.hasNext()) {
            var armed = it.next();
            if (armed.getValue() - now <= 0L) {
                it.remove();
                model.timerExpire(armed.getKey());
                fired = true;
            }
        }
        return fired;
    }

    /** Nanoseconds until the next armed timer expires, or {@code Long.MAX_VALUE}. */
    private long nextTimer() {
        long next = Long.MAX_VALUE;
        long now = System.nanoTime();
        for (long deadline : armedTimers.values()) {
            next = Math.min(next, Math.max(1L, deadline - now));
        }
        return next;
    }

    private final class SimulatedDescriptor implements Descriptor {
        private final int fd;
        private final LinuxModel.File file;
        private boolean closed;

        SimulatedDescriptor(int fd, LinuxModel.File file) {
            this.fd = fd;
            this.file = file;
        }

        @Override
        public int intValue() {
            return fd;
        }

        @Override
        public void close() {
            enter();
            try {
                if (!closed) {
                    closed = true;
                    if (file instanceof LinuxModel.TimerFd timer) {
                        armedTimers.remove(timer);
                    }
                    model.close(fd);
                    changed.signalAll();
                }
            } finally {
                lock.unlock();
            }
        }
    }

    private final class SimulatedPoller implements Poller {
        private final int epfd;
        private final LinuxModel.Epoll set;
        private final int[] fds;
        private final int[] masks;
        private final LinuxModel.Item[] delivered;
        private LinuxModel.File lastAdded;
        private boolean closed;

        SimulatedPoller(int epfd, LinuxModel.Epoll set, int maxEvents) {
            this.delivered = new LinuxModel.Item[maxEvents];
            this.epfd = epfd;
            this.set = set;
            this.fds = new int[maxEvents];
            this.masks = new int[maxEvents];
        }

        private void control(int op, int fd, int flags) throws IOException {
            enter();
            try {
                if (failingControls > 0 && op == failingControl) {
                    failingControls--;
                    throw new IOException("epoll_ctl: No space left on device");
                }
                // The native wrapper retains the descriptor number after close.
                LinuxModel.File target = model.fileAt(fd);
                int result = model.epollCtl(epfd, op, fd, flags);
                if (result < 0) {
                    throw new IOException("epoll_ctl: " + errno(-result));
                }
                if (op == LinuxModel.EPOLL_CTL_ADD) {
                    lastAdded = target;
                }
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void add(int fd, int flags) throws IOException {
            control(LinuxModel.EPOLL_CTL_ADD, fd, flags);
        }

        @Override
        public void modify(int fd, int flags) throws IOException {
            control(LinuxModel.EPOLL_CTL_MOD, fd, flags);
        }

        @Override
        public void remove(int fd) throws IOException {
            control(LinuxModel.EPOLL_CTL_DEL, fd, 0);
        }

        @Override
        public int await(int timeoutMs) throws IOException {
            return await(timeoutMs < 0 ? -1L : TimeUnit.MILLISECONDS.toNanos(timeoutMs));
        }

        @Override
        public int awaitNanos(Descriptor timer, int nanos) throws IOException {
            enter();
            try {
                LinuxModel.TimerFd file = (LinuxModel.TimerFd) ((SimulatedDescriptor) timer).file;
                model.timerArm(file);
                armedTimers.put(file, System.nanoTime() + nanos);
                changed.signalAll(); // Other pollers can watch the same timer.
                return awaitLocked(-1L);
            } finally {
                lock.unlock();
            }
        }

        private int await(long timeoutNanos) throws IOException {
            enter();
            try {
                return awaitLocked(timeoutNanos);
            } finally {
                lock.unlock();
            }
        }

        /** @param timeoutNanos negative waits indefinitely, 0 polls */
        private int awaitLocked(long timeoutNanos) throws IOException {
            boolean interrupted = false;
            boolean held = false;
            try {
                if (closed) {
                    // Resolve the saved number again because another set can reuse it.
                    int result = model.epollPoll(epfd, fds, masks);
                    if (result < 0) {
                        throw new IOException("epoll_wait: " + errno(-result));
                    }
                    return result;
                }
                // An active epoll_wait holds its set open even if another thread closes the descriptor.
                set.refs++;
                held = true;
                long deadline = timeoutNanos > 0 ? System.nanoTime() + timeoutNanos : 0L;
                for (;;) {
                    // Check pending events before processing the timer that this call armed.
                    int n = model.poll(set, fds, masks, delivered);
                    for (int i = 0; i < n; i++) {
                        LinuxModel.Item item = delivered[i];
                        // The file that the caller added last is the one it waits for. Its events are its own,
                        // also when another thread closed its descriptor in the meantime.
                        if (model.fileAt(item.fd) != item.file && item.file != lastAdded) {
                            violations.add("a wait returned an event of " + describe(item.file) + " that fd "
                                    + item.fd + " no longer names; fd " + item.fd + " is "
                                    + describe(model.fileAt(item.fd)) + " now");
                        }
                    }
                    if (n > 0) {
                        // The events of this wait are fixed now. See holdReturns().
                        while (heldReturns != null && heldReturns.test(Thread.currentThread())) {
                            waitsHeld++;
                            changed.signalAll();
                            changed.awaitUninterruptibly();
                            waitsHeld--;
                        }
                    }
                    if (n > 0 || timeoutNanos == 0L) {
                        return n;
                    }
                    if (fireDueTimers()) {
                        changed.signalAll();
                        continue;
                    }
                    long wait = nextTimer();
                    if (timeoutNanos > 0) {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0L) {
                            return 0;
                        }
                        wait = Math.min(wait, remaining);
                    }
                    blocked++;
                    try {
                        if (wait == Long.MAX_VALUE) {
                            changed.await();
                        } else {
                            changed.awaitNanos(wait);
                        }
                    } catch (InterruptedException e) {
                        interrupted = true; // Thread.interrupt() does not end a native epoll wait.
                    } finally {
                        blocked--;
                    }
                }
            } finally {
                if (held) {
                    model.release(set);
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        /** The native event buffer is freed with the set. A read after that reads freed memory. */
        private void checkBuffer() {
            enter();
            try {
                if (closed) {
                    violations.add("a read of the event buffer of an epoll set that is closed");
                }
            } finally {
                lock.unlock();
            }
        }

        @Override
        public int fd(int index) {
            checkBuffer();
            return fds[index];
        }

        @Override
        public int events(int index) {
            checkBuffer();
            return masks[index];
        }

        @Override
        public void close() {
            enter();
            try {
                if (!closed) {
                    closed = true;
                    model.close(epfd);
                    changed.signalAll();
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /** Client socket with access to the simulated peer for tests. */
    final class SimulatedSock implements Sock {
        private final int fd;
        private final LinuxModel.Tcp file;
        private LinuxModel.Tcp peer;
        private final Map<String, Object> options = new HashMap<>();
        private boolean closed;
        private boolean peerClosed;

        SimulatedSock(int fd, LinuxModel.Tcp file) {
            this.fd = fd;
            this.file = file;
        }

        // --- the peer ---

        void refuseIfHeld() {
            enter();
            try {
                if (file.state == LinuxModel.TcpState.SYN_SENT) {
                    model.refuseHandshake(file);
                    changed.signalAll();
                }
            } finally {
                lock.unlock();
            }
        }

        int peerSend(int count) {
            enter();
            try {
                int result = model.tcpWrite(requirePeer(), null, 0, count);
                changed.signalAll();
                return result;
            } finally {
                lock.unlock();
            }
        }

        int peerRead(int count) {
            enter();
            try {
                int result = model.tcpRead(requirePeer(), null, 0, count);
                changed.signalAll();
                return result;
            } finally {
                lock.unlock();
            }
        }

        /**
         * Read up to {@code length} bytes, or return -1 at end of stream.
         *
         * @param timeoutMs read timeout in milliseconds, or zero to wait indefinitely
         */
        int peerRead(byte[] target, int offset, int length, int timeoutMs) throws IOException {
            enter();
            try {
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
                for (;;) {
                    if (peerClosed) {
                        throw new SocketException("Socket closed");
                    }
                    int result = model.tcpRead(requirePeer(), target, offset, length);
                    if (result != -LinuxModel.EAGAIN) {
                        changed.signalAll();
                        if (result > 0) {
                            return result;
                        }
                        if (result == 0) {
                            return -1;
                        }
                        throw new SocketException(errno(-result));
                    }
                    if (timeoutMs == 0) {
                        changed.await();
                    } else {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0L) {
                            throw new SocketTimeoutException("Read timed out");
                        }
                        changed.awaitNanos(remaining);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted in read");
            } finally {
                lock.unlock();
            }
        }

        /** Block until the peer writes all bytes or encounters an error. */
        void peerWrite(byte[] source, int offset, int length) throws IOException {
            enter();
            try {
                while (length > 0) {
                    if (peerClosed) {
                        throw new SocketException("Socket closed");
                    }
                    int result = model.tcpWrite(requirePeer(), source, offset, length);
                    if (result == -LinuxModel.EAGAIN) {
                        changed.await();
                        continue;
                    }
                    if (result < 0) {
                        throw new SocketException(errno(-result));
                    }
                    offset += result;
                    length -= result;
                    changed.signalAll();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted in write");
            } finally {
                lock.unlock();
            }
        }

        void peerShutdownOutput() {
            enter();
            try {
                model.tcpShutdownWrite(requirePeer());
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        /**
         * Send FIN before closing the peer, as the JDK does. Unread client data also causes a reset.
         * The client can then read EOF and get an error on its next write.
         */
        void peerClose() {
            enter();
            try {
                model.tcpShutdownWrite(requirePeer());
                model.tcpClose(requirePeer(), false);
                peerClosed = true;
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        void peerReset() {
            enter();
            try {
                model.tcpClose(requirePeer(), true);
                peerClosed = true;
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        /** The peer takes at most {@code bytes} unread bytes. With 0, every write of the client blocks. */
        void peerReceiveBuffer(long bytes) {
            enter();
            try {
                requirePeer().capacity = bytes;
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        private LinuxModel.Tcp requirePeer() {
            if (peer == null) {
                peer = file.other;
            }
            if (peer == null) {
                throw new AssertionError("the socket at fd " + fd + " has no peer yet");
            }
            return peer;
        }

        // --- the client ---

        private void checkStale(String call) {
            if (model.fileAt(fd) != file) {
                violations.add(call + " on fd " + fd + ", which is " + describe(model.fileAt(fd)) + " now");
            }
        }

        @Override
        public int intValue() {
            return fd;
        }

        // The model uses a fixed buffer size and omits Nagle delays and keep-alive probes.

        /** The options the client set, by name. The model does not act on them. */
        Map<String, Object> options() {
            enter();
            try {
                return Map.copyOf(options);
            } finally {
                lock.unlock();
            }
        }

        private void option(String name, Object value) {
            enter();
            try {
                checkStale("setsockopt");
                options.put(name, value);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void setTcpNoDelay(boolean on) {
            option("TCP_NODELAY", on);
        }

        @Override
        public void setKeepAlive(boolean on) {
            option("SO_KEEPALIVE", on);
        }

        @Override
        public void setReceiveBufferSize(int bytes) {
            option("SO_RCVBUF", bytes);
        }

        @Override
        public void setSendBufferSize(int bytes) {
            option("SO_SNDBUF", bytes);
        }

        @Override
        public boolean connect(SocketAddress remote) throws IOException {
            enter();
            try {
                checkStale("connect");
                boolean refused = REFUSING.equals(remote);
                int result = model.connect(fd, holdHandshakes || refused || STALLING.equals(remote));
                if (refused) {
                    model.refuseHandshake(file);
                }
                if (file.state == LinuxModel.TcpState.OPEN && model.fileAt(fd) == file) {
                    connections.addLast(this);
                }
                changed.signalAll();
                if (result == -LinuxModel.EINPROGRESS) {
                    return false;
                }
                throw new ConnectException("connect: " + errno(-result));
            } finally {
                lock.unlock();
            }
        }

        @Override
        public boolean finishConnect() throws IOException {
            enter();
            try {
                checkStale("finishConnect");
                int error = model.socketError(fd);
                if (error < 0) {
                    throw new ClosedChannelException();
                }
                if (error != 0) {
                    throw new ConnectException("finishConnect: " + errno(error));
                }
                return true; // SO_ERROR is zero during the handshake too
            } finally {
                lock.unlock();
            }
        }

        @Override
        public boolean isConnected() {
            enter();
            try {
                checkStale("getpeername");
                return model.fileAt(fd) instanceof LinuxModel.Tcp tcp && tcp.state == LinuxModel.TcpState.OPEN;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public int recvAddress(long base, int pos, int limit) throws IOException {
            enter();
            try {
                checkStale("recv");
                int length = limit - pos;
                // Address zero discards the received bytes in conformance scripts.
                byte[] bytes = base != 0L ? new byte[model.recvReady(fd, length)] : null;
                int result = model.recv(fd, bytes, 0, length);
                changed.signalAll();
                if (result > 0) {
                    if (bytes != null) {
                        MemorySegment.copy(MemorySegment.ofArray(bytes), 0L, at(base + pos, result), 0L, result);
                    }
                    return result;
                }
                return result == 0 ? -1 : ioResult("recv", result);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public int sendAddress(long base, int pos, int limit) throws IOException {
            enter();
            try {
                checkStale("send");
                int length = limit - pos;
                byte[] bytes = null;
                if (base != 0L) {
                    int fit = model.sendRoom(fd, length);
                    bytes = new byte[fit];
                    MemorySegment.copy(at(base + pos, fit), 0L, MemorySegment.ofArray(bytes), 0L, fit);
                }
                int result = model.send(fd, bytes, 0, length);
                changed.signalAll();
                return result >= 0 ? result : ioResult("send", result);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public long writev(ByteBuffer[] buffers, int offset, int length, long maxBytes) throws IOException {
            enter();
            try {
                checkStale("writev");
                // Netty includes the first buffer even if it exceeds maxBytes.
                // Each later buffer must fit in the remaining limit.
                int count = Math.min(length, IOV_MAX);
                long offered = 0;
                int end = offset;
                for (; end < offset + count; end++) {
                    ByteBuffer buffer = buffers[end];
                    if (!buffer.isDirect()) {
                        throw new IOException("writev: Bad address (a buffer that is not direct)");
                    }
                    if (end != offset && buffer.remaining() > maxBytes - offered) {
                        break;
                    }
                    offered += buffer.remaining();
                }
                int total = (int) Math.min(offered, Integer.MAX_VALUE);
                byte[] bytes = new byte[model.sendRoom(fd, total)];
                int copied = 0;
                for (int i = offset; i < end && copied < bytes.length; i++) {
                    ByteBuffer buffer = buffers[i];
                    int n = Math.min(buffer.remaining(), bytes.length - copied);
                    buffer.get(buffer.position(), bytes, copied, n); // the caller moves the position
                    copied += n;
                }
                int result = model.send(fd, bytes, 0, total);
                changed.signalAll();
                return result >= 0 ? result : ioResult("writev", result);
            } finally {
                lock.unlock();
            }
        }

        private int ioResult(String call, int result) throws IOException {
            return switch (-result) {
                case LinuxModel.EAGAIN -> 0;
                case LinuxModel.EBADF -> throw new ClosedChannelException();
                case LinuxModel.ENOTCONN -> throw new IllegalStateException(call + ": " + errno(-result));
                default -> throw new IOException(call + ": " + errno(-result));
            };
        }

        @Override
        public void close() {
            enter();
            try {
                if (!closed) {
                    closed = true;
                    if (model.fileAt(fd) == file) {
                        model.close(fd);
                    }
                    changed.signalAll();
                }
            } finally {
                lock.unlock();
            }
        }
    }
}
