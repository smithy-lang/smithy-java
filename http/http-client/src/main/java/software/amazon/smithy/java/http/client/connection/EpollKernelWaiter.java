/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import io.netty.channel.epoll.EpollAccess;
import io.netty.channel.epoll.EpollEventArray;
import io.netty.channel.unix.FileDescriptor;
import java.io.IOException;
import java.lang.ref.Cleaner;
import java.lang.ref.Reference;

/**
 * A single-socket epoll set that lets the calling thread sleep in the kernel until one socket is ready, the
 * way a blocking {@code recv(2)} would.
 *
 * <p>{@link EpollChannel} normally parks a waiting thread and relies on the shared {@link EpollReactor}
 * poller to observe readiness and unpark it. That hand-off is what makes the design friendly to virtual
 * threads, but for a platform thread it costs two context switches, a futex wake and a poller thread that
 * burns CPU on every event: on a loopback request/response benchmark it measured roughly 6 us of CPU per
 * request, a quarter of a small request, with the poller thread alone accounting for about 17% of all CPU
 * samples. A platform thread can instead block in {@code epoll_wait} on its own set and be woken by the
 * kernel directly, with no second thread involved. Under concurrency this also removes the poller as a
 * serialization point: every waiting thread is woken by the kernel independently, and nothing is shared
 * between threads on the wait path.
 *
 * <p>Each platform thread owns one waiter ({@link #current()}), created on the thread's first wait, so
 * fixed thread pools pay nothing per request. A waiter holds two descriptors: an epoll fd and an eventfd.
 * The JVM clears a thread's thread-locals when it exits, so the waiter becomes unreachable when its thread
 * dies and a {@link Cleaner} releases the descriptors on a later GC cycle. That release is not prompt: an
 * application that starts a new platform thread per request holds two descriptors per dead thread until the
 * next GC. Use a thread pool or virtual threads.
 *
 * <p>A wait is {@code epoll_ctl(ADD)}, {@code epoll_wait}, {@code epoll_ctl(DEL)}: the socket is registered
 * only for the duration of one wait so a waiter can serve many connections without stale registrations
 * producing spurious readiness. The eventfd is permanently registered so that {@link EpollChannel#close()}
 * can {@link #kick()} a waiter out of the kernel: closing a socket fd silently removes it from every epoll
 * set without waking anyone blocked on that set. A kick can arrive late, after the wait it was meant for has
 * ended, so {@link #await} reports a kick separately from socket readiness and the caller decides whether
 * it applies.
 *
 * <p>A thread blocked here is not woken by {@link Thread#interrupt()}. {@link EpollChannel} therefore waits
 * in bounded slices and checks the interrupt flag between them.
 */
final class EpollKernelWaiter {

    /** The wait ended because its time bound expired. */
    static final int TIMEOUT = 0;
    /** The wait ended only because of a {@link #kick()}; the socket did not report an event. */
    static final int KICKED = 1;
    /** The registered socket reported an event (readiness, error or hangup). */
    static final int SOCKET = 2;

    private static final Cleaner CLEANER = Cleaner.create();
    private static final ThreadLocal<EpollKernelWaiter> CURRENT = new ThreadLocal<>();

    private final Resources resources;
    private final int evfd;

    private EpollKernelWaiter(Resources resources) {
        this.resources = resources;
        this.evfd = resources.eventFd.intValue();
    }

    /**
     * Allocate a waiter and hand its native resources to the cleaner. If any step fails, including the
     * cleaner registration, every resource acquired so far is released before the failure propagates.
     */
    private static EpollKernelWaiter create() throws IOException {
        Resources resources;
        try {
            resources = new Resources();
        } catch (RuntimeException e) {
            // Netty reports a failed epoll_create or eventfd (for example EMFILE) as an unchecked
            // ChannelException. Callers handle I/O failures as IOException, which closes the exchange.
            throw new IOException("Failed to allocate an epoll kernel waiter", e);
        }
        boolean registered = false;
        try {
            EpollKernelWaiter waiter = new EpollKernelWaiter(resources);
            CLEANER.register(waiter, resources);
            registered = true;
            return waiter;
        } finally {
            if (!registered) {
                resources.release();
            }
        }
    }

    /**
     * The waiter owned by the current platform thread, created on first use. Not for virtual threads.
     *
     * @throws IOException if the waiter's descriptors cannot be allocated
     */
    static EpollKernelWaiter current() throws IOException {
        EpollKernelWaiter w = CURRENT.get();
        if (w == null) {
            w = create();
            CURRENT.set(w);
        }
        return w;
    }

