/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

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
 *   <li><b>Platform threads</b> use {@link #current}, a thread-local waiter created on the thread's
 *       first wait, so fixed thread pools pay nothing per request. It owns two descriptors (epoll fd and
 *       eventfd). The JVM clears a thread's thread-locals when it exits, so the waiter becomes unreachable
 *       when its thread dies and a {@link Cleaner} releases the descriptors on a later GC cycle. That
 *       release is not prompt: an application that starts a new platform thread per request holds two
 *       descriptors per dead thread until the next GC. Use a thread pool or virtual threads.</li>
 *   <li><b>Virtual threads</b> use {@link SharedWaiters#acquire()}/{@link #releaseShared()}, a small pool, for the
 *       bounded fast wait in {@link EpollChannel} (a thread-local would mean descriptors per virtual thread).
 *       These own a third descriptor, a timerfd. At most {@link #MAX_SHARED_WAITERS} are ever created; a
 *       caller that finds none free gets {@code null} and parks for the reactor instead.</li>
 * </ul>
 *
 * <p>Each wait needs an epoll set with only one socket. If {@link #remove} fails, the old socket can still
 * report events. The next {@link #add} replaces the set.
 *
 * <p>Closing a socket descriptor does not wake a blocked waiter. {@link EpollChannel#close()} wakes the waiter
 * through its eventfd. A kick can arrive after its wait ends. A wait that receives a kick without a socket event
 * returns {@link #KICKED} so the caller can check its channel. The timerfd gives {@link #awaitNanos}
 * sub-millisecond timeouts.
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

    private final EpollKernel kernel;
    private final Resources resources;
    private final int evfd;
    private final int tfd; // -1 when this waiter has no timerfd
    // True from before add() registers a socket until remove() succeeds. Only the thread that uses the
    // waiter accesses this flag.
    private boolean mayHoldSocket;
    private SharedWaiters pool; // Set once before the first borrower receives this waiter.

    private EpollKernelWaiter(EpollKernel kernel, Resources resources) {
        this.kernel = kernel;
        this.resources = resources;
        this.evfd = resources.eventFd.intValue();
        this.tfd = resources.timerFd == null ? -1 : resources.timerFd.intValue();
    }

    /**
     * Allocate a waiter and hand its native resources to the cleaner. If any step fails, including the
     * cleaner registration, every resource acquired so far is released before the failure propagates.
     */
    private static EpollKernelWaiter create(EpollKernel kernel, boolean withTimer) throws IOException {
        Resources resources;
        try {
            resources = new Resources(kernel, withTimer);
        } catch (RuntimeException e) {
            // Netty reports a failed epoll_create/eventfd/timerfd (for example EMFILE) as an unchecked
            // ChannelException. Callers handle I/O failures as IOException, which closes the exchange.
            throw new IOException("Failed to allocate an epoll kernel waiter", e);
        }
        boolean registered = false;
        try {
            EpollKernelWaiter waiter = new EpollKernelWaiter(kernel, resources);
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
    static EpollKernelWaiter current(EpollKernel kernel) throws IOException {
        EpollKernelWaiter w = CURRENT.get();
        // A test thread can switch kernels. The cleaner releases the old waiter's descriptors.
        if (w == null || w.kernel != kernel) {
            w = create(kernel, false);
            CURRENT.set(w);
        }
        return w;
    }

    /**
     * One runtime shares these waiters across virtual threads. The cleaner releases their descriptors
     * when the waiters become unreachable, even if the runtime closed earlier.
     */
    static final class SharedWaiters {
        private final EpollKernel kernel;
        // Includes reservations for allocations in progress.
        private final AtomicInteger created = new AtomicInteger();
        // The fixed slots let borrowers return a waiter without allocating memory.
        private final AtomicReferenceArray<EpollKernelWaiter> idle = new AtomicReferenceArray<>(MAX_SHARED_WAITERS);

        SharedWaiters(EpollKernel kernel) {
            this.kernel = kernel;
        }

        /**
         * Pair each successful acquisition with {@link EpollKernelWaiter#releaseShared()}.
         *
         * @return a waiter, or {@code null} if the pool is full or allocation fails with an I/O error
         */
        EpollKernelWaiter acquire() {
            for (int i = 0; i < MAX_SHARED_WAITERS; i++) {
                EpollKernelWaiter w = idle.get(i);
                if (w != null && idle.compareAndSet(i, w, null)) {
                    return w;
                }
            }
            // Reserve capacity before allocation so concurrent callers cannot exceed the limit.
            if (created.incrementAndGet() > MAX_SHARED_WAITERS) {
                created.decrementAndGet();
                return null;
            }
            EpollKernelWaiter waiter = null;
            try {
                waiter = create(kernel, true);
                waiter.pool = this;
            } catch (IOException e) {
                // The caller can park for the reactor if the kernel cannot allocate a waiter.
            } finally {
                if (waiter == null) {
                    created.decrementAndGet();
                }
            }
            return waiter;
        }

        private void release(EpollKernelWaiter waiter) {
            for (int i = 0; i < MAX_SHARED_WAITERS; i++) {
                if (idle.get(i) == null && idle.compareAndSet(i, null, waiter)) {
                    return;
                }
            }
            throw new IllegalStateException("no free slot for a pooled epoll waiter");
        }

        int created() {
            return created.get();
        }
    }

    /** Clear the channel's waiter slot before returning the waiter to the pool. */
    void releaseShared() {
        pool.release(this);
    }

    /**
     * Register {@code fd} in this set for one wait. Callers hold the channel's fd lock while calling this so
     * the fd number cannot be released and recycled underneath the {@code epoll_ctl}.
     *
     * @param fd the socket fd
     * @param interest level-triggered interest flags ({@code EPOLLIN | EPOLLRDHUP} or {@code EPOLLOUT})
     * @throws IOException if the waiter cannot replace the previous set or register {@code fd}
     */
    void add(int fd, int interest) throws IOException {
        if (mayHoldSocket) {
            rebuild();
        }
        // Mark the set before registration. If the call throws, the next add() must assume the set holds the socket.
        mayHoldSocket = true;
        resources.poller.add(fd, interest);
    }

    /**
     * Remove the socket from the epoll set after a wait.
     *
     * <p>Between {@code fork} and {@code exec}, a child can hold a copy of the socket descriptor.
     * If the parent closes its descriptor, the copy keeps the socket and its epoll entry alive.
     * {@code EPOLL_CTL_DEL} cannot remove that entry using the parent's old descriptor number.
     * Each event identifies the socket only by descriptor number. The waiter could mistake a stale event
     * for readiness on its next socket.
     */
    void remove(int fd) {
        try {
            resources.poller.remove(fd);
            mayHoldSocket = false;
        } catch (IOException e) {
            // The next add() replaces the set after any removal failure.
        }
    }

    /**
     * Replace the set because the old descriptor number may no longer identify its socket.
     * Close the old set first to free a descriptor for its replacement.
     * Reuse the eventfd so the new set sees kicks that arrive before or during the rebuild.
     * If replacement fails, the next {@link #add} tries again.
     */
    private void rebuild() throws IOException {
        resources.poller.close(); // A retry closes this set again. Poller.close() permits that.
        EpollKernel.Poller fresh;
        try {
            fresh = kernel.newPoller(tfd == -1 ? 2 : 3);
        } catch (RuntimeException e) {
            throw new IOException("Failed to replace the epoll set of a kernel waiter", e);
        }
        boolean adopted = false;
        try {
            fresh.add(evfd, EpollKernel.EPOLLIN);
            if (tfd != -1) {
                fresh.add(tfd, EpollKernel.EPOLLIN | EpollKernel.EPOLLET);
            }
            resources.poller = fresh;
            adopted = true;
        } finally {
            if (!adopted) {
                fresh.close();
            }
        }
        mayHoldSocket = false;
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
            n = resources.poller.await(timeoutMs);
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
            n = resources.poller.awaitNanos(resources.timerFd, (int) nanos);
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
        EpollKernel.Poller poller = resources.poller;
        for (int i = 0; i < n; i++) {
            int fd = poller.fd(i);
            if (fd == evfd) {
                kernel.eventFdRead(evfd);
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
            kernel.eventFdWrite(evfd, 1L);
        } finally {
            // The cleaner closes evfd once this waiter is unreachable. Without the fence the JIT may treat
            // the waiter as dead after the field load above, while the native write is still in flight.
            Reference.reachabilityFence(this);
        }
    }

    /** Native resources, released by the cleaner. Must not reference the owning waiter. */
    private static final class Resources implements Runnable {
        // The cleaner must see the last poller the waiter installed.
        volatile EpollKernel.Poller poller;
        final EpollKernel.Descriptor eventFd;
        final EpollKernel.Descriptor timerFd; // null for thread-local waiters

        Resources(EpollKernel kernel, boolean withTimer) throws IOException {
            EpollKernel.Poller ep = null;
            EpollKernel.Descriptor ev = null;
            EpollKernel.Descriptor tm = null;
            boolean ok = false;
            try {
                ep = kernel.newPoller(withTimer ? 3 : 2); // Allow one event per socket, eventfd, and optional timerfd.
                ev = kernel.newEventFd();
                // Level-triggered: a kick stays visible until the owner drains it, so a kick delivered just
                // before the owner enters epoll_wait is never lost.
                ep.add(ev.intValue(), EpollKernel.EPOLLIN);
                if (withTimer) {
                    tm = kernel.newTimerFd();
                    // Edge-triggered like netty's event loop registers it: one event per expiry, re-armed
                    // per wait.
                    ep.add(tm.intValue(), EpollKernel.EPOLLIN | EpollKernel.EPOLLET);
                }
                ok = true;
            } finally {
                if (!ok) {
                    if (ep != null) {
                        ep.close();
                    }
                    closeQuietly(ev);
                    closeQuietly(tm);
                }
            }
            this.poller = ep;
            this.eventFd = ev;
            this.timerFd = tm;
        }

        /** Cleaner action: runs at most once, after the owning waiter became unreachable. */
        @Override
        public void run() {
            release();
        }

        void release() {
            poller.close();
            closeQuietly(eventFd);
            closeQuietly(timerFd);
        }

        private static void closeQuietly(EpollKernel.Descriptor fd) {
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
