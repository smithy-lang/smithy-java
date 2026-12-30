/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;

/**
 * Models descriptors, epoll sets, eventfd, timerfd, and TCP loopback sockets. System calls return immediately.
 * {@link SimulatedEpollKernel} adds blocking, a clock, and Netty's return and error conventions.
 *
 * <p>The model assigns the lowest free descriptor number starting at 3. An epoll entry identifies a file and a number.
 * Closing the descriptor frees the number. Releasing the last reference to the open file removes the entry.
 * A wait checks each queued file for readiness and puts ready level-triggered entries at the tail of the queue.
 *
 * <p>The model uses fixed socket buffers. A single free byte in the peer's buffer can make a socket writable.
 * Linux adjusts buffer sizes and uses a free-space threshold.
 * The conformance scripts skip byte counts and epoll writability checks on full sockets.
 * They also omit descriptor exhaustion and calls to {@code finishConnect} during a pending handshake.
 */
final class LinuxModel {

    static final int EPOLLIN = EpollKernel.EPOLLIN;
    static final int EPOLLOUT = EpollKernel.EPOLLOUT;
    static final int EPOLLERR = EpollKernel.EPOLLERR;
    static final int EPOLLHUP = EpollKernel.EPOLLHUP;
    static final int EPOLLRDHUP = EpollKernel.EPOLLRDHUP;
    static final int EPOLLET = EpollKernel.EPOLLET;

    static final int EPERM = 1;
    static final int ENOENT = 2;
    static final int EBADF = 9;
    static final int EAGAIN = 11;
    static final int EEXIST = 17;
    static final int EINVAL = 22;
    static final int EMFILE = 24;
    static final int EPIPE = 32;
    static final int ENOTSOCK = 88;
    static final int ECONNRESET = 104;
    static final int ENOTCONN = 107;
    static final int ECONNREFUSED = 111;
    static final int EINPROGRESS = 115;

    static final int EPOLL_CTL_ADD = 1;
    static final int EPOLL_CTL_DEL = 2;
    static final int EPOLL_CTL_MOD = 3;

    private static final int FIRST_FD = 3;

