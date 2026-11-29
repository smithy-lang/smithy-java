/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.epoll;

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
import java.nio.channels.ClosedChannelException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * A single TCP connection with a <b>blocking virtual-thread API</b> ({@link #readAddress}/
 * {@link #writeAddress}) backed by <b>persistent</b> epoll registration in an {@link EpollRuntime}.
 *
 * <p>Instantiated only when {@link EpollRuntime#isAvailable()} is true.
 */
public final class EpollChannel {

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
    // cross-thread signal/unpark tax that the NIO path does not pay). Null => untimed reads.
    private final Timer readTimer;

    // Read-direction park state.
    private volatile Thread reader;
    private volatile boolean readReady;
    // Set by the read watchdog immediately before it closes the channel, so a parked reader that wakes
    // to a closed channel can distinguish a deadline expiry (SocketTimeoutException) from a normal EOF.
    private volatile boolean readTimedOut;
    // Write-direction park state.
    private volatile Thread writer;
    private volatile boolean writeReady;

    private volatile InetSocketAddress remoteAddress;
    private volatile InetSocketAddress localAddress;

    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile boolean epollOutArmed;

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
    public static EpollChannel connect(
            EpollRuntime runtime,
            InetSocketAddress remote,
            int connectTimeoutMs,
            SocketOptions options,
            Timer readTimer
    ) throws IOException {
        Socket socket = Socket.newSocketStream();
        boolean ok = false;
        try {
            options.applyTo(socket);
            EpollChannel ch = new EpollChannel(runtime, socket, readTimer);
            runtime.register(ch.fd, ch, ch.baseFlags); // register before connect so events map
            ch.doConnect(remote, deadlineNanos(connectTimeoutMs));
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

    /**
     * Wrap a socket returned by {@link EpollServerChannel#accept}: apply socket options and register it
     * persistently. The socket is already non-blocking.
     *
     * @param runtime the epoll runtime the channel's readiness is delivered by
     * @param socket the accepted socket; closed if registration fails
     * @param options socket options to apply
     */
    static EpollChannel accepted(EpollRuntime runtime, Socket socket, SocketOptions options) throws IOException {
        boolean ok = false;
        try {
            options.applyTo(socket);
            EpollChannel ch = new EpollChannel(runtime, socket, null);
            runtime.register(ch.fd, ch, ch.baseFlags);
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

    /**
     * Wrap a bound, listening socket so that {@link #acceptSocket()} can park for incoming connections.
     */
    static EpollChannel listening(EpollRuntime runtime, Socket socket) throws IOException {
        EpollChannel ch = new EpollChannel(runtime, socket, null);
        runtime.register(ch.fd, ch, ch.baseFlags);
        return ch;
    }

    /**
     * Accept one connection on a listening channel, parking the calling thread until one is ready.
     *
     * @return the accepted, non-blocking socket
     * @throws java.nio.channels.ClosedChannelException if the channel is closed, before or while waiting
     */
    Socket acceptSocket() throws IOException {
        for (;;) {
            if (closed.get()) {
                throw new ClosedChannelException();
            }
            int accepted;
            fdLock.readLock().lock();
            try {
                if (closed.get()) {
                    continue;
                }
                // -1 when no connection is waiting. The registration is edge-triggered, so the caller must
                // keep accepting until that happens before it waits again, which this loop does.
                accepted = socket.accept(ACCEPT_ADDRESS.get());
            } finally {
                fdLock.readLock().unlock();
            }
            if (accepted >= 0) {
                return new Socket(accepted);
            }
            awaitReadable(0L);
        }
    }

    // Scratch for the peer address accept(2) writes; the address is read back from the socket when needed.
    private static final ThreadLocal<byte[]> ACCEPT_ADDRESS = ThreadLocal.withInitial(() -> new byte[26]);

    /** @return the peer's address, or null if the channel was closed before it was first asked for. */
    public InetSocketAddress remoteAddress() {
        InetSocketAddress address = remoteAddress;
        if (address == null) {
            address = queryAddress(true);
            remoteAddress = address;
        }
        return address;
    }

    /** @return the local address, or null if the channel was closed before it was first asked for. */
    public InetSocketAddress localAddress() {
        InetSocketAddress address = localAddress;
        if (address == null) {
            address = queryAddress(false);
            localAddress = address;
        }
        return address;
    }

    // The query names the descriptor by number, so it runs under the fd lock; the answer never changes for a
    // connected socket and is kept.
    private InetSocketAddress queryAddress(boolean remote) {
        fdLock.readLock().lock();
        try {
            if (closed.get()) {
                return null;
            }
            return remote ? socket.remoteAddress() : socket.localAddress();
        } finally {
            fdLock.readLock().unlock();
        }
    }

    /**
     * Half-close: send FIN after everything already written, leaving the read side open. A no-op on a closed
     * channel.
     */
    public void shutdownOutput() throws IOException {
        fdLock.readLock().lock();
        try {
            if (!closed.get()) {
                socket.shutdown(false, true);
            }
        } finally {
            fdLock.readLock().unlock();
        }
    }

    private void doConnect(SocketAddress remote, long deadline) throws IOException {
        if (socket.connect(remote)) {
            return; // connected immediately (common on loopback)
        }
        // EINPROGRESS: arm EPOLLOUT, park until writable, then finish.
        armEpollOut();
        try {
            if (!awaitWritable(deadline)) {
                throw new SocketTimeoutException("Connect timed out");
            }
            while (!socket.finishConnect()) {
                // Spurious wakeup before completion, so loop until finished or error thrown.
                if (!awaitWritable(deadline)) {
                    throw new SocketTimeoutException("Connect timed out");
                }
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
    public int readAddress(long base, int pos, int limit, int timeoutMs) throws IOException {
        Timeout watchdog = (timeoutMs > 0 && readTimer != null)
                ? readTimer.newTimeout(t -> fireReadTimeout(), timeoutMs, TimeUnit.MILLISECONDS)
                : null;
        try {
            for (;;) {
                if (closed.get()) {
                    if (readTimedOut) {
                        throw new SocketTimeoutException("Read timed out after " + timeoutMs + "ms");
                    }
                    return -1;
                }
                if (pos >= limit) {
                    return 0;
                }
                int n = guardedRecv(base, pos, limit); // >0 bytes, 0 EAGAIN, -1 EOF, CLOSED if closed
                if (n == CLOSED) {
                    continue; // re-run the top-of-loop closed handling
                }
                if (n > 0) {
                    return n;
                }
                if (n < 0) {
                    return -1; // EOF
                }
                awaitReadable(watchdog == null ? deadlineNanos(timeoutMs) : 0L);
            }
        } finally {
            if (watchdog != null) {
                watchdog.cancel();
            }
        }
    }

    /**
     * One non-blocking write from {@code [base+pos, base+limit)}, for callers that must not hold their buffer
     * while waiting. Pair it with {@link #awaitWritable()}.
     *
     * @return bytes written, or {@code 0} if the socket's send buffer is full
     * @throws IOException if the channel is closed
     */
    public int tryWriteAddress(long base, int pos, int limit) throws IOException {
        int n = guardedSend(base, pos, limit); // >0 bytes, 0 EAGAIN, CLOSED if closed
        if (n == CLOSED) {
            throw new IOException("channel closed");
        }
        return n;
    }

    /**
     * Park until the socket is writable or the channel is closed, with no deadline. Write interest is armed
     * for the wait only.
     */
    public void awaitWritable() throws IOException {
        armEpollOut();
        try {
            awaitWritable(0L);
        } finally {
            disarmEpollOut();
        }
    }

    /**
     * One non-blocking read into {@code [base+pos, base+limit)}, for callers that must not hold their buffer
     * while waiting. Pair it with {@link #awaitReadable()}: read until this returns 0, then wait.
     *
     * @return bytes read ({@code >0}), {@code 0} if nothing is available yet, or {@code -1} on EOF/close
     */
    public int tryReadAddress(long base, int pos, int limit) throws IOException {
        int n = guardedRecv(base, pos, limit); // >0 bytes, 0 EAGAIN, -1 EOF, CLOSED if closed
        return n == CLOSED ? -1 : n;
    }

    /**
     * Park until the socket is readable or the channel is closed, with no deadline. Returns at once if
     * readiness was signalled since the last wait.
     */
    public void awaitReadable() throws IOException {
        awaitReadable(0L);
    }

    private void fireReadTimeout() {
        readTimedOut = true;
        close();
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
    public void writeAddress(long base, int pos, int limit) throws IOException {
        boolean armed = false;
        try {
            while (pos < limit) {
                if (closed.get()) {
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
                awaitWritable(0L); // untimed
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
    public long writev(ByteBuffer[] buffers, int offset, int length) throws IOException {
        int end = offset + length;
        long remaining = remaining(buffers, offset, end);
        long written = 0;
        boolean armed = false;
        try {
            while (remaining > 0) {
                if (closed.get()) {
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
                awaitWritable(0L); // untimed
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
            if (closed.get()) {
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
            if (closed.get()) {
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
            if (closed.get()) {
                return CLOSED;
            }
            return socket.writev(buffers, offset, length, maxBytes);
        } finally {
            fdLock.readLock().unlock();
        }
    }

    private boolean awaitReadable(long deadline) throws InterruptedIOException {
        reader = Thread.currentThread(); // publish waiter (volatile store)
        try {
            while (!readReady && !closed.get()) {
                checkInterrupted();
                if (deadline == 0L) {
                    LockSupport.park(this); // re-check after publishing => no lost wakeup
                } else {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0L) {
                        return false; // timed out
                    }
                    LockSupport.parkNanos(this, remaining);
                    if (!readReady && !closed.get() && System.nanoTime() >= deadline) {
                        return false;
                    }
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
     * @param deadline {@link System#nanoTime()}-relative deadline, or {@code 0} for no deadline
     */
    private boolean awaitWritable(long deadline) throws InterruptedIOException {
        writer = Thread.currentThread();
        try {
            while (!writeReady && !closed.get()) {
                checkInterrupted();
                if (deadline == 0L) {
                    LockSupport.park(this);
                } else {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0L) {
                        return false;
                    }
                    LockSupport.parkNanos(this, remaining);
                    if (!writeReady && !closed.get() && System.nanoTime() >= deadline) {
                        return false;
                    }
                }
            }
        } finally {
            writer = null;
        }
        writeReady = false;
        return true;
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

    // Interest changes name the descriptor by number, like the I/O syscalls, so they run under the same fd read
    // lock and recheck `closed` inside it. Otherwise a thread released by close() could change the interest of
    // whatever connection the kernel has since given the same number to.
    private void armEpollOut() throws IOException {
        if (!epollOutArmed) {
            fdLock.readLock().lock();
            try {
                if (closed.get()) {
                    throw new IOException("channel closed");
                }
                runtime.ctlMod(fd, baseFlags | EpollAccess.EPOLLOUT);
                epollOutArmed = true;
            } finally {
                fdLock.readLock().unlock();
            }
        }
    }

    private void disarmEpollOut() {
        if (epollOutArmed) {
            fdLock.readLock().lock();
            try {
                if (!closed.get()) {
                    runtime.ctlMod(fd, baseFlags);
                }
            } catch (IOException ignore) {
                // channel may be closing; ignore.
            } finally {
                fdLock.readLock().unlock();
            }
            epollOutArmed = false;
        }
    }

    // ---------------------------------------------------------------------
    // Lifecycle / accessors
    // ---------------------------------------------------------------------

    public boolean isOpen() {
        return !closed.get();
    }

    int fd() {
        return fd;
    }

    /**
     * Close the channel. Returns only once the descriptor has been deregistered and closed, whichever caller
     * does it: a second caller waits for the first, so "close() returned" always means the socket is gone.
     */
    public void close() {
        // The write lock is taken first. It waits for any syscall in flight under the read lock (they are
        // non-blocking, so this is brief) and holds off new ones, so socket.close(), which returns the fd number
        // to the kernel, cannot overlap a recv/send/writev/epoll_ctl on that number. It also makes close
        // complete for every caller: one that loses the race blocks here until the winner has finished.
        fdLock.writeLock().lock();
        try {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            // Wake parked waiters. They hold no lock while parked; on waking they see `closed`, either directly
            // or after taking the read lock once this method has released the write lock.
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
            runtime.deregister(fd);
            socket.close();
        } catch (IOException ignore) {
            // best effort
        } finally {
            fdLock.writeLock().unlock();
        }
    }

    private static long deadlineNanos(int timeoutMs) {
        return timeoutMs > 0 ? System.nanoTime() + (long) timeoutMs * 1_000_000L : 0L;
    }

    /**
     * Socket options applied to the native epoll socket before connecting. Because the epoll backend
     * does not go through {@link HttpSocketFactory}, these mirror the options the JDK NIO path would
     * otherwise receive so the two backends are compared on equal footing. {@code null} buffer sizes
     * leave the kernel default (autotuned).
     */
    public record SocketOptions(Integer receiveBufferSize, Integer sendBufferSize, boolean keepAlive) {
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
