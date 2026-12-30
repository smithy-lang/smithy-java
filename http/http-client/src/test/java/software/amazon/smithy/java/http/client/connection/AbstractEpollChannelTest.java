/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.netty.util.HashedWheelTimer;
import io.netty.util.Timer;
import io.netty.util.TimerTask;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.ref.Reference;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.IntToLongFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Shared channel tests for the Linux loopback peer and the simulated peer. */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
abstract class AbstractEpollChannelTest {

    static final EpollChannel.SocketOptions OPTIONS = new EpollChannel.SocketOptions(null, null, true);
    private static final byte[] HELLO = "hello".getBytes(StandardCharsets.US_ASCII);
    static final byte[] WORLD = "world".getBytes(StandardCharsets.US_ASCII);

    private ExecutorService serverPool;
    private HashedWheelTimer timer;
    private final List<EpollChannel> channels = new ArrayList<>();

    // ---------------------------------------------------------------------
    // Test backends
    // ---------------------------------------------------------------------

    abstract void openBackend() throws IOException;

    /** Teardown closes the test channels before this hook checks the backend. */
    abstract void closeBackend() throws IOException;

    abstract EpollRuntime runtime();

    abstract EpollKernel kernel();

    abstract InetSocketAddress remote();

    abstract Socket accept() throws IOException;

    abstract InetSocketAddress refusingRemote() throws IOException;

    /** Keep the handshake pending. Skip the test if the host cannot supply a stalled connection. */
    abstract Stalled stalledRemote() throws IOException;

    /**
     * Keep the socket open after {@code channel} closes. Run the returned action once to release the reference.
     */
    abstract Runnable holdOpen(EpollChannel channel) throws IOException;

    interface Stalled extends AutoCloseable {
        InetSocketAddress remote();

        @Override
        void close() throws IOException;
    }

    @BeforeEach
    void setUp() throws IOException {
        openBackend();
        serverPool = Executors.newCachedThreadPool();
        timer = new HashedWheelTimer(1, TimeUnit.MILLISECONDS);
    }

    @AfterEach
    void tearDown() throws IOException {
        try {
            synchronized (channels) {
                channels.forEach(EpollChannel::close);
            }
            serverPool.shutdownNow();
            timer.stop();
        } finally {
            closeBackend();
        }
    }

    // ---------------------------------------------------------------------
    // Round trips and end of stream
    // ---------------------------------------------------------------------

