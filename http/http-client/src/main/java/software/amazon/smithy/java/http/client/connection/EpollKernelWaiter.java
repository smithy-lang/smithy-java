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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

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
 * <p>Two ownership models serve the two kinds of caller:
 * <ul>
 *   <li><b>Platform threads</b> use {@link #current()}, a thread-local waiter created on the thread's
 *       first wait, so fixed thread pools pay nothing per request. It owns two descriptors (epoll fd and
 *       eventfd). The JVM clears a thread's thread-locals when it exits, so the waiter becomes unreachable
 *       when its thread dies and a {@link Cleaner} releases the descriptors on a later GC cycle. That
 *       release is not prompt: an application that starts a new platform thread per request holds two
 *       descriptors per dead thread until the next GC. Use a thread pool or virtual threads.</li>
 *   <li><b>Virtual threads</b> use {@link #acquireShared()}/{@link #releaseShared()}, a small pool, for the
 *       bounded fast wait in {@link EpollChannel} (a thread-local would mean descriptors per virtual thread).
 *       These own a third descriptor, a timerfd. At most {@link #MAX_SHARED_WAITERS} are ever created; a
 *       caller that finds none free gets {@code null} and parks for the reactor instead.</li>
 * </ul>
 *
 * <p>A wait is {@code epoll_ctl(ADD)}, {@code epoll_wait}, {@code epoll_ctl(DEL)}: the socket is registered
 * only for the duration of one wait so a waiter can serve many connections without stale registrations
 * producing spurious readiness. The eventfd is permanently registered so that {@link EpollChannel#close()}
 * can {@link #kick()} a waiter out of the kernel: closing a socket fd silently removes it from every epoll
 * set without waking anyone blocked on that set. A kick can arrive late, after the wait it was meant for has
 * ended, so {@link #await} and {@link #awaitNanos} report a kick separately from socket readiness and the
 * caller decides whether it applies. The timerfd gives {@link #awaitNanos} sub-millisecond bounds, which
 * {@code epoll_wait}'s millisecond timeout cannot.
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

    /**
     * Cap on pooled waiters (three descriptors each). One less than the number of processors, which is the
     * default carrier parallelism, so that bounded waits can never pin every carrier at once.
     */
    static final int MAX_SHARED_WAITERS = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);

    private static final Cleaner CLEANER = Cleaner.create();
    private static final ThreadLocal<EpollKernelWaiter> CURRENT = new ThreadLocal<>();
    // Pooled waiters created so far. They are never released, so this only grows, up to the cap.
    private static final AtomicInteger SHARED_WAITERS = new AtomicInteger();
    // Idle pooled waiters. A fixed array of slots, so taking and returning a waiter allocates nothing and
    // cannot fail. Slots fill from index 0, so the same few cache-warm waiters are reused first.
    private static final AtomicReferenceArray<EpollKernelWaiter> SHARED =
            new AtomicReferenceArray<>(MAX_SHARED_WAITERS);

    private final Resources resources;
    private final int evfd;
    private final int tfd; // -1 when this waiter has no timerfd

    private EpollKernelWaiter(Resources resources) {
        this.resources = resources;
        this.evfd = resources.eventFd.intValue();
        this.tfd = resources.timerFd == null ? -1 : resources.timerFd.intValue();
    }

    /**
     * Allocate a waiter and hand its native resources to the cleaner. If any step fails, including the
     * cleaner registration, every resource acquired so far is released before the failure propagates.
     */
    private static EpollKernelWaiter create(boolean withTimer) throws IOException {
        Resources resources;
        try {
            resources = new Resources(withTimer);
        } catch (RuntimeException e) {
            // Netty reports a failed epoll_create/eventfd/timerfd (for example EMFILE) as an unchecked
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
            w = create(false);
            CURRENT.set(w);
        }
        return w;
    }

    /**
     * Take a pooled waiter for one wait (virtual-thread callers). Pair with {@link #releaseShared()}.
     *
     * @return a waiter, or {@code null} if all {@link #MAX_SHARED_WAITERS} are in use or one cannot be
     *     created; the bounded wait is speculative, so the caller then parks for the reactor
     */
    static EpollKernelWaiter acquireShared() {
        for (int i = 0; i < MAX_SHARED_WAITERS; i++) {
            EpollKernelWaiter w = SHARED.get(i);
            if (w != null && SHARED.compareAndSet(i, w, null)) {
                return w;
            }
        }
        // Reserve one unit of the cap, and give it back unless the waiter really exists afterwards. This
        // covers an Error from the allocation as well as an IOException.
        if (SHARED_WAITERS.incrementAndGet() > MAX_SHARED_WAITERS) {
            SHARED_WAITERS.decrementAndGet();
            return null;
        }
        EpollKernelWaiter created = null;
        try {
            created = create(true);
        } catch (IOException e) {
            // Out of descriptors or epoll watches; fall through and return null.
        } finally {
            if (created == null) {
                SHARED_WAITERS.decrementAndGet();
            }
        }
        return created;
    }

    /** Return a pooled waiter. The caller must have unpublished it from its channel first. */
    void releaseShared() {
        for (int i = 0; i < MAX_SHARED_WAITERS; i++) {
            if (SHARED.get(i) == null && SHARED.compareAndSet(i, null, this)) {
                return;
            }
        }
        // Unreachable: at most MAX_SHARED_WAITERS waiters exist, so a returning waiter always finds a slot.
        throw new IllegalStateException("no free slot for a pooled epoll waiter");
    }

    /** Number of pooled waiters created so far; exposed for tests. */
    static int sharedWaiterCount() {
        return SHARED_WAITERS.get();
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

    /**
     * Like {@link #await(int)} but with a sub-millisecond bound enforced by this waiter's timerfd. Only
     * pooled waiters have one.
     *
     * @param nanos maximum time to block; must be positive and below one second
     * @return {@link #SOCKET}, {@link #KICKED} or {@link #TIMEOUT}
     */
    int awaitNanos(long nanos) throws IOException {
        int n;
        try {
            n = EpollAccess.epollWait(resources.epollFd, resources.events, resources.timerFd, 0, (int) nanos);
        } catch (RuntimeException e) {
            // Netty reports a failed timerfd_settime as an unchecked ChannelException. Callers handle I/O
            // failures as IOException.
            throw new IOException("Bounded epoll_wait failed on a kernel waiter", e);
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
            } else if (fd != tfd) {
                result = SOCKET;
            }
            // The timerfd is edge-triggered and re-armed by the next bounded wait; nothing to read.
        }
        return result;
    }

    /**
     * Wake the thread blocked in {@link #await}/{@link #awaitNanos}, if any. Safe to call from any thread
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
        final FileDescriptor timerFd; // null for thread-local waiters
        final EpollEventArray events;

        Resources(boolean withTimer) throws IOException {
            FileDescriptor ep = null;
            FileDescriptor ev = null;
            FileDescriptor tm = null;
            EpollEventArray arr;
            boolean ok = false;
            try {
                ep = EpollAccess.newEpollCreate();
                ev = EpollAccess.newEventFd();
                // Level-triggered: a kick stays visible until the owner drains it, so a kick delivered just
                // before the owner enters epoll_wait is never lost.
                EpollAccess.epollCtlAdd(ep.intValue(), ev.intValue(), EpollAccess.EPOLLIN);
                if (withTimer) {
                    tm = EpollAccess.newTimerFd();
                    // Edge-triggered like netty's event loop registers it: one event per expiry, re-armed
                    // per wait.
                    EpollAccess.epollCtlAdd(ep.intValue(), tm.intValue(), EpollAccess.EPOLLIN | EpollAccess.EPOLLET);
                }
                // Allocated last, so a failure here (including an Error) has no array to free.
                arr = EpollAccess.newEventArray(withTimer ? 3 : 2); // the socket, the eventfd, the timerfd
                ok = true;
            } finally {
                if (!ok) {
                    closeQuietly(ep);
                    closeQuietly(ev);
                    closeQuietly(tm);
                }
            }
            this.epollFd = ep;
            this.eventFd = ev;
            this.timerFd = tm;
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
            closeQuietly(timerFd);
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