    /**
     * Register {@code fd} in this set for one wait. Callers hold the channel's fd lock while calling this so
     * the fd number cannot be released and recycled underneath the {@code epoll_ctl}.
     *
     * @param fd the socket fd
     * @param interest level-triggered interest flags ({@code EPOLLIN | EPOLLRDHUP} or {@code EPOLLOUT})
     */
    void add(int fd, int interest) throws IOException {
        EpollAccess.epollCtlAdd(resources.epollFd.intValue(), fd, interest);
    }

    /**
     * Remove {@code fd} after a wait. Failures are ignored: a concurrently closed socket has already been
     * dropped from the set by the kernel, which is exactly the state this call wants to reach.
     */
    void remove(int fd) {
        try {
            EpollAccess.epollCtlDel(resources.epollFd.intValue(), fd);
        } catch (IOException ignore) {
            // fd already closed (and thus removed) or never added because the channel closed first.
        }
    }

    /**
     * Block in the kernel until the registered socket reports an event, this waiter is {@link #kick()}ed,
     * or the timeout elapses.
     *
     * @param timeoutMs maximum time to block in milliseconds; {@code -1} waits indefinitely
     * @return {@link #SOCKET}, {@link #KICKED} or {@link #TIMEOUT}; a socket event wins over a kick that
     *     arrives in the same batch
     */
    int await(int timeoutMs) throws IOException {
        int n;
        try {
            n = EpollAccess.epollWait(resources.epollFd, resources.events, timeoutMs);
        } catch (RuntimeException e) {
            throw new IOException("epoll_wait failed on a kernel waiter", e);
        }
        return drain(n);
    }

    /** Consume a kick if present and classify the batch. */
    private int drain(int n) {
        int result = TIMEOUT;
        EpollEventArray events = resources.events;
        for (int i = 0; i < n; i++) {
            int fd = EpollAccess.fd(events, i);
            if (fd == evfd) {
                EpollAccess.eventFdRead(evfd); // the read resets the counter to zero
                if (result == TIMEOUT) {
                    result = KICKED;
                }
            } else {
                result = SOCKET;
            }
        }
        return result;
    }

    /**
     * Wake the thread blocked in {@link #await}, if any. Safe to call from any thread
     * that holds a reference to this waiter. A kick that lands after the wait it was meant for has ended is
     * reported as {@link #KICKED} by the next wait on this waiter, whose caller ignores it unless its own
     * channel is closed.
     */
    void kick() {
        try {
            EpollAccess.eventFdWrite(evfd, 1L);
        } finally {
            // The cleaner closes evfd once this waiter is unreachable. Without the fence the JIT may treat
            // the waiter as dead after the field load above, while the native write is still in flight.
            Reference.reachabilityFence(this);
        }
    }

    /** Native resources, released by the cleaner. Must not reference the owning waiter. */
    private static final class Resources implements Runnable {
        final FileDescriptor epollFd;
        final FileDescriptor eventFd;
        final EpollEventArray events;

        Resources() throws IOException {
            FileDescriptor ep = null;
            FileDescriptor ev = null;
            EpollEventArray arr;
            boolean ok = false;
            try {
                ep = EpollAccess.newEpollCreate();
                ev = EpollAccess.newEventFd();
                // Level-triggered: a kick stays visible until the owner drains it, so a kick delivered just
                // before the owner enters epoll_wait is never lost.
                EpollAccess.epollCtlAdd(ep.intValue(), ev.intValue(), EpollAccess.EPOLLIN);
                // Allocated last, so a failure here (including an Error) has no array to free.
                arr = EpollAccess.newEventArray(2); // the socket under wait and the eventfd
                ok = true;
            } finally {
                if (!ok) {
                    closeQuietly(ep);
                    closeQuietly(ev);
                }
            }
            this.epollFd = ep;
            this.eventFd = ev;
            this.events = arr;
        }

        /** Cleaner action: runs at most once, after the owning waiter became unreachable. */
        @Override
        public void run() {
            release();
        }

        void release() {
            closeQuietly(epollFd);
            closeQuietly(eventFd);
            EpollAccess.free(events);
        }

        private static void closeQuietly(FileDescriptor fd) {
            if (fd != null) {
                try {
                    fd.close();
                } catch (IOException ignore) {
                    // best effort
                }
            }
        }
    }
}