    @Test
    void platformThreadRoundTrip() throws Exception {
        assertFalse(Thread.currentThread().isVirtual());
        Future<?> peer = serve(socket -> {
            assertArrayEquals(HELLO, readExactly(socket.getInputStream(), HELLO.length));
            Thread.sleep(150); // Give the client time to enter the kernel wait.
            socket.getOutputStream().write(WORLD);
            socket.getOutputStream().flush();
            return null;
        });
        EpollChannel ch = connect(timer);
        write(ch, HELLO);
        assertArrayEquals(WORLD, read(ch, WORLD.length, 5_000));
        assertTrue(ch.readKernelWaits() >= 1, "the read must have waited in the kernel");
        assertEquals(0, ch.readParks(), "a platform thread never parks for the reactor");
        assertFalse(ch.isRegistered(), "a platform-only channel is never registered with the reactor");
        peer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void virtualThreadRoundTrip() throws Exception {
        Future<?> peer = serve(socket -> {
            readExactly(socket.getInputStream(), HELLO.length);
            Thread.sleep(150);
            socket.getOutputStream().write(WORLD);
            socket.getOutputStream().flush();
            return null;
        });
        byte[] reply = onVirtualThread(() -> {
            assertTrue(Thread.currentThread().isVirtual());
            EpollChannel ch = connect(timer);
            write(ch, HELLO);
            return read(ch, WORLD.length, 5_000);
        });
        assertArrayEquals(WORLD, reply);
        peer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void peerCloseReadsAsEof() throws Exception {
        Future<?> peer = serve(socket -> {
            readExactly(socket.getInputStream(), HELLO.length);
            socket.close();
            return null;
        });
        EpollChannel ch = connect(timer);
        write(ch, HELLO);
        assertEquals(-1, read1(ch, 5_000));
        peer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void aPeerResetEndsABlockedReadOnBothKindsOfThread() throws Exception {
        for (boolean virtual : new boolean[] {false, true}) {
            Future<?> peer = serve(socket -> {
                readExactly(socket.getInputStream(), HELLO.length);
                Thread.sleep(100);
                socket.setSoLinger(true, 0); // A zero linger time makes close send RST.
                return null;
            });
            EpollChannel ch = connect(timer);
            Callable<Integer> body = () -> {
                write(ch, HELLO);
                try {
                    return read1(ch, 5_000);
                } catch (SocketTimeoutException e) {
                    throw e;
                } catch (IOException reset) {
                    return -1; // Either EOF or a reset can end the read.
                }
            };
            assertEquals(-1, virtual ? onVirtualThread(body) : body.call());
            peer.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void connectToAClosedPortFails() throws IOException {
        var remote = refusingRemote();
        assertThrows(ConnectException.class, () -> EpollChannel.connect(runtime(), remote, 2_000, OPTIONS, timer));
    }

    @Test
    void aSocketHasNoPeerUntilItsHandshakeCompletes() throws Exception {
        // What the connect relies on to tell a completed handshake from one in progress.
        try (Stalled stalled = stalledRemote()) {
            EpollKernel.Sock pending = kernel().newSocket();
            try {
                assertFalse(pending.connect(stalled.remote()));
                assertTrue(pending.finishConnect(), "no pending error during the handshake");
                assertFalse(pending.isConnected());
            } finally {
                pending.close();
            }
        }
        serve(socket -> null);
        EpollChannel ch = connect(null);
        EpollKernel.Sock connected = kernel().newSocket();
        try {
            connected.connect(remote());
            awaitCondition(connected::isConnected, "the handshake completes");
        } finally {
            connected.close();
        }
        ch.close();
    }

    @Test
    void aGatheringWriteSendsEveryBufferInOrder() throws Exception {
        // Exceed IOV_MAX to force a second writev. Prefix each buffer to detect writes from the wrong position.
        int buffers = 1500;
        int each = 7;
        byte[] expected = new byte[buffers * each];
        ByteBuffer[] vector = new ByteBuffer[buffers];
        for (int i = 0; i < buffers; i++) {
            vector[i] = ByteBuffer.allocateDirect(3 + each);
            vector[i].put(new byte[] {-1, -1, -1});
            for (int j = 0; j < each; j++) {
                byte value = (byte) ((i * each + j) % 251);
                expected[i * each + j] = value;
                vector[i].put(value);
            }
            vector[i].flip().position(3);
        }
        Future<?> peer = serve(socket -> {
            assertArrayEquals(expected, readExactly(socket.getInputStream(), expected.length));
            return null;
        });
        EpollChannel ch = connect(timer);
        assertEquals(expected.length, ch.writev(vector, 0, vector.length));
        peer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void writeBackPressureBlocksUntilThePeerDrains() throws Exception {
        int total = 32 * 1024 * 1024; // Exceed the socket buffer capacity.
        AtomicLong drained = new AtomicLong();
        Future<?> peer = serve(socket -> {
            Thread.sleep(300); // let the client fill the socket buffers and hit EAGAIN
            InputStream in = socket.getInputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while (drained.get() < total && (n = in.read(buf)) >= 0) {
                drained.addAndGet(n);
            }
            return null;
        });
        EpollChannel ch = connect(timer);
        int half = total / 2;
        ByteBuffer first = ByteBuffer.allocateDirect(half);
        try {
            ch.writeAddress(address(first), 0, half);
        } finally {
            Reference.reachabilityFence(first); // the raw address must not outlive its buffer
        }
        ByteBuffer[] rest = {ByteBuffer.allocateDirect(half / 2), ByteBuffer.allocateDirect(half - half / 2)};
        assertEquals(half, ch.writev(rest, 0, rest.length));
        peer.get(30, TimeUnit.SECONDS);
        assertEquals(total, drained.get());
    }

    @Test
    void writeBackPressureOnAVirtualThreadBlocksUntilThePeerDrains() throws Exception {
        // A virtual thread waits for room through the reactor, which has to watch the socket for it.
        int total = 32 * 1024 * 1024;
        AtomicLong drained = new AtomicLong();
        Future<?> peer = serve(socket -> {
            Thread.sleep(300); // let the client fill the socket buffers and hit EAGAIN
            InputStream in = socket.getInputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while (drained.get() < total && (n = in.read(buf)) >= 0) {
                drained.addAndGet(n);
            }
            return null;
        });
        EpollChannel ch = connect(timer);
        int half = total / 2;
        long written = onVirtualThread(() -> {
            // The gathering write goes first, so that it is the one that finds the socket full.
            ByteBuffer[] first = {ByteBuffer.allocateDirect(half / 2), ByteBuffer.allocateDirect(half - half / 2)};
            long n = ch.writev(first, 0, first.length);
            write(ch, new byte[half]);
            return n;
        });
        assertEquals(half, written);
        peer.get(30, TimeUnit.SECONDS);
        assertEquals(total, drained.get());
    }

    @Test
    void aGatheringWriteSkipsEmptyBuffersAndGoesOnAfterAPartialWrite() throws Exception {
        // Three large buffers do not fit into the socket at once, so the write goes on from inside a
        // buffer. The empty buffers in between have nothing to send.
        int each = 8 * 1024 * 1024;
        byte[] expected = new byte[3 * each];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = (byte) (i * 31 + (i >>> 13));
        }
        ByteBuffer[] vector = new ByteBuffer[7];
        for (int i = 0; i < vector.length; i++) {
            if (i % 2 == 0) {
                vector[i] = ByteBuffer.allocateDirect(0);
            } else {
                vector[i] = ByteBuffer.allocateDirect(each);
                vector[i].put(expected, (i / 2) * each, each).flip();
            }
        }
        Future<?> peer = serve(socket -> {
            Thread.sleep(200); // let the client fill the socket buffers first
            assertArrayEquals(expected, readExactly(socket.getInputStream(), expected.length));
            return null;
        });
        EpollChannel ch = connect(timer);
        assertEquals(expected.length, ch.writev(vector, 0, vector.length));
        peer.get(30, TimeUnit.SECONDS);
    }

    @Test
    void aPeerResetEndsAVirtualWriteThatWaitsOnBackPressure() throws Exception {
        Future<?> peer = serve(socket -> {
            Thread.sleep(300); // let the client fill the socket buffers and park
            socket.setSoLinger(true, 0); // A zero linger time makes close send RST.
            return null;
        });
        EpollChannel ch = connect(timer);
        Throwable thrown = onVirtualThread(() -> {
            try {
                write(ch, new byte[32 * 1024 * 1024]);
                return null;
            } catch (Throwable t) {
                return t;
            }
        });
        assertTrue(thrown instanceof IOException, "the reset must end the write, got " + thrown);
        peer.get(10, TimeUnit.SECONDS);
    }

    // ---------------------------------------------------------------------
    // Close
    // ---------------------------------------------------------------------

    @Test
    void closeWakesABlockedReaderOnBothKindsOfThread() throws Exception {
        for (boolean virtual : new boolean[] {false, true}) {
            serve(socket -> {
                Thread.sleep(5_000);
                return null;
            });
            EpollChannel ch = connect(null);
            CompletableFuture<Integer> result = startRead1(ch, 0, virtual);
            Thread.sleep(200); // let the reader block
            ch.close();
            assertEquals(-1, result.get(5, TimeUnit.SECONDS), "a closed channel reads as EOF");
        }
    }

    @Test
    void oneCloseEndsAReaderAndAWriterThatBothWaitInTheKernel() throws Exception {
        serve(socket -> {
            Thread.sleep(5_000); // never reads, never writes
            return null;
        });
        EpollChannel ch = connect(null);
        ch.kernelWaitSliceMs(30_000); // so that only the kick of the close can end either wait in time
        CompletableFuture<Integer> read = startRead1(ch, 0, false);
        CompletableFuture<Throwable> write = new CompletableFuture<>();
        Thread.ofPlatform().daemon().start(() -> {
            try {
                write(ch, new byte[32 * 1024 * 1024]);
                write.complete(null);
            } catch (Throwable t) {
                write.complete(t);
            }
        });
        awaitCondition(() -> ch.readKernelWaits() > 0 && ch.writeKernelWaits() > 0, "both threads wait in the kernel");
        ch.close();
        assertEquals(-1, read.get(5, TimeUnit.SECONDS));
        assertTrue(write.get(5, TimeUnit.SECONDS) instanceof IOException, "close must end the blocked write");
    }

    @Test
    void aClosedChannelIsGoneFromTheReactorAndStaysUsableFromOtherThreads() throws Exception {
        serve(socket -> {
            Thread.sleep(5_000);
            return null;
        });
        EpollChannel ch = connect(null, 0L); // no bounded wait: the read parks and registers
        int fd = ch.fd();
        CompletableFuture<Integer> parked = startRead1(ch, 0, true);
        awaitCondition(ch::isRegistered, "the reader registers with the reactor");
        assertEquals(ch, runtime().channelAt(fd));
        Thread closer = Thread.ofPlatform().start(ch::close);
        closer.join(5_000);
        assertEquals(-1, parked.get(5, TimeUnit.SECONDS));
        assertTrue(runtime().channelAt(fd) != ch, "the closed channel is still in the table of the reactor");
        // The closing thread is gone. Calls from other threads must not wait for anything it held.
        for (boolean virtual : new boolean[] {false, true}) {
            assertEquals(-1, startRead1(ch, 0, virtual).get(5, TimeUnit.SECONDS));
            Callable<Throwable> write = () -> {
                try {
                    write(ch, HELLO);
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            };
            Throwable thrown = virtual ? onVirtualThread(write) : CompletableFuture.supplyAsync(() -> {
                try {
                    return write.call();
                } catch (Exception e) {
                    return e;
                }
            }).get(5, TimeUnit.SECONDS);
            assertTrue(thrown instanceof IOException, "a write on a closed channel must fail, got " + thrown);
        }
    }

    @Test
    void aWatchdogThatLosesToAnOrdinaryCloseDoesNotRelabelIt() throws Exception {
        // Platform threads wait in the kernel with their own deadline and never arm the watchdog.
        for (boolean virtual : new boolean[] {true}) {
            ManualTimer manual = new ManualTimer();
            serve(socket -> {
                Thread.sleep(5_000);
                return null;
            });
            EpollChannel ch = connect(manual);
            CompletableFuture<Integer> result = startRead1(ch, 400, virtual);
            manual.awaitTask();
            ch.close();
            assertEquals(-1, result.get(5, TimeUnit.SECONDS), "the close came first, so the read sees EOF");
            manual.runLastTask();
            assertEquals(-1, read1(ch, 400), "the losing watchdog must not turn the close into a timeout");
        }
    }

    @Test
    void closeEndsEveryReaderThatOverlapsOnOneChannel() throws Exception {
        for (boolean virtual : new boolean[] {false, true}) {
            serve(socket -> {
                Thread.sleep(5_000);
                return null;
            });
            EpollChannel ch = connect(null);
            List<CompletableFuture<Integer>> results = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                results.add(startRead1(ch, 0, virtual));
            }
            Thread.sleep(300); // let all three block
            ch.close();
            for (CompletableFuture<Integer> result : results) {
                assertEquals(-1, result.get(5, TimeUnit.SECONDS), "every overlapping reader must see the close");
            }
        }
    }

    @Test
    void aTimedReadThatWaitsForAnotherReaderKeepsItsDeadline() throws Exception {
        for (boolean virtual : new boolean[] {false, true}) {
            serve(socket -> {
                Thread.sleep(5_000);
                return null;
            });
            EpollChannel ch = connect(timer);
            CompletableFuture<Integer> first = startRead1(ch, 0, virtual); // untimed, holds the read direction
            Thread.sleep(200);
            long start = System.nanoTime();
            CompletableFuture<Integer> second = startRead1(ch, 200, virtual);
            ExecutionException e = assertThrows(ExecutionException.class, () -> second.get(3, TimeUnit.SECONDS));
            long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();
            assertTrue(e.getCause() instanceof SocketTimeoutException, "got " + e.getCause());
            assertTrue(elapsedMs < 1_500, "a 200 ms read waited " + elapsedMs + " ms behind another reader");
            // A read timeout closes the channel, which also ends the first reader.
            ExecutionException first1 = assertThrows(ExecutionException.class, () -> first.get(5, TimeUnit.SECONDS));
            assertTrue(first1.getCause() instanceof SocketTimeoutException, "got " + first1.getCause());
        }
    }

    @Test
    void overlappingWritersBothFinishWhenThePeerDrains() throws Exception {
        for (boolean virtual : new boolean[] {false, true}) {
            int each = 16 * 1024 * 1024; // each write alone is larger than the loopback socket buffers
            AtomicLong drained = new AtomicLong();
            Future<?> peer = serve(socket -> {
                Thread.sleep(400); // Give both writers time to block.
                InputStream in = socket.getInputStream();
                byte[] buf = new byte[64 * 1024];
                int n;
                while (drained.get() < 2L * each && (n = in.read(buf)) >= 0) {
                    drained.addAndGet(n);
                }
                return null;
            });
            EpollChannel ch = connect(timer);
            Callable<Object> viaWriteAddress = () -> {
                write(ch, new byte[each]);
                return null;
            };
            Callable<Object> viaWritev = () -> {
                ByteBuffer[] bufs = {ByteBuffer.allocateDirect(each / 2), ByteBuffer.allocateDirect(each / 2)};
                return ch.writev(bufs, 0, bufs.length);
            };
            List<CompletableFuture<Object>> writers = new ArrayList<>();
            for (Callable<Object> body : List.of(viaWriteAddress, viaWritev)) {
                CompletableFuture<Object> done = new CompletableFuture<>();
                writers.add(done);
                Runnable run = () -> {
                    try {
                        done.complete(body.call());
                    } catch (Throwable t) {
                        done.completeExceptionally(t);
                    }
                };
                if (virtual) {
                    Thread.ofVirtual().start(run);
                } else {
                    Thread.ofPlatform().daemon().start(run);
                }
            }
            for (CompletableFuture<Object> writer : writers) {
                writer.get(30, TimeUnit.SECONDS);
            }
            peer.get(30, TimeUnit.SECONDS);
            assertEquals(2L * each, drained.get());
        }
    }

    @Test
    void overlappingReadersAreEachWokenForOneByte() throws Exception {
        Future<?> peer = serve(socket -> {
            Thread.sleep(300); // Give the readers time to block.
            for (int i = 0; i < 3; i++) {
                socket.getOutputStream().write('a' + i);
                socket.getOutputStream().flush();
                Thread.sleep(50);
            }
            Thread.sleep(500);
            return null;
        });
        EpollChannel ch = connect(timer);
        List<CompletableFuture<Integer>> results = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            results.add(startRead1(ch, 5_000, true));
        }
        for (CompletableFuture<Integer> result : results) {
            assertEquals(1, result.get(10, TimeUnit.SECONDS), "each reader must be woken for one byte");
        }
        peer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void closeEndsAWriterThatWaitsOnBackPressure() throws Exception {
        // A blocked virtual writer can still have EPOLLOUT armed when the channel closes.
        for (boolean virtual : new boolean[] {false, true}) {
            serve(socket -> {
                Thread.sleep(5_000);
                return null;
            });
            EpollChannel ch = connect(timer);
            CompletableFuture<Throwable> thrown = new CompletableFuture<>();
            Runnable run = () -> {
                try {
                    write(ch, new byte[32 * 1024 * 1024]);
                    thrown.complete(null);
                } catch (Throwable t) {
                    thrown.complete(t);
                }
            };
            if (virtual) {
                Thread.ofVirtual().start(run);
            } else {
                Thread.ofPlatform().daemon().start(run);
            }
            Thread.sleep(300); // let the writer fill the socket buffers and block
            ch.close();
            assertTrue(thrown.get(5, TimeUnit.SECONDS) instanceof IOException, "close must end the blocked write");
        }
    }

    @Test
    void anOrdinaryCloseBeforeTheDeadlineReadsAsEofAndStaysEof() throws Exception {
        for (boolean virtual : new boolean[] {false, true}) {
            serve(socket -> {
                Thread.sleep(5_000);
                return null;
            });
            EpollChannel ch = connect(timer);
            CompletableFuture<Integer> result = startRead1(ch, 400, virtual);
            Thread.sleep(100);
            ch.close();
            assertEquals(-1, result.get(5, TimeUnit.SECONDS), "the close came first, so the read sees EOF");
            Thread.sleep(500); // past the first read's deadline
            assertEquals(-1, read1(ch, 400), "a later read must not report the stale deadline as a timeout");
        }
    }

    // ---------------------------------------------------------------------
    // Read deadline
    // ---------------------------------------------------------------------

    @Test
    void aTimedReadTimesOutWithTheWheelTimer() throws Exception {
        assertReadTimesOut(timer, false);
        assertReadTimesOut(timer, true);
    }

    @Test
    void aTimedReadTimesOutWithoutAWheelTimer() throws Exception {
        assertReadTimesOut(null, false);
        assertReadTimesOut(null, true);
    }

    @Test
    void aWakeWithoutDataDoesNotRestartTheDeadline() throws Exception {
        for (boolean virtual : new boolean[] {false, true}) {
            serve(socket -> {
                Thread.sleep(3_000);
                return null;
            });
            EpollChannel ch = connect(null);
            long start = System.nanoTime();
            CompletableFuture<Integer> result = startRead1(ch, 400, virtual);
            Thread.sleep(300);
            ch.onReady(EpollKernel.EPOLLIN); // a readiness edge with no bytes behind it
            ExecutionException e = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
            long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();
            assertTrue(e.getCause() instanceof SocketTimeoutException, "got " + e.getCause());
            assertTrue(elapsedMs < 600, "a 400 ms deadline restarted at the 300 ms wake: " + elapsedMs + " ms");
        }
    }

    private void assertReadTimesOut(Timer readTimer, boolean virtual) throws Exception {
        Future<?> peer = serve(socket -> {
            readExactly(socket.getInputStream(), HELLO.length);
            Thread.sleep(3_000);
            return null;
        });
        EpollChannel ch = connect(readTimer);
        Callable<Throwable> body = () -> {
            write(ch, HELLO);
            try {
                read(ch, 1, 200);
                return null;
            } catch (Throwable t) {
                return t;
            }
        };
        long start = System.nanoTime();
        Throwable thrown = virtual ? onVirtualThread(body) : body.call();
        long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();
        assertTrue(thrown instanceof SocketTimeoutException, "expected SocketTimeoutException, got " + thrown);
        // The upper bound only has to tell a timeout from the peer closing at 3 s.
        assertTrue(elapsedMs >= 150 && elapsedMs < 2_500, "200 ms deadline took " + elapsedMs + " ms");
        assertFalse(ch.isOpen(), "a timed-out read leaves the channel closed");
        peer.cancel(true);
    }

    @Test
    void aReplyThatArrivesAfterTheDeadlineIsNotAcceptedOnAPlatformThread() throws Exception {
        assertALateReplyIsRefused(false);
    }

    @Test
    void aReplyThatArrivesAfterTheDeadlineIsNotAcceptedOnAVirtualThread() throws Exception {
        assertALateReplyIsRefused(true);
    }

    private void assertALateReplyIsRefused(boolean virtual) throws Exception {
        // A reply can arrive after the deadline but before the wheel timer fires. Only the reader can reject it then.
        ManualTimer neverFires = new ManualTimer();
        Future<?> peer = serve(socket -> {
            readExactly(socket.getInputStream(), HELLO.length);
            Thread.sleep(300); // well after the 50 ms deadline
            socket.getOutputStream().write(WORLD);
            socket.getOutputStream().flush();
            Thread.sleep(500);
            return null;
        });
        EpollChannel ch = connect(neverFires);
        Callable<Throwable> body = () -> {
            write(ch, HELLO);
            try {
                read(ch, 1, 50);
                return null;
            } catch (Throwable t) {
                return t;
            }
        };
        Throwable thrown = virtual ? onVirtualThread(body) : body.call();
        assertTrue(thrown instanceof SocketTimeoutException, "expected SocketTimeoutException, got " + thrown);
        assertFalse(ch.isOpen());
        peer.cancel(true);
    }

    // ---------------------------------------------------------------------
    // Interrupts
    // ---------------------------------------------------------------------

    @Test
    void anInterruptEndsABlockedReadAndKeepsTheFlagSet() throws Exception {
        for (boolean virtual : new boolean[] {false, true}) {
            serve(socket -> {
                Thread.sleep(5_000);
                return null;
            });
            EpollChannel ch = connect(null);
            CompletableFuture<Boolean> flagKept = new CompletableFuture<>();
            AtomicReference<Throwable> thrown = new AtomicReference<>();
            Runnable body = () -> {
                try {
                    read1(ch, 0);
                } catch (Throwable t) {
                    thrown.set(t);
                } finally {
                    flagKept.complete(Thread.currentThread().isInterrupted());
                }
            };
            Thread reader = virtual ? Thread.ofVirtual().start(body) : Thread.ofPlatform().daemon().start(body);
            Thread.sleep(200); // let the reader block
            reader.interrupt();
            assertTrue(flagKept.get(5, TimeUnit.SECONDS), "the interrupt flag must stay set");
            assertTrue(thrown.get() instanceof InterruptedIOException, "got " + thrown.get());
        }
    }

    // ---------------------------------------------------------------------
    // Watchdog
    // ---------------------------------------------------------------------

    @Test
    void aWatchdogThatRunsAfterItsReadCompletedDoesNotCloseTheChannel() throws Exception {
        // The timer worker can claim a task before the read cancels it. Its callback can run during the next exchange.
        ManualTimer manual = new ManualTimer();
        Future<?> peer = serve(socket -> {
            readExactly(socket.getInputStream(), HELLO.length);
            manual.awaitTask(); // Wait for the watchdog before sending the reply.
            socket.getOutputStream().write(WORLD);
            socket.getOutputStream().flush();
            readExactly(socket.getInputStream(), HELLO.length);
            socket.getOutputStream().write(WORLD);
            socket.getOutputStream().flush();
            return null;
        });
        EpollChannel ch = connect(manual);
        onVirtualThread(() -> {
            write(ch, HELLO);
            return read(ch, WORLD.length, 5_000);
        });
        manual.runLastTask();
        assertTrue(ch.isOpen(), "a late watchdog must not close the channel");
        write(ch, HELLO);
        assertArrayEquals(WORLD, read(ch, WORLD.length, 5_000), "the connection must still be usable");
        peer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void aWatchdogThatClaimsAReadWithDataInHandTimesTheReadOut() throws Exception {
        // Run the watchdog inside cancel() after recv returns bytes.
        // Platform threads wait in the kernel with their own deadline and never arm the watchdog.
        for (boolean virtual : new boolean[] {true}) {
            ManualTimer manual = new ManualTimer();
            manual.fireOnCancel = true;
            Future<?> peer = serve(socket -> {
                readExactly(socket.getInputStream(), HELLO.length);
                manual.awaitTask();
                socket.getOutputStream().write(WORLD);
                socket.getOutputStream().flush();
                Thread.sleep(500);
                return null;
            });
            EpollChannel ch = connect(manual);
            Callable<Throwable> body = () -> {
                write(ch, HELLO);
                try {
                    read(ch, 1, 5_000);
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            };
            Throwable thrown = virtual ? onVirtualThread(body) : body.call();
            assertTrue(thrown instanceof SocketTimeoutException, "expected SocketTimeoutException, got " + thrown);
            assertFalse(ch.isOpen());
            peer.cancel(true);
        }
    }

    @Test
    void aWatchdogThatFiresDuringItsReadTimesTheReadOut() throws Exception {
        ManualTimer manual = new ManualTimer();
        serve(socket -> {
            Thread.sleep(5_000);
            return null;
        });
        EpollChannel ch = connect(manual);
        CompletableFuture<Integer> result = startRead1(ch, 5_000, true);
        manual.awaitTask();
        manual.runLastTask();
        ExecutionException e = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
        assertTrue(e.getCause() instanceof SocketTimeoutException, "got " + e.getCause());
        assertFalse(ch.isOpen());
    }

    @Test
    void aReadThatStartsAfterTheTimerStoppedStillTimesOut() throws Exception {
        // A leased connection can outlive its pool's timer. The stopped timer rejects new watchdog tasks.
        HashedWheelTimer stopped = new HashedWheelTimer(1, TimeUnit.MILLISECONDS);
        stopped.start();
        stopped.stop();
        for (boolean virtual : new boolean[] {false, true}) {
            serve(socket -> {
                Thread.sleep(3_000);
                return null;
            });
            EpollChannel ch = connect(stopped);
            CompletableFuture<Integer> result = startRead1(ch, 200, virtual);
            ExecutionException e =
                    assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
            assertTrue(e.getCause() instanceof SocketTimeoutException, "got " + e.getCause());
        }
    }

    @Test
    void aReadParkedWhenTheTimerStopsKeepsItsDeadline() throws Exception {
        // Platform threads wait in the kernel with their own deadline and never arm the watchdog.
        for (boolean virtual : new boolean[] {true}) {
            HashedWheelTimer poolTimer = new HashedWheelTimer(1, TimeUnit.MILLISECONDS);
            CountingTimer counting = new CountingTimer(poolTimer);
            serve(socket -> {
                Thread.sleep(5_000);
                return null;
            });
            EpollChannel ch = connect(counting);
            long start = System.nanoTime();
            CompletableFuture<Integer> result = startRead1(ch, 600, virtual);
            counting.awaitArmed();
            HttpConnectionPool.stopAndExpire(poolTimer);
            ExecutionException e = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
            long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();
            assertTrue(e.getCause() instanceof SocketTimeoutException, "got " + e.getCause());
            assertTrue(e.getCause().getMessage().contains("600ms"), e.getCause().getMessage());
            assertTrue(elapsedMs >= 500 && elapsedMs < 3_000,
                    "the read must end at its own 600 ms deadline, took " + elapsedMs + " ms");
        }
    }

    @Test
    void aReadParkedWhenTheTimerStopsStillGetsItsReply() throws Exception {
        // Platform threads wait in the kernel with their own deadline and never arm the watchdog.
        for (boolean virtual : new boolean[] {true}) {
            HashedWheelTimer poolTimer = new HashedWheelTimer(1, TimeUnit.MILLISECONDS);
            CountingTimer counting = new CountingTimer(poolTimer);
            CompletableFuture<Void> reply = new CompletableFuture<>();
            Future<?> peer = serve(socket -> {
                reply.get(10, TimeUnit.SECONDS);
                socket.getOutputStream().write(WORLD);
                socket.getOutputStream().flush();
                Thread.sleep(500);
                return null;
            });
            EpollChannel ch = connect(counting);
            CompletableFuture<Integer> result = startRead1(ch, 10_000, virtual);
            counting.awaitArmed();
            HttpConnectionPool.stopAndExpire(poolTimer);
            Thread.sleep(100);
            reply.complete(null);
            assertEquals(1, result.get(5, TimeUnit.SECONDS), "closing the pool must not abort a read in flight");
            peer.cancel(true);
        }
    }

    // ---------------------------------------------------------------------
    // Platform threads: kernel wait
    // ---------------------------------------------------------------------

    @Test
    void closeKicksAPlatformReaderOutOfTheKernel() throws Exception {
        serve(socket -> {
            Thread.sleep(10_000);
            return null;
        });
        EpollChannel ch = connect(null);
        ch.kernelWaitSliceMs(30_000); // The slice exceeds the five-second assertion timeout.
        CompletableFuture<Integer> result = startRead1(ch, 0, false);
        awaitCondition(() -> ch.readKernelWaits() >= 1, "the reader registered with its kernel waiter");
        ch.close();
        assertEquals(-1, result.get(5, TimeUnit.SECONDS), "close must kick the reader out of epoll_wait");
    }

    @Test
    void closeKicksAPlatformWriterOutOfTheKernel() throws Exception {
        serve(socket -> {
            Thread.sleep(10_000);
            return null;
        });
        EpollChannel ch = connect(null);
        ch.kernelWaitSliceMs(30_000);
        long before = ch.writeKernelWaits(); // a connect that had to wait counts here too
        CompletableFuture<Throwable> thrown = new CompletableFuture<>();
        Thread.ofPlatform().daemon().start(() -> {
            try {
                write(ch, new byte[32 * 1024 * 1024]);
                thrown.complete(null);
            } catch (Throwable t) {
                thrown.complete(t);
            }
        });
        awaitCondition(() -> ch.writeKernelWaits() > before, "the writer blocked on back-pressure");
        ch.close();
        assertTrue(thrown.get(5, TimeUnit.SECONDS) instanceof IOException, "close must end the blocked write");
    }

    @Test
    void anInterruptEndsAPlatformWriteBlockedInTheKernel() throws Exception {
        serve(socket -> {
            Thread.sleep(10_000);
            return null;
        });
        EpollChannel ch = connect(null);
        long before = ch.writeKernelWaits();
        CompletableFuture<Throwable> thrown = new CompletableFuture<>();
        Thread writer = Thread.ofPlatform().daemon().start(() -> {
            try {
                write(ch, new byte[32 * 1024 * 1024]);
                thrown.complete(null);
            } catch (Throwable t) {
                thrown.complete(t);
            }
        });
        awaitCondition(() -> ch.writeKernelWaits() > before, "the writer blocked on back-pressure");
        writer.interrupt();
        assertTrue(thrown.get(5, TimeUnit.SECONDS) instanceof InterruptedIOException);
    }

    @Test
    void aPendingInterruptStopsAPlatformReadBeforeItWaits() throws Exception {
        serve(socket -> {
            Thread.sleep(10_000);
            return null;
        });
        EpollChannel ch = connect(null);
        CompletableFuture<Throwable> thrown = new CompletableFuture<>();
        Thread.ofPlatform().daemon().start(() -> {
            Thread.currentThread().interrupt();
            try {
                read1(ch, 0);
                thrown.complete(null);
            } catch (Throwable t) {
                thrown.complete(t);
            }
        });
        assertTrue(thrown.get(5, TimeUnit.SECONDS) instanceof InterruptedIOException);
        assertEquals(0, ch.readKernelWaits(), "the read must not enter the kernel wait");
    }

    @Test
    void anInterruptWinsOverDataThatArrivesInTheSameKernelWait() throws Exception {
        CompletableFuture<Void> sendNow = new CompletableFuture<>();
        Future<?> peer = serve(socket -> {
            sendNow.get(10, TimeUnit.SECONDS);
            socket.getOutputStream().write(WORLD);
            socket.getOutputStream().flush();
            Thread.sleep(500);
            return null;
        });
        EpollChannel ch = connect(null);
        ch.kernelWaitSliceMs(30_000); // Data wakes the kernel wait after the interrupt.
        CompletableFuture<Throwable> thrown = new CompletableFuture<>();
        Thread reader = Thread.ofPlatform().daemon().start(() -> {
            try {
                read1(ch, 0);
                thrown.complete(null);
            } catch (Throwable t) {
                thrown.complete(t);
            }
        });
        awaitCondition(() -> ch.readKernelWaits() >= 1, "the reader registered with its kernel waiter");
        reader.interrupt();
        sendNow.complete(null);
        assertTrue(thrown.get(5, TimeUnit.SECONDS) instanceof InterruptedIOException,
                "the read must report the interrupt, not return the data");
        peer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void manyPlatformThreadsRoundTripConcurrently() throws Exception {
        int threads = 16;
        int rounds = 50;
        Future<?> acceptor = serverPool.submit(() -> {
            for (int i = 0; i < threads; i++) {
                Socket socket = accept();
                serverPool.submit(() -> echo(socket, rounds, round -> 1));
            }
            return null;
        });
        List<Future<Integer>> clients = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int t = 0; t < threads; t++) {
                int id = t;
                clients.add(pool.submit(() -> {
                    EpollChannel ch = connect(timer);
                    byte[] payload = ("thread-" + id + "-").getBytes(StandardCharsets.US_ASCII);
                    for (int r = 0; r < rounds; r++) {
                        write(ch, payload);
                        assertArrayEquals(payload, read(ch, payload.length, 10_000));
                    }
                    return rounds;
                }));
            }
            for (Future<Integer> f : clients) {
                assertEquals(rounds, f.get(30, TimeUnit.SECONDS));
            }
        }
        acceptor.get(10, TimeUnit.SECONDS);
    }

    @Test
    void platformReadsOnARegisteredChannelDropTheReactorRegistration() throws Exception {
        int platformRounds = 20;
        Future<?> peer = serve(socket -> echo(socket, platformRounds + 1, round -> round == 0 ? 150 : 5));
        EpollChannel ch = connect(timer, 0L); // Disable the bounded wait for the virtual read.
        onVirtualThread(() -> {
            write(ch, HELLO);
            return read(ch, HELLO.length, 5_000);
        });
        assertTrue(ch.isRegistered(), "the virtual read parked and registered the channel");
        for (int i = 0; i < platformRounds; i++) {
            write(ch, WORLD);
            assertArrayEquals(WORLD, read(ch, WORLD.length, 5_000));
        }
        assertFalse(ch.isRegistered(), "sixteen kernel-wait reads in a row drop the registration");
        peer.get(10, TimeUnit.SECONDS);
    }

    // ---------------------------------------------------------------------
    // Virtual threads: bounded kernel wait before parking
    // ---------------------------------------------------------------------

    @Test
    void aPromptReplyIsServedByTheBoundedWaitWithoutParking() throws Exception {
        Future<?> peer = serve(socket -> echo(socket, 3, round -> 50));
        EpollChannel ch = connect(timer, Duration.ofMillis(900).toNanos());
        onVirtualThread(() -> {
            for (int i = 0; i < 3; i++) {
                write(ch, HELLO);
                assertArrayEquals(HELLO, read(ch, HELLO.length, 5_000));
            }
            return null;
        });
        assertEquals(3, ch.fastWaitSocketWakes(), "each reply must end a bounded kernel wait");
        assertEquals(0, ch.readParks(), "the reader must not have parked for the reactor");
        assertFalse(ch.isRegistered());
        long ewmaMs = Duration.ofNanos(ch.readinessEwmaNanos()).toMillis();
        assertTrue(ewmaMs >= 30 && ewmaMs < 900, "EWMA should reflect the ~50 ms reply latency, was " + ewmaMs);
        peer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void aSlowPeerMakesTheReaderParkAndTurnsTheBoundedWaitOff() throws Exception {
        Future<?> peer = serve(socket -> echo(socket, 2, round -> 150));
        EpollChannel ch = connect(timer, Duration.ofMillis(1).toNanos());
        onVirtualThread(() -> {
            for (int i = 0; i < 2; i++) {
                write(ch, HELLO);
                assertArrayEquals(HELLO, read(ch, HELLO.length, 5_000));
                assertTrue(ch.readinessEwmaNanos() > Duration.ofMillis(1).toNanos(),
                        "a slow reply must push the latency average over the bound");
            }
            return null;
        });
        assertTrue(ch.readParks() >= 2, "both replies arrive through a reactor park");
        assertEquals(0, ch.fastWaitSocketWakes(), "no reply arrives inside the 1 ms bound");
        peer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void theBoundedWaitCanBeTurnedOff() throws Exception {
        Future<?> peer = serve(socket -> echo(socket, 1, round -> 20));
        EpollChannel ch = connect(timer, 0L);
        onVirtualThread(() -> {
            write(ch, HELLO);
            return read(ch, HELLO.length, 5_000);
        });
        assertEquals(0L, ch.readinessEwmaNanos(), "a disabled bounded wait records nothing");
        assertEquals(0, ch.fastWaitSocketWakes());
        assertTrue(ch.readParks() >= 1, "the reader must have parked for the reactor");
        peer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void closeKicksAVirtualReaderOutOfTheBoundedWait() throws Exception {
        serve(socket -> {
            Thread.sleep(5_000);
            return null;
        });
        EpollChannel ch = connect(null, Duration.ofMillis(900).toNanos());
        CompletableFuture<Integer> result = new CompletableFuture<>();
        CountDownLatch reading = new CountDownLatch(1);
        Thread.ofVirtual().name("epoll-test-reader").start(() -> {
            reading.countDown();
            try {
                result.complete(read1(ch, 0));
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        assertTrue(reading.await(10, TimeUnit.SECONDS));
        Thread.sleep(150); // Give the reader time to enter the bounded wait.
        long closedAt = System.nanoTime();
        ch.close();
        assertEquals(-1, result.get(5, TimeUnit.SECONDS));
        // The threshold distinguishes a kick from the 900 ms wait expiring.
        long wakeMs = Duration.ofNanos(System.nanoTime() - closedAt).toMillis();
        assertTrue(wakeMs < 400, "close must kick the reader out of the bounded wait, took " + wakeMs + " ms");
        assertEquals(0, ch.readParks());
    }

    @Test
    void aPendingInterruptStopsAVirtualReadBeforeTheBoundedWait() throws Exception {
        serve(socket -> {
            Thread.sleep(5_000);
            return null;
        });
        EpollChannel ch = connect(null, Duration.ofMillis(900).toNanos());
        long start = System.nanoTime();
        Throwable thrown = onVirtualThread(() -> {
            Thread.currentThread().interrupt();
            try {
                read1(ch, 0);
                return null;
            } catch (Throwable t) {
                return t;
            }
        });
        assertTrue(thrown instanceof InterruptedIOException, "got " + thrown);
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 500,
                "the read must not sit out the 900 ms bounded wait first");
    }

    @Test
    void theReadDeadlineCapsTheBoundedWait() throws Exception {
        for (Timer readTimer : new Timer[] {timer, null}) {
            Future<?> peer = serve(socket -> {
                readExactly(socket.getInputStream(), HELLO.length);
                Thread.sleep(400); // inside the 900 ms bound, after the 100 ms deadline
                socket.getOutputStream().write(WORLD);
                Thread.sleep(500);
                return null;
            });
            EpollChannel ch = connect(readTimer, Duration.ofMillis(900).toNanos());
            long start = System.nanoTime();
            Throwable thrown = onVirtualThread(() -> {
                write(ch, HELLO);
                try {
                    read(ch, 1, 100);
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });
            long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();
            assertTrue(thrown instanceof SocketTimeoutException, "expected SocketTimeoutException, got " + thrown);
            assertTrue(elapsedMs >= 90 && elapsedMs < 350,
                    "a 100 ms deadline must not wait out the 900 ms bound, took " + elapsedMs + " ms");
            assertFalse(ch.isOpen());
            peer.cancel(true);
        }
    }

    @Test
    void aStaleKickIsNotCountedAsAReplyAndTheReaderParks() throws Exception {
        // A late close on another channel can leave a kick on a pooled waiter.
        EpollKernelWaiter pooled = runtime().sharedWaiters().acquire();
        assumeTrue(pooled != null, "no pooled waiter available");
        pooled.kick();
        pooled.releaseShared();

        serve(socket -> {
            Thread.sleep(5_000);
            return null;
        });
        EpollChannel ch = connect(null, Duration.ofMillis(900).toNanos());
        CompletableFuture<Integer> result = startRead1(ch, 0, true);
        long start = System.nanoTime();
        awaitCondition(() -> ch.readParks() >= 1, "the reader parked after the stale kick");
        // A reader that got a clean waiter would only park when the 900 ms bound expires.
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 500,
                "the stale kick must send the reader straight to the park");
        assertEquals(0, ch.fastWaitSocketWakes(), "a kick is not a reply");
        assertEquals(0L, ch.readinessEwmaNanos(), "a kick must not feed the latency average");
        ch.close();
        assertEquals(-1, result.get(5, TimeUnit.SECONDS));
    }

    @Test
    void aRunOfFastReadsDropsTheReactorRegistrationAndAParkRestoresIt() throws Exception {
        // A slow host can miss a bounded wait and park, which starts the run of fast reads again. The test
        // therefore reads until the registration drops, within a limit, and does not count on one run.
        int limit = 400;
        AtomicBoolean slow = new AtomicBoolean(true);
        Future<?> peer = serve(socket -> echo(socket, limit + 2, round -> slow.get() ? 150 : 1));
        EpollChannel ch = connect(timer, Duration.ofMillis(20).toNanos());
        onVirtualThread(() -> {
            write(ch, HELLO);
            assertArrayEquals(HELLO, read(ch, HELLO.length, 5_000));
            assertTrue(ch.isRegistered(), "the slow first reply must have parked and registered");
            slow.set(false);
            int rounds = 0;
            while (ch.isRegistered() && rounds++ < limit) {
                write(ch, WORLD);
                assertArrayEquals(WORLD, read(ch, WORLD.length, 5_000));
            }
            assertFalse(ch.isRegistered(), "sixteen fast reads in a row drop the registration");
            assertTrue(ch.fastWaitSocketWakes() >= 16, "prompt replies must be served by the bounded wait");
            slow.set(true);
            write(ch, HELLO);
            assertArrayEquals(HELLO, read(ch, HELLO.length, 5_000));
            assertTrue(ch.isRegistered(), "the slow last reply must park and register again");
            return null;
        });
        ch.close(); // ends the echo loop of the peer
        peer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void readsThatFindTheirDataWaitingDropTheReactorRegistration() throws Exception {
        int buffered = 20;
        Future<?> peer = serve(socket -> {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            in.read(new byte[16]);
            Thread.sleep(150);
            out.write(new byte[1 + buffered]);
            out.flush();
            Thread.sleep(1_000);
            return null;
        });
        EpollChannel ch = connect(timer, 0L);
        onVirtualThread(() -> {
            write(ch, HELLO);
            assertEquals(1, read1(ch, 5_000));
            assertTrue(ch.isRegistered(), "the first read parked and registered the channel");
            Thread.sleep(200); // let the rest of the bytes arrive
            for (int i = 0; i < buffered; i++) {
                assertEquals(1, read1(ch, 5_000));
            }
            return null;
        });
        assertFalse(ch.isRegistered(), "sixteen reads in a row that needed no park drop the registration");
        peer.cancel(true);
    }

    @Test
    void platformAndVirtualThreadsCanShareOneChannel() throws Exception {
        Future<?> peer = serve(socket -> echo(socket, 3, round -> 50));
        EpollChannel ch = connect(timer);
        write(ch, HELLO);
        assertArrayEquals(HELLO, read(ch, HELLO.length, 5_000));
        byte[] viaVirtual = onVirtualThread(() -> {
            write(ch, WORLD);
            return read(ch, WORLD.length, 5_000);
        });
        assertArrayEquals(WORLD, viaVirtual);
        assertTrue(ch.isRegistered(), "the virtual read registered the channel");
        long kernelWaits = ch.readKernelWaits();
        write(ch, HELLO);
        assertArrayEquals(HELLO, read(ch, HELLO.length, 5_000));
        assertTrue(ch.readKernelWaits() > kernelWaits, "the platform read still waits in the kernel");
        peer.get(10, TimeUnit.SECONDS);
    }

    // ---------------------------------------------------------------------
    // A socket that outlives its descriptor
    // ---------------------------------------------------------------------

    /**
     * Leave a writable socket in the waiter's epoll set after its descriptor closes.
     * Run the returned action once to release the reference and unblock the peer.
     */
    Runnable strand(EpollKernelWaiter waiter) throws Exception {
        CountDownLatch accepted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        serve(socket -> {
            accepted.countDown();
            release.await();
            return null;
        });
        EpollChannel a = connect(null);
        assertTrue(accepted.await(10, TimeUnit.SECONDS)); // Keep a later handler from accepting A.
        Runnable copy = holdOpen(a);
        try {
            int fd = a.fd();
            waiter.add(fd, EpollKernel.EPOLLOUT);
            a.close();
            waiter.remove(fd);
        } catch (Throwable t) {
            copy.run();
            release.countDown();
            throw t;
        }
        return () -> {
            copy.run();
            release.countDown();
        };
    }

    @Test
    void aWaiterDropsASocketThatItCouldNotRemove() throws Exception {
        for (boolean pooled : new boolean[] {false, true}) {
            EpollKernelWaiter waiter =
                    pooled ? runtime().sharedWaiters().acquire() : EpollKernelWaiter.current(kernel());
            assertNotNull(waiter);
            // The kick lets the assertion fail if the pooled waiter misses its timerfd event.
            io.netty.util.Timeout rescue = timer.newTimeout(t -> waiter.kick(), 5, TimeUnit.SECONDS);
            CountDownLatch done = new CountDownLatch(1);
            Runnable release = strand(waiter);
            try {
                serve(socket -> {
                    done.await();
                    return null;
                });
                EpollChannel b = connect(null);
                waiter.add(b.fd(), EpollKernel.EPOLLIN);
                try {
                    int kind = pooled ? waiter.awaitNanos(TimeUnit.MILLISECONDS.toNanos(20)) : waiter.await(20);
                    assertEquals(EpollKernelWaiter.TIMEOUT,
                            kind,
                            "a wait on a silent socket, " + (pooled ? "pooled" : "thread-local") + " waiter");
                } finally {
                    waiter.remove(b.fd());
                }
            } finally {
                rescue.cancel();
                done.countDown();
                release.run();
                if (pooled) {
                    waiter.releaseShared();
                }
            }
        }
    }

    @Test
    void aSocketThatOutlivesItsDescriptorDoesNotCompleteAConnect() throws Exception {
        try (Stalled stalled = stalledRemote()) {
            Runnable release = strand(EpollKernelWaiter.current(kernel()));
            try {
                assertThrows(SocketTimeoutException.class,
                        () -> EpollChannel.connect(runtime(), stalled.remote(), 300, OPTIONS, null).close());
            } finally {
                release.run();
            }
        }
    }

    @Test
    void aSocketThatOutlivesItsDescriptorDoesNotEndWaitsOnAnotherSocket() throws Exception {
        // Both reads must use the same thread-local waiter.
        // Repeat the race because the reader can remove A before close releases its descriptor.
        ExecutorService reader = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "epoll-test-reader");
            thread.setDaemon(true);
            return thread;
        });
        try {
            for (int round = 0; round < 20; round++) {
                CountDownLatch acceptedA = new CountDownLatch(1);
                CountDownLatch sendA = new CountDownLatch(1);
                CountDownLatch sendB = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(1);
                Future<?> peerA = serve(socket -> {
                    acceptedA.countDown();
                    sendA.await();
                    socket.getOutputStream().write(WORLD); // Unread bytes keep A readable.
                    socket.getOutputStream().flush();
                    done.await();
                    return null;
                });
                EpollChannel a = connect(null);
                Runnable copy = null;
                Future<Integer> fromB = null;
                try {
                    copy = holdOpen(a);
                    assertTrue(acceptedA.await(10, TimeUnit.SECONDS)); // Keep B's handler from accepting A.
                    Future<?> peerB = serve(socket -> {
                        sendB.await();
                        socket.getOutputStream().write(WORLD, 0, 1);
                        socket.getOutputStream().flush();
                        done.await();
                        return null;
                    });
                    EpollChannel b = connect(null);
                    b.kernelWaitSliceMs(30_000); // A slice timeout must not add a kernel wait on B.
                    AtomicLong waitsOnB = new AtomicLong(-1);
                    long waitsOnA = a.readKernelWaits();
                    fromB = reader.submit(() -> {
                        read1(a, 0);
                        waitsOnB.set(b.readKernelWaits());
                        return read1(b, 0);
                    });
                    awaitCondition(() -> a.readKernelWaits() > waitsOnA, "the reader waits on a");
                    a.close();
                    awaitCondition(() -> waitsOnB.get() >= 0 && b.readKernelWaits() > waitsOnB.get(),
                            "the reader waits on b");
                    sendA.countDown();
                    Thread.sleep(20); // Give a stale event from A time to wake the reader on B.
                    sendB.countDown();
                    assertEquals(1, fromB.get(10, TimeUnit.SECONDS));
                    assertEquals(1,
                            b.readKernelWaits() - waitsOnB.get(),
                            "kernel waits for one byte from b in round " + round
                                    + ": a socket that is not b ended waits on b");
                    done.countDown();
                    peerA.get(10, TimeUnit.SECONDS);
                    peerB.get(10, TimeUnit.SECONDS);
                } finally {
                    sendA.countDown();
                    sendB.countDown();
                    done.countDown();
                    a.close();
                    if (fromB != null) {
                        try {
                            fromB.get(10, TimeUnit.SECONDS);
                        } catch (ExecutionException | TimeoutException e) {
                            // Keep cleanup from hiding the original test failure.
                        }
                    }
                    if (copy != null) {
                        copy.run();
                    }
                }
            }
        } finally {
            reader.shutdownNow();
        }
    }

    // ---------------------------------------------------------------------
    // Kernel waiter, connect and reactor registration
    // ---------------------------------------------------------------------

    @Test
    void theWaiterTellsAKickASocketEventAndATimeoutApart() throws Exception {
        EpollKernelWaiter waiter = EpollKernelWaiter.current(kernel());
        assertEquals(EpollKernelWaiter.TIMEOUT, waiter.await(10));
        waiter.kick();
        assertEquals(EpollKernelWaiter.KICKED, waiter.await(1_000));
        assertEquals(EpollKernelWaiter.TIMEOUT, waiter.await(10), "a kick is consumed by one wait");

        Future<?> peer = serve(socket -> {
            socket.getOutputStream().write(WORLD);
            socket.getOutputStream().flush();
            Thread.sleep(1_000);
            return null;
        });
        EpollChannel ch = connect(null);
        waiter.add(ch.fd(), EpollKernel.EPOLLIN);
        try {
            // Unread bytes keep the level-triggered socket ready for the next wait.
            assertEquals(EpollKernelWaiter.SOCKET, waiter.await(5_000));
            waiter.kick();
            assertEquals(EpollKernelWaiter.SOCKET,
                    waiter.await(1_000),
                    "one wait with a kick and a readable socket must report the socket");
        } finally {
            waiter.remove(ch.fd());
        }
        assertEquals(EpollKernelWaiter.TIMEOUT, waiter.await(10), "that wait consumed the kick as well");
        peer.cancel(true);
    }

    @Test
    void thePoolOfSharedWaitersIsCapped() {
        List<EpollKernelWaiter> taken = new ArrayList<>();
        try {
            for (int i = 0; i < EpollKernelWaiter.MAX_SHARED_WAITERS; i++) {
                EpollKernelWaiter waiter = runtime().sharedWaiters().acquire();
                assertTrue(waiter != null, "waiter " + i + " of the cap must be available");
                taken.add(waiter);
            }
            assertNull(runtime().sharedWaiters().acquire(), "no waiter beyond the cap");
            assertEquals(EpollKernelWaiter.MAX_SHARED_WAITERS, runtime().sharedWaiters().created());
        } finally {
            taken.forEach(EpollKernelWaiter::releaseShared);
        }
        EpollKernelWaiter again = runtime().sharedWaiters().acquire();
        assertTrue(again != null, "a released waiter is available again");
        again.releaseShared();
    }

    @Test
    void aStaleKickDoesNotCompleteAPendingConnect() throws Exception {
        try (Stalled stalled = stalledRemote()) {
            var remote = stalled.remote();
            EpollKernelWaiter.current(kernel()).kick(); // Simulate a late kick from another channel.
            long start = System.nanoTime();
            assertThrows(SocketTimeoutException.class,
                    () -> EpollChannel.connect(runtime(), remote, 400, OPTIONS, null, 0L),
                    "the kick must not be taken for writability of the connecting socket");
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() >= 350,
                    "the connect must wait out its deadline");
        }
    }

    @Test
    void aFailedReactorRegistrationLeavesNoChannelInTheTable() throws Exception {
        serve(socket -> null);
        EpollChannel ch = connect(null);
        // The kernel rejects a second registration of the same descriptor in the same epoll set.
        EpollReactor reactor = new EpollReactor(kernel(), "epoll-test", 1 << 16, 8);
        EpollKernel.Descriptor owned = kernel().newEventFd();
        try {
            int fd = owned.intValue();
            reactor.register(fd, ch, EpollKernel.EPOLLIN);
            assertThrows(IOException.class, () -> reactor.register(fd, ch, EpollKernel.EPOLLIN));
            assertNull(reactor.channelAt(fd), "a failed registration must not leave the channel published");
        } finally {
            reactor.close();
            owned.close();
        }
    }

    @Test
    void removingADescriptorThatIsNotInTheSetFails() throws Exception {
        // After a close, the number of a channel can go to any new descriptor, also to the epoll set of
        // another thread. The removal after a wait then names that descriptor, and must fail.
        EpollKernel.Poller set = kernel().newPoller(2);
        EpollKernel.Descriptor spare = kernel().newEventFd();
        int number = spare.intValue();
        spare.close();
        EpollKernel.Poller other = kernel().newPoller(2); // takes the number that is free now, as a rule
        try {
            assertThrows(IOException.class, () -> set.remove(number));
        } finally {
            other.close();
            set.close();
        }
    }

    @Test
    void anFdTheReactorCannotMapIsRejected() {
        assertThrows(IOException.class, () -> runtime().checkRegistrable(1 << 16));
        assertThrows(IOException.class, () -> runtime().register(1 << 16, null, EpollKernel.EPOLLIN));
    }

    @Test
    void aThreadKeepsItsKernelWaiter() throws Exception {
        assertTrue(EpollKernelWaiter.current(kernel()) == EpollKernelWaiter.current(kernel()));
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private static Object echo(Socket socket, int rounds, IntToLongFunction delayMs)
            throws Exception {
        try (socket) {
            socket.setTcpNoDelay(true);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            byte[] buf = new byte[256];
            for (int i = 0; i < rounds; i++) {
                int n = in.read(buf);
                if (n < 0) {
                    return null;
                }
                Thread.sleep(delayMs.applyAsLong(i));
                out.write(buf, 0, n);
                out.flush();
            }
        }
        return null;
    }

    EpollChannel connect(Timer readTimer) throws IOException {
        return connect(readTimer, EpollChannel.DEFAULT_FAST_WAIT_NANOS);
    }

    EpollChannel connect(Timer readTimer, long fastWaitNanos) throws IOException {
        EpollChannel ch = EpollChannel.connect(runtime(), remote(), 5_000, OPTIONS, readTimer, fastWaitNanos);
        synchronized (channels) {
            channels.add(ch);
        }
        return ch;
    }

    Future<?> serve(PeerHandler handler) {
        return serverPool.submit(() -> {
            try (Socket socket = accept()) {
                socket.setTcpNoDelay(true);
                return handler.handle(socket);
            }
        });
    }

    /** The test controls when the watchdog runs. Cancellation fails as it would after a wheel timer claims the task. */
    private static final class ManualTimer implements Timer {
        private final AtomicReference<io.netty.util.Timeout> last = new AtomicReference<>();
        volatile boolean fireOnCancel;

        @Override
        public io.netty.util.Timeout newTimeout(TimerTask task, long delay, TimeUnit unit) {
            io.netty.util.Timeout timeout = new io.netty.util.Timeout() {
                @Override
                public Timer timer() {
                    return ManualTimer.this;
                }

                @Override
                public TimerTask task() {
                    return task;
                }

                @Override
                public boolean isExpired() {
                    return true;
                }

                @Override
                public boolean isCancelled() {
                    return false;
                }

                @Override
                public boolean cancel() {
                    if (fireOnCancel) {
                        try {
                            task.run(this);
                        } catch (Exception e) {
                            throw new AssertionError(e);
                        }
                    }
                    return false;
                }
            };
            last.set(timeout);
            return timeout;
        }

        @Override
        public Set<io.netty.util.Timeout> stop() {
            return Set.of();
        }

        void awaitTask() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (last.get() == null) {
                assertTrue(System.nanoTime() < deadline, "no read armed a watchdog");
                Thread.sleep(2);
            }
        }

        void runLastTask() throws Exception {
            io.netty.util.Timeout timeout = last.get();
            assertTrue(timeout != null, "no read armed a watchdog");
            timeout.task().run(timeout);
        }
    }

    private static final class CountingTimer implements Timer {
        private final Timer delegate;
        private final AtomicLong armed = new AtomicLong();

        CountingTimer(Timer delegate) {
            this.delegate = delegate;
        }

        @Override
        public io.netty.util.Timeout newTimeout(TimerTask task, long delay, TimeUnit unit) {
            io.netty.util.Timeout timeout = delegate.newTimeout(task, delay, unit);
            armed.incrementAndGet();
            return timeout;
        }

        @Override
        public Set<io.netty.util.Timeout> stop() {
            return delegate.stop();
        }

        void awaitArmed() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (armed.get() == 0) {
                assertTrue(System.nanoTime() < deadline, "no read armed a watchdog");
                Thread.sleep(2);
            }
        }
    }

    interface PeerHandler {
        Object handle(Socket socket) throws Exception;
    }

    private static byte[] readExactly(InputStream in, int n) throws IOException {
        byte[] out = in.readNBytes(n);
        if (out.length < n) {
            throw new EOFException("peer closed after " + out.length + " of " + n + " bytes");
        }
        return out;
    }

    // A raw address does not keep a direct buffer reachable. Each fence keeps the buffer alive until I/O finishes.

    /** The address of the first byte of a direct buffer, whatever its position. */
    private static long address(ByteBuffer buffer) {
        return MemorySegment.ofBuffer(buffer.duplicate().clear()).address();
    }

    static void write(EpollChannel ch, byte[] bytes) throws IOException {
        ByteBuffer buf = ByteBuffer.allocateDirect(bytes.length);
        buf.put(bytes);
        try {
            ch.writeAddress(address(buf), 0, bytes.length);
        } finally {
            Reference.reachabilityFence(buf);
        }
    }

    static byte[] read(EpollChannel ch, int n, int timeoutMs) throws IOException {
        ByteBuffer buf = ByteBuffer.allocateDirect(n);
        try {
            long base = address(buf);
            int pos = 0;
            while (pos < n) {
                int r = ch.readAddress(base, pos, n, timeoutMs);
                if (r < 0) {
                    throw new EOFException("EOF after " + pos + " of " + n + " bytes");
                }
                pos += r;
            }
            byte[] out = new byte[n];
            buf.get(0, out);
            return out;
        } finally {
            Reference.reachabilityFence(buf);
        }
    }

    static int read1(EpollChannel ch, int timeoutMs) throws IOException {
        ByteBuffer buf = ByteBuffer.allocateDirect(1);
        try {
            return ch.readAddress(address(buf), 0, 1, timeoutMs);
        } finally {
            Reference.reachabilityFence(buf);
        }
    }

    static void awaitCondition(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting until: " + what);
            }
            Thread.sleep(2);
        }
    }

    static CompletableFuture<Integer> startRead1(EpollChannel ch, int timeoutMs, boolean virtual) {
        CompletableFuture<Integer> result = new CompletableFuture<>();
        Runnable body = () -> {
            try {
                result.complete(read1(ch, timeoutMs));
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        };
        if (virtual) {
            Thread.ofVirtual().name("epoll-test-reader").start(body);
        } else {
            Thread.ofPlatform().name("epoll-test-reader").daemon().start(body);
        }
        return result;
    }

    static <T> T onVirtualThread(Callable<T> body) throws Exception {
        CompletableFuture<T> result = new CompletableFuture<>();
        Thread.ofVirtual().name("epoll-test-vt").start(() -> {
            try {
                result.complete(body.call());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        try {
            return result.get(20, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw e;
        } catch (TimeoutException e) {
            throw new AssertionError("virtual-thread body did not finish in time", e);
        }
    }
}
