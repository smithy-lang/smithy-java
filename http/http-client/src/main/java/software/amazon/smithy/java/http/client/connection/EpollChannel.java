/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import io.netty.util.Timeout;
import io.netty.util.Timer;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * A single TCP connection with a <b>blocking API</b> ({@link #readAddress}/{@link #writeAddress}) over a
 * non-blocking epoll socket in an {@link EpollRuntime}.
 *
 * <p>Two wait strategies share the same socket and I/O loops, chosen per call from the kind of thread
 * making it:
 * <ul>
 *   <li><b>Virtual threads</b> park and are unparked by the shared {@link EpollReactor} poller, which
 *       watches the fd through an edge-triggered registration made lazily on the first such wait. This
 *       keeps carriers free while a request waits on the network. Before it parks, a reader first waits
 *       in the kernel for a short bounded time, which serves a peer that answers quickly without the
 *       poller.</li>
 *   <li><b>Platform threads</b> sleep in the kernel on a private single-socket epoll set
 *       ({@link EpollKernelWaiter}) and are woken by the kernel directly, like a blocking {@code recv}.
 *       This avoids the poller hand-off (two context switches, a futex wake and poller CPU per event) and
 *       the per-read watchdog; a connection used only from platform threads never involves the poller.</li>
 * </ul>
 *
 * <p>This class is package-private and instantiated only when the epoll transport backend is enabled and
 * {@link EpollRuntime#isAvailable()} is true.
 */
final class EpollChannel {

    // Sentinel returned by the guarded syscall helpers when the channel was closed before the syscall
    // could run under the fd lock. Distinct from any recv/send/writev result (which are >= -1), so the
    // I/O loops route it back to their top-of-loop closed handling instead of treating it as data/EOF.
    private static final int CLOSED = -2;

    private final EpollRuntime runtime;
    private final EpollKernel kernel;
    private final EpollKernel.Sock socket;
    private final int fd;
    private final int baseFlags; // EPOLLIN | EPOLLET | EPOLLRDHUP
    // Shared wheel-timer watchdog for read deadlines (the SAME one the NIO SSLEngineTransport path
    // uses). On the hot read path we park UNTIMED and let a one-shot wheel timeout close the channel
    // if the deadline passes, an O(1) bucket arm/cancel per read. This deliberately avoids
    // LockSupport.parkNanos, which arms a JDK DelayScheduler timer entry per read (a measurable
    // cross-thread signal/unpark tax that the NIO path does not pay). The connection pool always supplies
    // a timer; a channel without one is not a supported production configuration.
    private final Timer readTimer;

    // One read and one write may run at a time. The state below that is kept per direction (the parked
    // thread, the readiness flag, the armed watchdog, the EPOLLOUT interest) has room for one caller only.
    // A second caller in the same direction therefore waits here until the first has finished; before, it
    // overwrote the first caller's slot, and close() or the reactor then woke only one of the two. Reads
    // and writes use separate locks and so stay full duplex. close() takes neither, so it can always wake
    // the running operation, and each waiting one then sees the close as it takes the lock. ReentrantLock, not a monitor, so a waiting virtual thread does not pin.
    private final ReentrantLock readOpLock = new ReentrantLock();
    private final ReentrantLock writeOpLock = new ReentrantLock();

    // Read-direction park state.
    private volatile Thread reader;
    private volatile boolean readReady;
    // Write-direction park state.
    private volatile Thread writer;
    private volatile boolean writeReady;

    // Lifecycle. OPEN until the first close wins the transition; that close also decides why the channel
    // closed, so a read timeout that loses the race cannot relabel an ordinary close, or the reverse. A
    // positive value means a read deadline expired and holds its duration in milliseconds, for the
    // exception message.
    private static final int OPEN = 0;
    private static final int CLOSED_NORMALLY = -1;
    private volatile int closeState = OPEN;
    private static final AtomicIntegerFieldUpdater<EpollChannel> CLOSE_STATE =
            AtomicIntegerFieldUpdater.newUpdater(EpollChannel.class, "closeState");
    // The read whose watchdog is armed, or 0. The watchdog callback and the read that armed it both try to
    // move this from the read's id back to 0, and exactly one succeeds. If the callback wins, it closes the
    // channel and the read reports a timeout, even with data in hand. If the read wins, a callback that
    // runs late does nothing, so it cannot close a channel that a later exchange is already using.
    private volatile long armedRead;
    private static final AtomicLongFieldUpdater<EpollChannel> ARMED_READ =
            AtomicLongFieldUpdater.newUpdater(EpollChannel.class, "armedRead");
    private static final AtomicLong WATCH_IDS = new AtomicLong();

    private volatile boolean epollOutArmed;
    // Serializes arming and disarming EPOLLOUT with the deregistration in close(). See disarmEpollOut for
    // the race it closes. (The registration in connect() runs before the channel is shared.)
    private final ReentrantLock registrationLock = new ReentrantLock();
    // Reactor registration is lazy: only a virtual thread about to park needs the poller to watch this fd.
    // Written under registrationLock; volatile so the wait paths can skip the lock when already registered.
    private volatile boolean registered;

    // Kernel-wait state: the waiter a thread is blocked on in the kernel, per direction, published so that
    // close() can kick it out of epoll_wait. The direction locks allow one reader and one writer, so one
    // slot per direction is enough. A connect uses the writer slot. See EpollKernelWaiter.
    private volatile EpollKernelWaiter readerWaiter;
    private volatile EpollKernelWaiter writerWaiter;

    // A thread in a kernel wait is not woken by Thread.interrupt(), so a platform thread waits in slices of
    // this length and checks the interrupt flag after each one. An idle wait therefore wakes ten times a
    // second. Not final so a test can lengthen it to prove that close() wakes a waiter by kicking it.
    private int kernelWaitSliceMs = 100;

    // Virtual-thread fast wait. A virtual thread that finds no data may first sleep in the kernel on its
    // carrier for at most fastWaitNanos (0 disables) before parking for the reactor; the whole park/poller/
    // scheduler hand-off (measured at ~10 us of CPU per request) is skipped whenever the peer answers within
    // the bound. The wait is only attempted while the EWMA of observed readiness latency is within the bound.
    // The EWMA is smoothed (7/8 old, 1/8 new, samples capped at four bounds), so a connection that has been
    // fast needs a few slow replies in a row, not one, before it stops trying the bounded wait. These
    // fields are only touched by the reader, under readOpLock.
    private final long fastWaitNanos;
    private long readinessEwmaNanos;
    private boolean fastWaitBroken; // the bounded wait failed with an I/O error once; do not try again
    // Upper limit for fastWaitNanos (just under one second). Keeps the timerfd arguments, which take the
    // bound as nanoseconds below one second, and the EWMA arithmetic in range.
    private static final long MAX_FAST_WAIT_NANOS = 999_999_999L;
    // Consecutive reads that did not need the reactor (served by the bounded wait, or by a platform
    // thread's kernel wait). Once a connection has parked even once it is registered with the reactor, and
    // the poller then wakes (and burns CPU) for every byte it receives even while no reader depends on
    // it. After this many such reads in a row the registration is dropped; the next park re-registers, so
    // a connection pays at most one epoll_ctl pair per transition.
    private static final int REGISTRATION_RELEASE_THRESHOLD = 16;
    private int reactorFreeStreak;

    // Wait-path counters for tests. Each counts the entry into one specific kind of wait, and is written
    // only by the thread that holds that direction's lock.
    private volatile long readKernelWaits; // platform reads that registered with their kernel waiter
    private volatile long writeKernelWaits; // platform writes and connects that did
    private volatile long fastWaitSocketWakes; // bounded waits that ended on a socket event
    private volatile long readParks; // reactor parks entered by a reader
    private static final AtomicLongFieldUpdater<EpollChannel> READ_KERNEL_WAITS =
            AtomicLongFieldUpdater.newUpdater(EpollChannel.class, "readKernelWaits");
    private static final AtomicLongFieldUpdater<EpollChannel> WRITE_KERNEL_WAITS =
            AtomicLongFieldUpdater.newUpdater(EpollChannel.class, "writeKernelWaits");
    private static final AtomicLongFieldUpdater<EpollChannel> FAST_WAIT_SOCKET_WAKES =
            AtomicLongFieldUpdater.newUpdater(EpollChannel.class, "fastWaitSocketWakes");
    private static final AtomicLongFieldUpdater<EpollChannel> READ_PARKS =
            AtomicLongFieldUpdater.newUpdater(EpollChannel.class, "readParks");

    // Guards the file descriptor against the close/syscall race. Every fd syscall (recv/send/writev)
    // runs under the read lock; close() takes the write lock before calling socket.close(). This
    // establishes the invariant that socket.close() happens-after the last in-flight syscall and that no
    // new syscall starts once the fd has been released to the kernel. Without it, a syscall that has
    // already passed the `closed` check could run recv(2)/send(2) on the raw fd number after close()
    // released it and the kernel handed that number to another connection, reading or writing the wrong
    // socket (cross-connection data disclosure on a TLS transport). Reads and writes hold the lock only
    // around the non-blocking syscall itself (never across a park), so a reader and writer still proceed
    // concurrently and close() never waits on a parked thread.
    private final ReentrantReadWriteLock fdLock = new ReentrantReadWriteLock();

    private EpollChannel(EpollRuntime runtime, EpollKernel.Sock socket, Timer readTimer, long fastWaitNanos) {
        this.runtime = runtime;
        this.kernel = runtime.kernel();
        this.socket = socket;
        this.readTimer = readTimer;
        this.fastWaitNanos = Math.min(MAX_FAST_WAIT_NANOS, Math.max(0L, fastWaitNanos));
        this.fd = socket.intValue();
        this.baseFlags = EpollKernel.EPOLLIN | EpollKernel.EPOLLET | EpollKernel.EPOLLRDHUP;
    }

    // ---------------------------------------------------------------------
    // Factory
    // ---------------------------------------------------------------------

    /** Bound of the virtual-thread kernel fast wait used by production connections. Not configurable. */
    static final long DEFAULT_FAST_WAIT_NANOS = 50_000L;

    /**
     * Connect with the default virtual-thread fast wait ({@link #DEFAULT_FAST_WAIT_NANOS}).
     *
     * @see #connect(EpollRuntime, InetSocketAddress, int, SocketOptions, Timer, long)
     */
    static EpollChannel connect(
            EpollRuntime runtime,
            InetSocketAddress remote,
            int connectTimeoutMs,
            SocketOptions options,
            Timer readTimer
    ) throws IOException {
        return connect(runtime, remote, connectTimeoutMs, options, readTimer, DEFAULT_FAST_WAIT_NANOS);
    }

    /**
     * Open a fresh non-blocking stream socket, apply socket options, and connect (waiting until writable
     * if the kernel returns EINPROGRESS).
     *
     * @param runtime the shared epoll runtime
     * @param remote the resolved remote address to connect to
     * @param connectTimeoutMs connect deadline in milliseconds; {@code 0} means wait indefinitely
     * @param options socket options to apply before connecting
     * @param readTimer shared wheel timer for virtual-thread read deadlines, or null
     * @param fastWaitNanos bound of the virtual-thread kernel fast wait, {@code 0} to disable it
     */
    static EpollChannel connect(
            EpollRuntime runtime,
            InetSocketAddress remote,
            int connectTimeoutMs,
            SocketOptions options,
            Timer readTimer,
            long fastWaitNanos
    ) throws IOException {
        // The deadline starts on entry, so socket set-up counts against it.
        boolean timed = connectTimeoutMs > 0;
        long deadline = timed ? System.nanoTime() + (long) connectTimeoutMs * 1_000_000L : 0L;
        EpollKernel.Sock socket = runtime.kernel().newSocket();
        EpollChannel ch = null;
        boolean ok = false;
        try {
            options.applyTo(socket);
            ch = new EpollChannel(runtime, socket, readTimer, fastWaitNanos);
            // Reactor registration is deferred to the first virtual-thread wait (see ensureRegistered), so
            // a connection driven only from platform threads never wakes the poller. Reject an fd the
            // reactor could not register now, before any request is sent on it, instead of failing a later
            // virtual-thread wait in the middle of an exchange.
            runtime.checkRegistrable(ch.fd);
            ch.doConnect(remote, timed, deadline);
            ok = true;
            return ch;
        } finally {
            if (!ok) {
                if (ch != null) {
                    ch.close(); // deregisters if registered, and releases the socket
                } else {
                    try {
                        socket.close();
                    } catch (IOException ignore) {
                        // best effort
                    }
                }
            }
        }
    }

    private void doConnect(SocketAddress remote, boolean timed, long deadline) throws IOException {
        if (socket.connect(remote)) {
            return; // connected immediately (common on loopback)
        }
        // EINPROGRESS: wait until writable, then finish.
        boolean virtual = Thread.currentThread().isVirtual();
        if (virtual) {
            armEpollOut(); // registers with the reactor
        }
        try {
            for (;;) {
                // A stale kick does not end either wait. A wake can still come from an event that is not
                // of this socket: the reactor can hold an event of a closed channel whose descriptor number
                // this socket took over.
                boolean ready = virtual
                        ? awaitWritable(timed, deadline)
                        : kernelAwait(EpollKernel.EPOLLOUT, timed, deadline, false);
                if (!ready) {
                    throw new SocketTimeoutException("Connect timed out");
                }
                if (closeState != OPEN) {
                    throw new IOException("channel closed");
                }
                checkInterrupted(); // an interrupt wins over writability that arrived with it
                // A wake that arrives after the deadline must not complete the connect.
                if (timed && deadline - System.nanoTime() <= 0L) {
                    throw new SocketTimeoutException("Connect timed out");
                }
                // SO_ERROR is zero during the handshake too, so only a socket with a peer is connected.
                if (socket.finishConnect() && socket.isConnected()) {
                    return;
                }
                // The handshake is still in progress. Wait again until it ends or the deadline passes.
            }
        } finally {
            if (virtual) {
                disarmEpollOut();
            }
        }
    }

    // ---------------------------------------------------------------------
    // Blocking VT-style raw-address I/O (the hot path)
    // ---------------------------------------------------------------------

    /**
     * Read into {@code [base+pos, base+limit)} of an off-heap region (the memory address of a direct
     * buffer, obtained via {@code io.netty.channel.unix.Buffer#memoryAddress}). Blocks the calling
     * thread until at least one byte is read (returning the count), EOF/peer-close/local-close is observed
     * (returning {@code -1}), or, if {@code timeoutMs > 0}, the deadline passes (throwing
     * {@link SocketTimeoutException}). A platform thread waits in the kernel and notices an interrupt within
     * one wait slice (100 ms); a virtual thread parks and notices it at once.
     *
     * <p>Uses Netty's {@code recvAddress}, which goes straight to {@code recv(2)} on the raw pointer,
     * skipping the {@code GetDirectBufferAddress} + {@code ByteBuffer} bounds/{@code instanceof}
     * overhead the {@code ByteBuffer} overload pays per call.
     *
     * @param base direct-buffer base memory address
     * @param pos start offset within the region
     * @param limit end offset within the region
     * @param timeoutMs read deadline in milliseconds; {@code 0} means wait indefinitely
     * @return bytes read ({@code >0}), or {@code -1} on EOF/close
     */
    int readAddress(long base, int pos, int limit, int timeoutMs) throws IOException {
        // One deadline, fixed on entry, covers the whole call, including a wait for another reader.
        boolean timed = timeoutMs > 0;
        long deadline = timed ? System.nanoTime() + (long) timeoutMs * 1_000_000L : 0L;
        if (!lockOperation(readOpLock, timed, deadline)) {
            // The deadline passed while another read held the channel. Same outcome as any read timeout.
            close(timeoutMs);
            int state = closeState;
            if (state > 0) {
                throw new SocketTimeoutException("Read timed out after " + state + "ms");
            }
            return -1; // another close won first
        }
        try {
            return readLocked(base, pos, limit, timeoutMs, timed, deadline);
        } finally {
            readOpLock.unlock();
        }
    }

    private int readLocked(long base, int pos, int limit, int timeoutMs, boolean timed, long deadline)
            throws IOException {
        // The deadline covers the kernel wait, the bounded wait and the park alike. The watchdog is armed
        // only when a virtual thread has to park, for what is then left of the deadline, so a read that
        // finds data or is served by a kernel wait never touches the timer wheel. Without a wheel timer the
        // deadline is enforced by timed parks.
        boolean virtual = Thread.currentThread().isVirtual();
        Timeout watchdog = null;
        long watchId = 0L;
        boolean timerGone = false;
        boolean parked = false;
        int result;
        try {
            for (;;) {
                int state = closeState;
                if (state != OPEN) {
                    if (state > 0) {
                        throw new SocketTimeoutException("Read timed out after " + state + "ms");
                    }
                    result = -1;
                    break;
                }
                if (pos >= limit) {
                    result = 0;
                    break;
                }
                // While the channel is registered, the reactor reports every arrival, also the ones a kernel
                // wait already served. Drop such a stale flag before the recv, so a later park does not
                // return at once on it. Clear-then-recv loses nothing: data that arrives after the clear
                // sets the flag again or is seen by the recv.
                if (readReady) {
                    readReady = false;
                }
                int n = guardedRecv(base, pos, limit); // >0 bytes, 0 EAGAIN, -1 EOF, CLOSED if closed
                if (n == CLOSED) {
                    continue; // re-run the top-of-loop closed handling
                }
                if (n != 0) {
                    // A read that got its bytes without a reactor park did not need the registration.
                    if (n > 0 && !parked && registered && ++reactorFreeStreak >= REGISTRATION_RELEASE_THRESHOLD) {
                        releaseReactorRegistration();
                    }
                    result = n > 0 ? n : -1; // bytes, or EOF
                    break;
                }

                // No data yet. Platform threads wait in the kernel.
                if (!virtual) {
                    if (!kernelAwait(EpollKernel.EPOLLIN | EpollKernel.EPOLLRDHUP, timed, deadline, true)
                            || (timed && deadline - System.nanoTime() <= 0L)) {
                        // The deadline passed, in the wait or by the time it returned: the slice timeout is
                        // rounded up to a millisecond, so a socket event can arrive just after the deadline.
                        close(timeoutMs); // if another close won first, the loop reports that one instead
                    }
                    continue;
                }

                // Virtual threads: a short bounded kernel wait first, then park for the reactor.
                long waitStart = timed || fastWaitNanos > 0 ? System.nanoTime() : 0L;
                if (timed && deadline - waitStart <= 0L) {
                    close(timeoutMs);
                    continue;
                }
                if (fastWaitNanos > 0 && !fastWaitBroken && readinessEwmaNanos <= fastWaitNanos) {
                    // The bounded wait pins the carrier and cannot be interrupted, so honour a pending
                    // interrupt first, and never wait past the read deadline.
                    checkInterrupted();
                    long bound = timed ? Math.min(fastWaitNanos, deadline - waitStart) : fastWaitNanos;
                    int kind = kernelAwaitBounded(bound);
                    if (closeState != OPEN) {
                        continue; // a close that is already recorded wins; the loop reports it
                    }
                    // Whatever ended the wait, an interrupt that arrived during it comes first.
                    checkInterrupted();
                    if (kind == EpollKernelWaiter.SOCKET) {
                        long now = System.nanoTime();
                        if (timed && deadline - now <= 0L) {
                            close(timeoutMs);
                        } else {
                            recordReadiness(now - waitStart);
                        }
                        continue; // re-poll without ever parking
                    }
                    // The bound expired, no waiter was free, or a kick arrived that was meant for an
                    // earlier user of the pooled waiter. None of these is a reply: park.
                }
                parked = true;
                reactorFreeStreak = 0;
                boolean timedPark = false;
                if (timed) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0L) {
                        close(timeoutMs);
                        continue;
                    }
                    if (watchdog != null && armedRead != watchId) {
                        // The timer was stopped while this read was parked, and handed the deadline back
                        // (see onReadWatchdog). The channel is still open, or the loop would not be here.
                        watchdog = null;
                        timerGone = true;
                    }
                    if (watchdog == null && readTimer != null && !timerGone) {
                        long id = WATCH_IDS.incrementAndGet();
                        watchId = id;
                        watchdog = armReadWatchdog(id, remaining, timeoutMs);
                        timerGone = watchdog == null; // refused: do not ask again on every park
                    }
                    // No wheel timer, or it has been stopped: enforce the deadline with a timed park.
                    timedPark = watchdog == null;
                }
                if (!awaitReadable(timedPark, deadline)) {
                    close(timeoutMs); // timed-park path only: the deadline passed while parked
                    continue;
                }
                // Woken. The park loop checks for an interrupt only before it parks, so an interrupt that
                // arrived together with the data would otherwise be ignored and the read would succeed.
                checkInterruptedAfterWake();
                long now = timed || fastWaitNanos > 0 ? System.nanoTime() : 0L;
                // The wheel timer is coarse, so the reply can arrive after the deadline and still beat the
                // watchdog. The deadline wins: do not retry the read once it has passed.
                if (timed && deadline - now <= 0L) {
                    close(timeoutMs);
                } else if (fastWaitNanos > 0 && closeState == OPEN) {
                    recordReadiness(now - waitStart); // includes the bounded wait, if any
                }
            }
        } catch (Throwable t) {
            if (watchdog != null) {
                watchdog.cancel();
                ARMED_READ.compareAndSet(this, watchId, 0L);
            }
            throw t;
        }
        if (watchdog != null) {
            // A successful cancel proves the callback has not run and never will.
            boolean cancelled = watchdog.cancel();
            if (!ARMED_READ.compareAndSet(this, watchId, 0L) && !cancelled && !watchdog.isCancelled()) {
                // The watchdog claimed this read first and is closing the channel. Report the timeout
                // instead of handing back a result on a connection that is about to go away. If an
                // ordinary close won before the watchdog, that close keeps its reason and the read keeps
                // its result. A timeout that a stopped timer cancelled is not a claim either.
                close(timeoutMs);
                int state = closeState;
                if (state > 0) {
                    throw new SocketTimeoutException("Read timed out after " + state + "ms");
                }
            }
        }
        return result;
    }

    /**
     * Feed one observed readiness latency (EAGAIN to readable) into the EWMA that gates the virtual-thread
     * fast wait. Samples are capped at four bounds so a peer that turns fast again re-enables the fast wait
     * within a handful of requests instead of after an unbounded decay.
     */
    private void recordReadiness(long sampleNanos) {
        long capped = Math.min(sampleNanos, 4 * fastWaitNanos);
        readinessEwmaNanos = readinessEwmaNanos == 0L ? capped : (readinessEwmaNanos * 7 + capped) >> 3;
    }

    /**
     * Virtual-thread fast wait: sleep in the kernel on the carrier for at most {@code nanos}, pinning it,
     * using a pooled {@link EpollKernelWaiter} (a thread-local would mean descriptors per virtual thread).
     *
     * @return {@link EpollKernelWaiter#SOCKET} if the socket reported an event,
     *     {@link EpollKernelWaiter#KICKED} if the waiter was kicked or the channel is closing,
     *     {@link EpollKernelWaiter#TIMEOUT} if the bound expired or the wait is not available; for the last
     *     two the caller checks for a close and then parks
     */
    private int kernelAwaitBounded(long nanos) {
        EpollKernelWaiter waiter = runtime.sharedWaiters().acquire();
        if (waiter == null) {
            return EpollKernelWaiter.TIMEOUT; // every pooled waiter is in use
        }
        readerWaiter = waiter; // publish before the closed check, see kernelAwait
        try {
            // tryLock: the read lock is only unavailable while close() holds the write lock, and a virtual
            // thread must not park here while it holds a pooled waiter.
            if (!fdLock.readLock().tryLock()) {
                return EpollKernelWaiter.KICKED; // closing
            }
            try {
                if (closeState != OPEN) {
                    return EpollKernelWaiter.KICKED;
                }
                waiter.add(fd, EpollKernel.EPOLLIN | EpollKernel.EPOLLRDHUP);
            } catch (IOException e) {
                // Out of epoll watches, for example. This wait is only an optimization, and the reactor
                // can still serve the read, so park instead of failing it.
                fastWaitBroken = true;
                return EpollKernelWaiter.TIMEOUT;
            } finally {
                fdLock.readLock().unlock();
            }
            try {
                int kind = waiter.awaitNanos(nanos);
                if (kind == EpollKernelWaiter.SOCKET) {
                    FAST_WAIT_SOCKET_WAKES.lazySet(this, fastWaitSocketWakes + 1);
                }
                return kind;
            } catch (IOException e) {
                fastWaitBroken = true; // for example a timerfd that cannot be armed
                return EpollKernelWaiter.TIMEOUT;
            } finally {
                waiter.remove(fd);
            }
        } finally {
            readerWaiter = null;
            waiter.releaseShared();
        }
    }

    /**
     * Sleep the calling platform thread in the kernel until this socket reports {@code interest}, the
     * channel is closed, or the deadline passes. The wait is done in slices so that an interrupt is
     * noticed, and a kick that was meant for an earlier wait of this thread on another channel is ignored.
     *
     * @param interest level-triggered epoll interest flags
     * @param timed whether {@code deadline} applies
     * @param deadline {@link System#nanoTime()}-based deadline, used only when {@code timed}
     * @param read true for the read direction (selects the slot close() looks at to kick the waiter)
     * @return true if this socket reported an event or the channel closed (the caller re-checks both and
     *     its deadline), false if the deadline passed
     * @throws InterruptedIOException if the thread is interrupted; the interrupt flag stays set
     */
    private boolean kernelAwait(int interest, boolean timed, long deadline, boolean read) throws IOException {
        checkInterrupted();
        EpollKernelWaiter waiter = EpollKernelWaiter.current(kernel);
        // Publish (volatile store) BEFORE re-checking the close state: close() sets the state and then
        // reads the slot, so either this thread sees the close below or close() sees the waiter and kicks it.
        if (read) {
            readerWaiter = waiter;
        } else {
            writerWaiter = waiter;
        }
        try {
            // Register under the fd read lock: close() holds the write lock while it releases the fd, so the
            // number cannot be recycled to another socket between the closed check and the epoll_ctl.
            fdLock.readLock().lock();
            try {
                if (closeState != OPEN) {
                    return true; // caller observes the close
                }
                waiter.add(fd, interest);
            } finally {
                fdLock.readLock().unlock();
            }
            // Counted by the one thread the direction lock admits, so a plain add is enough.
            if (read) {
                READ_KERNEL_WAITS.lazySet(this, readKernelWaits + 1);
            } else {
                WRITE_KERNEL_WAITS.lazySet(this, writeKernelWaits + 1);
            }
            try {
                for (;;) {
                    // The remaining time is computed here, after the waiter and lock set-up above.
                    int sliceMs = kernelWaitSliceMs;
                    if (timed) {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0L) {
                            return false;
                        }
                        sliceMs = (int) Math.min(sliceMs, (remaining + 999_999L) / 1_000_000L);
                    }
                    int kind = waiter.await(sliceMs);
                    if (closeState != OPEN) {
                        return true; // a close that is already recorded wins; the caller reports it
                    }
                    // After every return from the kernel, also one with a socket event: an interrupt wins
                    // over readiness that arrived in the same slice.
                    checkInterrupted();
                    if (kind == EpollKernelWaiter.SOCKET) {
                        return true;
                    }
                    // Slice expired, or a stale kick: keep waiting with what is left of the deadline.
                }
            } finally {
                waiter.remove(fd);
            }
        } finally {
            if (read) {
                readerWaiter = null;
            } else {
                writerWaiter = null;
            }
        }
    }

    /** Lengthen or shorten the kernel wait slice; for tests. */
    void kernelWaitSliceMs(int sliceMs) {
        this.kernelWaitSliceMs = sliceMs;
    }

    /** Current readiness-latency EWMA in nanoseconds (0 until the first wait); exposed for tests. */
    long readinessEwmaNanos() {
        return readinessEwmaNanos;
    }

    /** Platform reads that entered a kernel wait; exposed for tests. */
    long readKernelWaits() {
        return readKernelWaits;
    }

    /** Platform writes and connects that entered a kernel wait; exposed for tests. */
    long writeKernelWaits() {
        return writeKernelWaits;
    }

    /** Bounded virtual-thread waits that ended on a socket event; exposed for tests. */
    long fastWaitSocketWakes() {
        return fastWaitSocketWakes;
    }

    /** Reactor parks entered by a reader; exposed for tests. */
    long readParks() {
        return readParks;
    }

    /** Whether this channel is currently registered with the reactor; exposed for tests. */
    boolean isRegistered() {
        return registered;
    }

    /**
     * Arm the wheel-timer watchdog for a read that is about to park.
     *
     * @return the timeout, or null if the timer has been stopped (its pool is closing) and refuses the task
     */
    private Timeout armReadWatchdog(long watchId, long remainingNanos, int timeoutMs) {
        armedRead = watchId;
        try {
            return readTimer.newTimeout(
                    t -> onReadWatchdog(t, watchId, timeoutMs),
                    remainingNanos,
                    TimeUnit.NANOSECONDS);
        } catch (IllegalStateException | RejectedExecutionException stopped) {
            armedRead = 0L;
            return null;
        }
    }

    /**
     * Wheel-timer callback for the read with this id. Does nothing if that read is already over. If the
     * deadline expired, closes the channel as timed out. If instead the timer was stopped and is handing
     * back a deadline it will never enforce (see {@link HttpConnectionPool#stopAndExpire}), wakes the reader,
     * which then enforces what is left of its deadline with timed parks.
     */
    private void onReadWatchdog(Timeout timeout, long watchId, int timeoutMs) {
        if (ARMED_READ.compareAndSet(this, watchId, 0L)) {
            if (timeout.isCancelled()) {
                wakeRead();
            } else {
                close(timeoutMs);
            }
        }
    }

    /**
     * Write all of {@code [base+pos, base+limit)} from an off-heap region (untimed, matching the JDK
     * blocking-channel write path). Parks on EPOLLOUT under back-pressure, arming it exactly once for
     * the duration of this call.
     *
     * @param base direct-buffer base memory address
     * @param pos start offset within the region
     * @param limit end offset within the region
     */
    void writeAddress(long base, int pos, int limit) throws IOException {
        lockOperation(writeOpLock, false, 0L); // writes are untimed
        try {
            writeLocked(base, pos, limit);
        } finally {
            writeOpLock.unlock();
        }
    }

    private void writeLocked(long base, int pos, int limit) throws IOException {
        boolean armed = false;
        try {
            while (pos < limit) {
                if (closeState != OPEN) {
                    throw new IOException("channel closed");
                }
                int n = guardedSend(base, pos, limit); // >0 bytes, 0 EAGAIN, CLOSED if closed
                if (n == CLOSED) {
                    continue; // re-run the top-of-loop closed handling (throws)
                }
                if (n > 0) {
                    pos += n;
                    continue;
                }
                if (!Thread.currentThread().isVirtual()) {
                    // Untimed, woken by the kernel directly. Checks for an interrupt itself.
                    kernelAwait(EpollKernel.EPOLLOUT, false, 0L, false);
                    continue;
                }
                if (!armed) {
                    armEpollOut();
                    armed = true;
                }
                awaitWritable(false, 0L); // untimed
                checkInterruptedAfterWake(); // an interrupt wins over writability that arrived with it
            }
        } finally {
            if (armed) {
                disarmEpollOut();
            }
        }
    }

    /**
     * Write all remaining bytes in the provided buffers using {@code writev(2)}. Parks on EPOLLOUT
     * under back-pressure, matching the blocking semantics of {@link #writeAddress}.
     *
     * @return bytes written, equal to the original total remaining byte count unless an exception is
     *     thrown
     */
    long writev(ByteBuffer[] buffers, int offset, int length) throws IOException {
        lockOperation(writeOpLock, false, 0L); // writes are untimed
        try {
            return writevLocked(buffers, offset, length);
        } finally {
            writeOpLock.unlock();
        }
    }

    private long writevLocked(ByteBuffer[] buffers, int offset, int length) throws IOException {
        int end = offset + length;
        long remaining = remaining(buffers, offset, end);
        long written = 0;
        boolean armed = false;
        try {
            while (remaining > 0) {
                if (closeState != OPEN) {
                    throw new IOException("channel closed");
                }
                int first = firstRemaining(buffers, offset, end);
                long n = guardedWritev(buffers, first, end - first, remaining); // >0, 0 EAGAIN, CLOSED
                if (n == CLOSED) {
                    continue; // re-run the top-of-loop closed handling (throws)
                }
                if (n > 0) {
                    advance(buffers, first, end, n);
                    written += n;
                    remaining -= n;
                    continue;
                }
                if (!Thread.currentThread().isVirtual()) {
                    // Untimed, woken by the kernel directly. Checks for an interrupt itself.
                    kernelAwait(EpollKernel.EPOLLOUT, false, 0L, false);
                    continue;
                }
                if (!armed) {
                    armEpollOut();
                    armed = true;
                }
                awaitWritable(false, 0L); // untimed
                checkInterruptedAfterWake(); // an interrupt wins over writability that arrived with it
            }
            return written;
        } finally {
            if (armed) {
                disarmEpollOut();
            }
        }
    }

    private static int firstRemaining(ByteBuffer[] buffers, int offset, int end) {
        for (int i = offset; i < end; i++) {
            if (buffers[i].hasRemaining()) {
                return i;
            }
        }
        return end;
    }

    private static void advance(ByteBuffer[] buffers, int offset, int end, long bytes) {
        for (int i = offset; i < end && bytes > 0; i++) {
            ByteBuffer buffer = buffers[i];
            int remaining = buffer.remaining();
            if (remaining == 0) {
                continue;
            }
            int consumed = (int) Math.min(bytes, remaining);
            buffer.position(buffer.position() + consumed);
            bytes -= consumed;
        }
    }

    private static long remaining(ByteBuffer[] buffers, int offset, int end) {
        long result = 0;
        for (int i = offset; i < end; i++) {
            result += buffers[i].remaining();
        }
        return result;
    }

    // The fd syscalls below run under the read lock with a re-check of `closed` inside the lock. close()
    // holds the write lock while it releases the fd, so once it wins the lock these helpers see `closed`
    // and return CLOSED without touching the fd; conversely, a syscall already holding the read lock
    // completes before close() can release the fd. Either way recv/send/writev never runs on a released
    // (and possibly reused) fd. The lock is dropped immediately after the syscall so parking happens
    // unlocked.

    private int guardedRecv(long base, int pos, int limit) throws IOException {
        fdLock.readLock().lock();
        try {
            if (closeState != OPEN) {
                return CLOSED;
            }
            return socket.recvAddress(base, pos, limit);
        } finally {
            fdLock.readLock().unlock();
        }
    }

    private int guardedSend(long base, int pos, int limit) throws IOException {
        fdLock.readLock().lock();
        try {
            if (closeState != OPEN) {
                return CLOSED;
            }
            return socket.sendAddress(base, pos, limit);
        } finally {
            fdLock.readLock().unlock();
        }
    }

    private long guardedWritev(ByteBuffer[] buffers, int offset, int length, long maxBytes) throws IOException {
        fdLock.readLock().lock();
        try {
            if (closeState != OPEN) {
                return CLOSED;
            }
            return socket.writev(buffers, offset, length, maxBytes);
        } finally {
            fdLock.readLock().unlock();
        }
    }

    /**
     * Park until the reactor reports readability or the channel closes.
     *
     * @param timed whether {@code deadline} applies; false parks untimed (a watchdog or nothing bounds it)
     * @param deadline {@link System#nanoTime()}-based deadline, used only when {@code timed}
     * @return true on a readability edge or close, false if the deadline passed
     */
    private boolean awaitReadable(boolean timed, long deadline) throws IOException {
        ensureRegistered();
        reader = Thread.currentThread(); // publish waiter (volatile store)
        try {
            while (!readReady && closeState == OPEN) {
                checkInterrupted();
                READ_PARKS.lazySet(this, readParks + 1);
                if (!timed) {
                    LockSupport.park(this); // re-check after publishing => no lost wakeup
                } else {
                    // Compared by subtraction, so the result is right across a nanoTime() sign wrap.
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0L) {
                        return false; // timed out
                    }
                    LockSupport.parkNanos(this, remaining);
                }
            }
        } finally {
            reader = null;
        }
        readReady = false; // consume the readiness edge
        return true;
    }

    /**
     * Park until writable. Returns true on a writability edge (or close), false if the deadline
     * passed.
     *
     * @param timed whether {@code deadline} applies
     * @param deadline {@link System#nanoTime()}-based deadline, used only when {@code timed}
     */
    private boolean awaitWritable(boolean timed, long deadline) throws IOException {
        ensureRegistered();
        writer = Thread.currentThread();
        try {
            while (!writeReady && closeState == OPEN) {
                checkInterrupted();
                if (!timed) {
                    LockSupport.park(this);
                } else {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0L) {
                        return false;
                    }
                    LockSupport.parkNanos(this, remaining);
                }
            }
        } finally {
            writer = null;
        }
        writeReady = false;
        return true;
    }

    /**
     * Take a direction lock. A caller that has to wait for another operation in the same direction can be
     * interrupted, and gets the lock as soon as that operation ends, which close() forces.
     *
     * @param timed whether {@code deadline} applies to the wait
     * @param deadline {@link System#nanoTime()}-based deadline, used only when {@code timed}
     * @return true if the lock is held, false if the deadline passed first
     */
    private static boolean lockOperation(ReentrantLock lock, boolean timed, long deadline)
            throws InterruptedIOException {
        if (lock.tryLock()) {
            return true; // uncontended, the normal case
        }
        try {
            if (!timed) {
                lock.lockInterruptibly();
                return true;
            }
            long remaining = deadline - System.nanoTime();
            return remaining > 0L && lock.tryLock(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while waiting for another operation on the channel");
        }
    }

    /**
     * Check for an interrupt after a wake, before the I/O is retried. A close that is already recorded
     * wins: the caller's loop reports it, so a timeout is not turned into an interrupt.
     */
    private void checkInterruptedAfterWake() throws InterruptedIOException {
        if (closeState == OPEN) {
            checkInterrupted();
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.interrupted()) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while waiting for socket readiness");
        }
    }

    // ---------------------------------------------------------------------
    // Poller callback (runs on the EpollReactor poller thread)
    // ---------------------------------------------------------------------

    /** Called by the reactor's poller when this fd has events. Sets ready flags then unparks. */
    void onReady(int ev) {
        boolean errOrHup = (ev & (EpollKernel.EPOLLERR | EpollKernel.EPOLLHUP)) != 0;
        if (errOrHup) {
            // Surface to both directions; the parked recv/send will return EOF/throw.
            wakeRead();
            wakeWrite();
            return;
        }
        if ((ev & (EpollKernel.EPOLLIN | EpollKernel.EPOLLRDHUP)) != 0) {
            wakeRead();
        }
        if ((ev & EpollKernel.EPOLLOUT) != 0) {
            wakeWrite();
        }
    }

    private void wakeRead() {
        readReady = true; // set flag (volatile store) BEFORE reading waiter
        Thread t = reader; // (volatile load)
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    private void wakeWrite() {
        writeReady = true;
        Thread t = writer;
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    // ---------------------------------------------------------------------
    // EPOLLOUT arm/disarm: the only epoll_ctl on the hot path, and only under write back-pressure
    // ---------------------------------------------------------------------

    private void armEpollOut() throws IOException {
        if (!epollOutArmed) {
            registrationLock.lock();
            try {
                if (closeState != OPEN) {
                    throw new IOException("channel closed");
                }
                if (registered) {
                    runtime.ctlMod(fd, baseFlags | EpollKernel.EPOLLOUT);
                } else {
                    runtime.register(fd, this, baseFlags | EpollKernel.EPOLLOUT);
                    registered = true;
                }
                epollOutArmed = true; // inside the lock: releaseReactorRegistration must never see armed-but-unregistered
            } finally {
                registrationLock.unlock();
            }
        }
    }

    /**
     * Register this socket with the reactor (edge-triggered) if it is not yet. Only the virtual-thread park
     * paths need the poller. Registering after an EAGAIN loses nothing: an {@code EPOLL_CTL_ADD} on an
     * already-readable socket reports that readiness immediately.
     */
    private void ensureRegistered() throws IOException {
        if (registered) {
            // Cannot be dropped underneath this caller: only the reader drops it, the reader is this
            // thread or is not waiting, and a writer keeps EPOLLOUT armed, which blocks the drop.
            return;
        }
        registrationLock.lock();
        try {
            if (!registered && closeState == OPEN) {
                runtime.register(fd, this, baseFlags);
                registered = true;
            }
        } finally {
            registrationLock.unlock();
        }
    }

    /**
     * Drop the reactor registration after a run of reads that did not need it, so the poller stops waking
     * for this socket. Skipped while a writer depends on it (EPOLLOUT armed or a writer parked); the next
     * {@link #ensureRegistered()} re-adds the fd. Called by the reader only, which holds readOpLock and is
     * not parked, so no reader depends on the registration either.
     */
    private void releaseReactorRegistration() {
        registrationLock.lock();
        try {
            if (registered && !epollOutArmed && writer == null && closeState == OPEN) {
                runtime.deregister(fd);
                registered = false;
            }
        } finally {
            registrationLock.unlock();
        }
        reactorFreeStreak = 0;
    }

    private void disarmEpollOut() {
        if (epollOutArmed) {
            // A writer disarms in its finally block, which can run after close() has released the fd. The
            // kernel may by then have given the same fd number to a new connection, and an EPOLL_CTL_MOD
            // on it would remove EPOLLOUT from that connection's registration and strand its writer.
            // close() deregisters and releases the fd under this lock, so once the channel is closed the
            // MOD is skipped.
            registrationLock.lock();
            try {
                if (epollOutArmed) {
                    if (closeState == OPEN && registered) {
                        try {
                            runtime.ctlMod(fd, baseFlags);
                        } catch (IOException ignore) {
                            // channel may be closing; ignore.
                        }
                    }
                    epollOutArmed = false;
                }
            } finally {
                registrationLock.unlock();
            }
        }
    }

    // ---------------------------------------------------------------------
    // Lifecycle / accessors
    // ---------------------------------------------------------------------

    boolean isOpen() {
        return closeState == OPEN;
    }

    int fd() {
        return fd;
    }

    void close() {
        close(CLOSED_NORMALLY);
    }

    /**
     * Close the channel. The first caller decides the reason; later calls do nothing.
     *
     * @param reason {@link #CLOSED_NORMALLY}, or the read timeout in milliseconds that expired
     */
    private void close(int reason) {
        if (reason == OPEN) {
            reason = CLOSED_NORMALLY; // OPEN is not a reason; it would leave the state open and free the fd
        }
        if (!CLOSE_STATE.compareAndSet(this, OPEN, reason)) {
            return;
        }
        // The channel is now closed, so any syscall helper that has not yet taken the read lock will see it
        // and bail. Wake waiters first (this never blocks): a waiting thread holds no lock that close needs,
        // so it can wake, observe the close, and return.
        try {
            readReady = true;
            writeReady = true;
            LockSupport.unpark(reader); // unpark(null) is a no-op
            LockSupport.unpark(writer);
            // A thread sleeping in the kernel on its own epoll set is not woken by the socket closing (the
            // kernel drops the fd from the set silently), so kick its eventfd.
            kickQuietly(readerWaiter);
            kickQuietly(writerWaiter);
        } finally {
            // Release the socket whatever happened above: this call owns the close, and a later close()
            // returns at once. Take the write lock to release the fd. This drains any syscall already in
            // flight under the read lock and blocks new ones, so socket.close() (which returns the fd
            // number to the kernel) cannot overlap a recv/send/writev or a kernel waiter's epoll_ctl. The
            // non-blocking syscalls return promptly, so this wait is bounded.
            fdLock.writeLock().lock();
            try {
                registrationLock.lock();
                try {
                    if (registered) {
                        runtime.deregister(fd);
                        registered = false;
                    }
                } finally {
                    registrationLock.unlock();
                }
            } finally {
                try {
                    socket.close();
                } catch (IOException ignore) {
                    // best effort
                } finally {
                    fdLock.writeLock().unlock();
                }
            }
        }
    }

    /** Kick a waiter; a failure must not stop close() from releasing the socket. */
    private static void kickQuietly(EpollKernelWaiter waiter) {
        if (waiter != null) {
            try {
                waiter.kick();
            } catch (RuntimeException ignore) {
                // best effort; the waiter's slice timeout re-checks the close state anyway
            }
        }
    }

    /**
     * Socket options applied to the native epoll socket before connecting. Because the epoll backend
     * does not go through {@link HttpSocketFactory}, these mirror the options the JDK NIO path would
     * otherwise receive so the two backends are compared on equal footing. {@code null} buffer sizes
     * leave the kernel default (autotuned).
     */
    record SocketOptions(Integer receiveBufferSize, Integer sendBufferSize, boolean keepAlive) {
        void applyTo(EpollKernel.Sock socket) throws IOException {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(keepAlive);
            if (receiveBufferSize != null) {
                socket.setReceiveBufferSize(receiveBufferSize);
            }
            if (sendBufferSize != null) {
                socket.setSendBufferSize(sendBufferSize);
            }
        }
    }
}
