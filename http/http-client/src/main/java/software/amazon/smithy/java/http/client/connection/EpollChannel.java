/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import io.netty.channel.epoll.EpollAccess;
import io.netty.channel.unix.Socket;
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
 * A single TCP connection with a <b>blocking virtual-thread API</b> ({@link #readAddress}/
 * {@link #writeAddress}) backed by <b>persistent</b> epoll registration in an {@link EpollRuntime}.
 *
 * <p>This class is package-private and instantiated only when the experimental epoll transport
 * backend is enabled and {@link EpollRuntime#isAvailable()} is true.
 */
final class EpollChannel {

    // Sentinel returned by the guarded syscall helpers when the channel was closed before the syscall
    // could run under the fd lock. Distinct from any recv/send/writev result (which are >= -1), so the
    // I/O loops route it back to their top-of-loop closed handling instead of treating it as data/EOF.
    private static final int CLOSED = -2;

    private final EpollRuntime runtime;
    private final Socket socket;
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

    private EpollChannel(EpollRuntime runtime, Socket socket, Timer readTimer) {
        this.runtime = runtime;
        this.socket = socket;
        this.readTimer = readTimer;
        this.fd = socket.intValue();
        this.baseFlags = EpollAccess.EPOLLIN | EpollAccess.EPOLLET | EpollAccess.EPOLLRDHUP;
    }

    // ---------------------------------------------------------------------
    // Factory
    // ---------------------------------------------------------------------

    /**
     * Open a fresh non-blocking stream socket, apply socket options, register it persistently, and
     * connect (parking until writable if the kernel returns EINPROGRESS).
     *
     * @param runtime the shared epoll runtime
     * @param remote the resolved remote address to connect to
     * @param connectTimeoutMs connect deadline in milliseconds; {@code 0} means wait indefinitely
     * @param options socket options to apply before connecting
     */
    static EpollChannel connect(
            EpollRuntime runtime,
            InetSocketAddress remote,
            int connectTimeoutMs,
            SocketOptions options,
            Timer readTimer
    ) throws IOException {
        // The deadline starts on entry, so socket set-up counts against it.
        boolean timed = connectTimeoutMs > 0;
        long deadline = timed ? System.nanoTime() + (long) connectTimeoutMs * 1_000_000L : 0L;
        Socket socket = Socket.newSocketStream();
        boolean ok = false;
        try {
            options.applyTo(socket);
            EpollChannel ch = new EpollChannel(runtime, socket, readTimer);
            runtime.register(ch.fd, ch, ch.baseFlags); // register before connect so events map
            ch.doConnect(remote, timed, deadline);
            ok = true;
            return ch;
        } finally {
            if (!ok) {
                runtime.deregister(socket.intValue());
                try {
                    socket.close();
                } catch (IOException ignore) {
                    // best effort
                }
            }
        }
    }

    private void doConnect(SocketAddress remote, boolean timed, long deadline) throws IOException {
        if (socket.connect(remote)) {
            return; // connected immediately (common on loopback)
        }
        // EINPROGRESS: arm EPOLLOUT, park until writable, then finish.
        armEpollOut();
        try {
            for (;;) {
                if (!awaitWritable(timed, deadline)) {
                    throw new SocketTimeoutException("Connect timed out");
                }
                checkInterruptedAfterWake(); // an interrupt wins over writability that arrived with it
                // A wake that arrives after the deadline must not complete the connect.
                if (timed && deadline - System.nanoTime() <= 0L) {
                    throw new SocketTimeoutException("Connect timed out");
                }
                if (socket.finishConnect()) {
                    return;
                }
                // Spurious wakeup before completion, so loop until finished or error thrown.
            }
        } finally {
            disarmEpollOut();
        }
    }

    // ---------------------------------------------------------------------
    // Blocking VT-style raw-address I/O (the hot path)
    // ---------------------------------------------------------------------

    /**
     * Read into {@code [base+pos, base+limit)} of an off-heap region (the memory address of a direct
     * buffer, obtained via {@code io.netty.channel.unix.Buffer#memoryAddress}). Blocks the calling virtual
     * thread until at least one byte is read (returning the count), EOF/peer-close/local-close is observed
     * (returning {@code -1}), or, if {@code timeoutMs > 0}, the deadline passes (throwing
     * {@link SocketTimeoutException}).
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
        // The watchdog is armed only when the read has to park, for what is then left of the deadline, so a
        // read that finds data never touches the timer wheel. Without a wheel timer the deadline is enforced
        // by timed parks.
        Timeout watchdog = null;
        long watchId = 0L;
        boolean timerGone = false;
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
                int n = guardedRecv(base, pos, limit); // >0 bytes, 0 EAGAIN, -1 EOF, CLOSED if closed
                if (n == CLOSED) {
                    continue; // re-run the top-of-loop closed handling
                }
                if (n != 0) {
                    result = n > 0 ? n : -1; // bytes, or EOF
                    break;
                }
                boolean timedPark = false;
                if (timed) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0L) {
                        close(timeoutMs); // if another close won first, the loop reports that one instead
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
                // The wheel timer is coarse, so the reply can arrive after the deadline and still beat the
                // watchdog. The deadline wins: do not retry the read once it has passed.
                if (timed && deadline - System.nanoTime() <= 0L) {
                    close(timeoutMs);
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
    private boolean awaitReadable(boolean timed, long deadline) throws InterruptedIOException {
        reader = Thread.currentThread(); // publish waiter (volatile store)
        try {
            while (!readReady && closeState == OPEN) {
                checkInterrupted();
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
    private boolean awaitWritable(boolean timed, long deadline) throws InterruptedIOException {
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
        boolean errOrHup = (ev & (EpollAccess.EPOLLERR | EpollRuntime.EPOLLHUP)) != 0;
        if (errOrHup) {
            // Surface to both directions; the parked recv/send will return EOF/throw.
            wakeRead();
            wakeWrite();
            return;
        }
        if ((ev & (EpollAccess.EPOLLIN | EpollAccess.EPOLLRDHUP)) != 0) {
            wakeRead();
        }
        if ((ev & EpollAccess.EPOLLOUT) != 0) {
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
                runtime.ctlMod(fd, baseFlags | EpollAccess.EPOLLOUT);
                epollOutArmed = true;
            } finally {
                registrationLock.unlock();
            }
        }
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
                    if (closeState == OPEN) {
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
        // The channel is now closed, so any syscall helper that has not yet taken the read lock will see it and
        // bail. Wake parked waiters first (this never blocks): a thread parked in awaitReadable/Writable
        // holds no lock, so it can wake, observe `closed`, and release without contending for the fd lock.
        readReady = true;
        writeReady = true;
        Thread r = reader;
        Thread w = writer;
        if (r != null) {
            LockSupport.unpark(r);
        }
        if (w != null) {
            LockSupport.unpark(w);
        }
        // Take the write lock to release the fd. This drains any syscall already in flight under the read
        // lock and blocks new ones, so socket.close() (which returns the fd number to the kernel) cannot
        // overlap a recv/send/writev. The non-blocking syscalls return promptly, so this wait is bounded.
        fdLock.writeLock().lock();
        try {
            registrationLock.lock();
            try {
                runtime.deregister(fd);
                socket.close();
            } catch (IOException ignore) {
                // best effort
            } finally {
                registrationLock.unlock();
            }
        } finally {
            fdLock.writeLock().unlock();
        }
    }

    /**
     * Socket options applied to the native epoll socket before connecting. Because the epoll backend
     * does not go through {@link HttpSocketFactory}, these mirror the options the JDK NIO path would
     * otherwise receive so the two backends are compared on equal footing. {@code null} buffer sizes
     * leave the kernel default (autotuned).
     */
    record SocketOptions(Integer receiveBufferSize, Integer sendBufferSize, boolean keepAlive) {
        void applyTo(Socket socket) throws IOException {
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