    /** Signals an operation outside the model. */
    static final class Unmodelled extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Unmodelled(String what) {
            super(what);
        }
    }

    /** A descriptor or a held reference keeps the open file alive. */
    abstract static class File {
        int refs;
        final List<Item> watchers = new ArrayList<>();

        abstract int poll();
    }

    static final class Item {
        final Epoll set;
        final File file;
        final int fd;
        int events;
        boolean queued;

        Item(Epoll set, File file, int fd, int events) {
            this.set = set;
            this.file = file;
            this.fd = fd;
            this.events = events;
        }
    }

    static final class Epoll extends File {
        final List<Item> items = new ArrayList<>();
        final ArrayDeque<Item> ready = new ArrayDeque<>();

        @Override
        int poll() {
            throw new Unmodelled("an epoll set inside an epoll set");
        }
    }

    static final class EventFd extends File {
        long count;

        @Override
        int poll() {
            return (count != 0 ? EPOLLIN : 0) | EPOLLOUT; // The model omits counter saturation.
        }
    }

    static final class TimerFd extends File {
        long expirations;

        @Override
        int poll() {
            return expirations > 0 ? EPOLLIN : 0;
        }
    }

    enum TcpState {
        CLOSE,
        SYN_SENT,
        OPEN
    }

    /** One TCP endpoint. Only the client endpoint has a descriptor in the model. */
    static final class Tcp extends File {
        TcpState state = TcpState.CLOSE;
        Tcp other;
        long unread;
        private byte[] bytes = new byte[256]; // Unread bytes occupy [head, head + unread).
        private int head;
        long accepted; // bytes this end has written in total
        boolean readShut; // the other end sent a FIN, or the connection was reset
        boolean writeShut;
        boolean finished; // After a FIN, reads return EOF once the buffer is empty.
        boolean released;
        boolean wantsSpace; // A write or poll needs a wakeup when buffer space becomes available.
        boolean used; // connect was called
        int error; // Reads, writes, and SO_ERROR can consume a pending error.
        long capacity = 1 << 18; // Maximum unread bytes at this endpoint.

        void append(byte[] source, int offset, int length) {
            int size = (int) unread;
            if (head + size + length > bytes.length) {
                byte[] grown = new byte[Math.max(bytes.length * 2, size + length)];
                System.arraycopy(bytes, head, grown, 0, size);
                bytes = grown;
                head = 0;
            }
            if (source != null) {
                System.arraycopy(source, offset, bytes, head + size, length);
            } else {
                Arrays.fill(bytes, head + size, head + size + length, (byte) 0);
            }
            unread += length;
        }

        void take(byte[] target, int offset, int length) {
            if (target != null) {
                System.arraycopy(bytes, head, target, offset, length);
            }
            head += length;
            unread -= length;
            if (unread == 0) {
                head = 0;
            }
        }

        void discardUnread() {
            unread = 0;
            head = 0;
        }

        boolean hasRoom() {
            return other == null || other.unread < other.capacity;
        }

        @Override
        int poll() {
            int mask = 0;
            if ((readShut && writeShut) || state == TcpState.CLOSE) {
                mask |= EPOLLHUP;
            }
            if (readShut) {
                mask |= EPOLLIN | EPOLLRDHUP;
            }
            if (state != TcpState.SYN_SENT) {
                if (unread > 0) {
                    mask |= EPOLLIN;
                }
                if (writeShut || hasRoom()) {
                    mask |= EPOLLOUT;
                } else {
                    wantsSpace = true;
                }
            }
            if (error != 0) {
                mask |= EPOLLERR;
            }
            return mask;
        }
    }

    private final TreeMap<Integer, File> descriptors = new TreeMap<>();
    private int maxDescriptors = Integer.MAX_VALUE;

    // ---------------------------------------------------------------------
    // Descriptors
    // ---------------------------------------------------------------------

    /** Allow at most {@code n} open descriptors. A call that needs one more fails with {@code EMFILE}. */
    void limitDescriptors(int n) {
        maxDescriptors = n;
    }

    int openDescriptors() {
        return descriptors.size();
    }

    File fileAt(int fd) {
        return descriptors.get(fd);
    }

    private int install(File file) {
        if (descriptors.size() >= maxDescriptors) {
            return -EMFILE;
        }
        int fd = FIRST_FD;
        while (descriptors.containsKey(fd)) {
            fd++;
        }
        descriptors.put(fd, file);
        file.refs++;
        return fd;
    }

    int epollCreate() {
        return install(new Epoll());
    }

    int eventfd() {
        return install(new EventFd());
    }

    int timerfd() {
        return install(new TimerFd());
    }

    int socket() {
        return install(new Tcp());
    }

    /** Hold the file open as an inherited descriptor would. Drop the reference with {@link #release}. */
    File hold(int fd) {
        File file = descriptors.get(fd);
        if (file != null) {
            file.refs++;
        }
        return file;
    }

    /** Closing the descriptor frees its number even if another reference keeps the file open. */
    int close(int fd) {
        File file = descriptors.remove(fd);
        if (file == null) {
            return -EBADF;
        }
        release(file);
        return 0;
    }

    void release(File file) {
        if (--file.refs > 0) {
            return;
        }
        for (Item item : new ArrayList<>(file.watchers)) {
            drop(item);
        }
        if (file instanceof Epoll set) {
            for (Item item : new ArrayList<>(set.items)) {
                drop(item);
            }
        }
        if (file instanceof Tcp tcp) {
            tcpClose(tcp, false);
        }
    }

    private static void drop(Item item) {
        item.set.items.remove(item);
        item.set.ready.remove(item);
        item.file.watchers.remove(item);
    }

    // ---------------------------------------------------------------------
    // Epoll
    // ---------------------------------------------------------------------

    /** A zero wakeup key matches all interests in this file. */
    private static void wake(File file, int key) {
        for (Item item : file.watchers) {
            if (key != 0 && (key & item.events) == 0) {
                continue;
            }
            if (!item.queued) {
                item.queued = true;
                item.set.ready.addLast(item);
            }
        }
    }

    int epollCtl(int epfd, int op, int fd, int events) {
        File setFile = descriptors.get(epfd);
        File file = descriptors.get(fd);
        if (setFile == null || file == null) {
            return -EBADF;
        }
        if (setFile == file || !(setFile instanceof Epoll set)) {
            return -EINVAL;
        }
        if (file instanceof Epoll && op == EPOLL_CTL_ADD) {
            throw new Unmodelled("an epoll set inside an epoll set");
        }
        // A removal or a change of an epoll set that is not in this set finds no entry, like any other file.
        Item item = null;
        for (Item candidate : set.items) {
            if (candidate.file == file && candidate.fd == fd) {
                item = candidate;
            }
        }
        switch (op) {
            case EPOLL_CTL_ADD -> {
                if (item != null) {
                    return -EEXIST;
                }
                item = new Item(set, file, fd, events | EPOLLERR | EPOLLHUP);
                set.items.add(item);
                file.watchers.add(item);
                if ((file.poll() & item.events) != 0) {
                    item.queued = true;
                    set.ready.addLast(item);
                }
            }
            case EPOLL_CTL_DEL -> {
                if (item == null) {
                    return -ENOENT;
                }
                drop(item);
            }
            case EPOLL_CTL_MOD -> {
                if (item == null) {
                    return -ENOENT;
                }
                item.events = events | EPOLLERR | EPOLLHUP;
                if ((file.poll() & item.events) != 0 && !item.queued) {
                    item.queued = true;
                    set.ready.addLast(item);
                }
            }
            default -> {
                return -EINVAL;
            }
        }
        return 0;
    }

    /** Poll without blocking. Return the event count or a negative errno. */
    int epollPoll(int epfd, int[] fds, int[] masks) {
        File setFile = descriptors.get(epfd);
        if (setFile == null) {
            return -EBADF;
        }
        if (!(setFile instanceof Epoll set)) {
            return -EINVAL;
        }
        return poll(set, fds, masks);
    }

    /** An active {@code epoll_wait} holds a reference to its set. */
    int poll(Epoll set, int[] fds, int[] masks) {
        return poll(set, fds, masks, null);
    }

    /**
     * Tests use {@code delivered} to identify each event's open file. The transport sees only its descriptor number.
     */
    int poll(Epoll set, int[] fds, int[] masks, Item[] delivered) {
        List<Item> batch = new ArrayList<>(set.ready);
        set.ready.clear();
        int n = 0;
        int i = 0;
        for (; i < batch.size() && n < fds.length; i++) {
            Item item = batch.get(i);
            item.queued = false;
            int events = item.file.poll() & item.events;
            if (events == 0) {
                continue;
            }
            fds[n] = item.fd;
            masks[n] = events;
            if (delivered != null) {
                delivered[n] = item;
            }
            n++;
            if ((item.events & EPOLLET) == 0) {
                item.queued = true;
                set.ready.addLast(item);
            }
        }
        // What did not fit stays at the head of the list for the next wait.
        for (int j = batch.size() - 1; j >= i; j--) {
            set.ready.addFirst(batch.get(j));
        }
        return n;
    }

    // ---------------------------------------------------------------------
    // eventfd and timerfd
    // ---------------------------------------------------------------------

    int eventfdWrite(int fd, long value) {
        File file = descriptors.get(fd);
        if (file == null) {
            return -EBADF;
        }
        if (!(file instanceof EventFd event)) {
            throw new Unmodelled("an eventfd write to a descriptor that is not an eventfd");
        }
        event.count += value;
        wake(event, EPOLLIN);
        return 8;
    }

    /** A successful read clears the counter. An empty counter yields {@code -EAGAIN}. */
    int eventfdRead(int fd) {
        File file = descriptors.get(fd);
        if (file == null) {
            return -EBADF;
        }
        if (!(file instanceof EventFd event)) {
            throw new Unmodelled("an eventfd read from a descriptor that is not an eventfd");
        }
        if (event.count == 0) {
            return -EAGAIN;
        }
        event.count = 0;
        wake(event, EPOLLOUT);
        return 8;
    }

    /** Rearming a timer clears its pending expirations. */
    void timerArm(TimerFd timer) {
        timer.expirations = 0;
    }

    void timerExpire(TimerFd timer) {
        timer.expirations++;
        wake(timer, EPOLLIN);
    }

    // ---------------------------------------------------------------------
    // TCP over loopback
    // ---------------------------------------------------------------------

    /**
     * A new non-blocking connection returns {@code -EINPROGRESS}. The model completes the handshake during the call
     * unless {@code hold} leaves it in {@code SYN_SENT}.
     */
    int connect(int fd, boolean hold) {
        File file = descriptors.get(fd);
        if (file == null) {
            return -EBADF;
        }
        if (!(file instanceof Tcp tcp)) {
            return -ENOTSOCK;
        }
        if (tcp.used) {
            throw new Unmodelled("connect on a socket that was connected before");
        }
        tcp.used = true;
        tcp.state = TcpState.SYN_SENT;
        if (!hold) {
            completeHandshake(tcp);
        }
        return -EINPROGRESS;
    }

    Tcp completeHandshake(Tcp tcp) {
        if (tcp.state != TcpState.SYN_SENT) {
            throw new Unmodelled("a handshake that is not in progress");
        }
        Tcp peer = new Tcp();
        peer.refs = 1;
        peer.state = TcpState.OPEN;
        peer.used = true;
        peer.other = tcp;
        tcp.other = peer;
        tcp.state = TcpState.OPEN;
        wake(tcp, 0);
        return peer;
    }

    void refuseHandshake(Tcp tcp) {
        if (tcp.state != TcpState.SYN_SENT) {
            throw new Unmodelled("a handshake that is not in progress");
        }
        reset(tcp);
    }

    /** Read and clear the pending socket error, as {@code getsockopt(SO_ERROR)} does. */
    int socketError(int fd) {
        File file = descriptors.get(fd);
        if (file == null) {
            return -EBADF;
        }
        if (!(file instanceof Tcp tcp)) {
            return -ENOTSOCK;
        }
        int error = tcp.error;
        tcp.error = 0;
        return error;
    }

    /** A null target discards the bytes. A non-null target needs room for at most {@link #recvReady} bytes. */
    int recv(int fd, byte[] target, int offset, int length) {
        File file = descriptors.get(fd);
        if (file == null) {
            return -EBADF;
        }
        if (!(file instanceof Tcp tcp)) {
            return -ENOTSOCK;
        }
        return tcpRead(tcp, target, offset, length);
    }

    /** A null source sends zeros. A non-null source needs to supply at most {@link #sendRoom} bytes. */
    int send(int fd, byte[] source, int offset, int length) {
        File file = descriptors.get(fd);
        if (file == null) {
            return -EBADF;
        }
        if (!(file instanceof Tcp tcp)) {
            return -ENOTSOCK;
        }
        return tcpWrite(tcp, source, offset, length);
    }

    int sendRoom(int fd, int length) {
        if (!(descriptors.get(fd) instanceof Tcp tcp) || tcp.state != TcpState.OPEN || tcp.other == null) {
            return 0;
        }
        return (int) Math.max(0L, Math.min(length, tcp.other.capacity - tcp.other.unread));
    }

    int recvReady(int fd, int length) {
        return descriptors.get(fd) instanceof Tcp tcp ? (int) Math.min(length, tcp.unread) : 0;
    }

    int tcpRead(Tcp tcp, byte[] target, int offset, int length) {
        if (tcp.unread > 0) {
            int n = (int) Math.min(length, tcp.unread);
            tcp.take(target, offset, n);
            Tcp other = tcp.other;
            if (other != null && other.wantsSpace && other.hasRoom()) {
                other.wantsSpace = false;
                wake(other, EPOLLOUT);
            }
            return n;
        }
        if (tcp.finished) {
            return 0;
        }
        if (tcp.error != 0) {
            int error = tcp.error;
            tcp.error = 0;
            return -error;
        }
        if (tcp.readShut) {
            return 0;
        }
        if (tcp.state == TcpState.CLOSE) {
            return -ENOTCONN;
        }
        return -EAGAIN;
    }

    int tcpWrite(Tcp tcp, byte[] source, int offset, int length) {
        if (tcp.state != TcpState.OPEN) {
            if (tcp.error != 0) {
                int error = tcp.error;
                tcp.error = 0;
                return -error;
            }
            if (tcp.state == TcpState.SYN_SENT) {
                return -EAGAIN;
            }
            return -EPIPE;
        }
        if (tcp.error != 0 || tcp.writeShut) {
            int error = tcp.error;
            tcp.error = 0;
            return error != 0 ? -error : -EPIPE;
        }
        Tcp other = tcp.other;
        long room = other.capacity - other.unread;
        if (room <= 0) {
            tcp.wantsSpace = true;
            return -EAGAIN;
        }
        int n = (int) Math.min(length, room);
        if (n < length) {
            tcp.wantsSpace = true;
        }
        tcp.accepted += n;
        if (other.released || other.state == TcpState.CLOSE) {
            reset(tcp); // Data sent to a closed endpoint triggers a reset.
            return n;
        }
        other.append(source, offset, n);
        wake(other, EPOLLIN);
        return n;
    }

    void tcpShutdownWrite(Tcp tcp) {
        if (tcp.state != TcpState.OPEN || tcp.writeShut) {
            return;
        }
        tcp.writeShut = true;
        if (tcp.other != null) {
            fin(tcp.other);
        }
        wake(tcp, 0);
    }

    void tcpClose(Tcp tcp, boolean abort) {
        if (tcp.released) {
            return;
        }
        tcp.released = true;
        Tcp other = tcp.other;
        if (tcp.state != TcpState.OPEN || other == null) {
            return;
        }
        if (abort || tcp.unread > 0) {
            // Closing a socket with unread bytes resets the peer.
            tcp.discardUnread();
            tcp.state = TcpState.CLOSE;
            reset(other);
        } else if (!tcp.writeShut) {
            tcp.writeShut = true;
            fin(other);
        }
    }

    private static void fin(Tcp tcp) {
        if (tcp.released || tcp.state != TcpState.OPEN) {
            return;
        }
        tcp.readShut = true;
        tcp.finished = true;
        wake(tcp, 0);
    }

    private static void reset(Tcp tcp) {
        if (tcp.released || tcp.state == TcpState.CLOSE) {
            return;
        }
        tcp.error = tcp.state == TcpState.SYN_SENT ? ECONNREFUSED : tcp.readShut ? EPIPE : ECONNRESET;
        tcp.state = TcpState.CLOSE;
        tcp.readShut = true;
        tcp.writeShut = true;
        wake(tcp, 0);
        wake(tcp, EPOLLERR);
    }
}
