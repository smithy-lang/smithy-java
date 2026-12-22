/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.netty.channel.epoll.EpollAccess;
import io.netty.channel.unix.Buffer;
import io.netty.util.HashedWheelTimer;
import io.netty.util.Timer;
import io.netty.util.TimerTask;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.lang.ref.Reference;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.IntToLongFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

/**
 * Exercises {@link EpollChannel} against a loopback peer, from platform threads (which wait in the kernel
 * on an {@link EpollKernelWaiter}) and virtual threads (which try a bounded kernel wait and then park for
 * the reactor). Linux only, since the native epoll transport is.
 */
@EnabledOnOs(OS.LINUX)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class EpollChannelTest {

    private static final EpollChannel.SocketOptions OPTIONS = new EpollChannel.SocketOptions(null, null, true);
    private static final byte[] HELLO = "hello".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] WORLD = "world".getBytes(StandardCharsets.US_ASCII);

    private ServerSocket server;
    private ExecutorService serverPool;
    private HashedWheelTimer timer;
    private final List<EpollChannel> channels = new ArrayList<>();

    @BeforeAll
    static void requireEpoll() {
        String why = "native epoll transport unavailable: " + EpollRuntime.unavailabilityCause();
        if (System.getenv("CI") != null) {
            // CI runs on Linux hosts where the native transport must load. Fail there instead of skipping,
            // so a broken native setup cannot hide the whole suite.
            assertTrue(EpollRuntime.isAvailable(), why);
        }
        // Elsewhere (musl, an unsupported architecture, -Dio.netty.transport.noNative=true) the client falls
        // back to NIO on purpose, so skip.
        assumeTrue(EpollRuntime.isAvailable(), why);
    }

    @BeforeEach
    void setUp() throws IOException {
        server = new ServerSocket(0, 64, InetAddress.getLoopbackAddress());
        serverPool = Executors.newCachedThreadPool();
        timer = new HashedWheelTimer(1, TimeUnit.MILLISECONDS);
    }

    @AfterEach
    void tearDown() throws IOException {
        synchronized (channels) {
            channels.forEach(EpollChannel::close);
        }
        server.close();
        serverPool.shutdownNow();
        timer.stop();
    }

    // ---------------------------------------------------------------------
    // Round trips and end of stream
    // ---------------------------------------------------------------------

    @Test
    void platformThreadRoundTrip() throws Exception {
        assertFalse(Thread.currentThread().isVirtual());
        Future<?> peer = serve(socket -> {
            assertArrayEquals(HELLO, readExactly(socket.getInputStream(), HELLO.length));
            Thread.sleep(150); // force the client past EAGAIN and into a wait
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
                socket.setSoLinger(true, 0); // close with RST instead of FIN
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
                    return -1; // ECONNRESET is as good as EOF here; what matters is that the read ends
                }
            };
            assertEquals(-1, virtual ? onVirtualThread(body) : body.call());
            peer.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void connectToAClosedPortFails() throws IOException {
        int port;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = probe.getLocalPort();
        }
        var remote = new InetSocketAddress(InetAddress.getLoopbackAddress(), port);
        assertThrows(IOException.class,
                () -> EpollChannel.connect(EpollRuntime.shared(), remote, 2_000, OPTIONS, timer));
    }

    @Test
    void writeBackPressureBlocksUntilThePeerDrains() throws Exception {
        int total = 32 * 1024 * 1024; // comfortably larger than loopback socket buffers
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
            ch.writeAddress(Buffer.memoryAddress(first), 0, half);
        } finally {
            Reference.reachabilityFence(first); // the raw address must not outlive its buffer
        }
        ByteBuffer[] rest = {ByteBuffer.allocateDirect(half / 2), ByteBuffer.allocateDirect(half - half / 2)};
        assertEquals(half, ch.writev(rest, 0, rest.length));
        peer.get(30, TimeUnit.SECONDS);
        assertEquals(total, drained.get());
    }

    // ---------------------------------------------------------------------
    // Close
    // ---------------------------------------------------------------------

    @Test
    void closeWakesABlockedReaderOnBothKindsOfThread() throws Exception {
        for (boolean virtual : new boolean[] {false, true}) {
            serve(socket -> {
                Thread.sleep(5_000); // holds the connection open, never writes
                return null;
            });
            EpollChannel ch = connect(null); // no timer, untimed read
            CompletableFuture<Integer> result = startRead1(ch, 0, virtual);
            Thread.sleep(200); // let the reader block
            ch.close();
            assertEquals(-1, result.get(5, TimeUnit.SECONDS), "a closed channel reads as EOF");
        }
    }

    @Test
    void aWatchdogThatLosesToAnOrdinaryCloseDoesNotRelabelIt() throws Exception {
        // Platform threads wait in the kernel with their own deadline and never arm the watchdog.
        for (boolean virtual : new boolean[] {true}) {
            ManualTimer manual = new ManualTimer();
            serve(socket -> {
                Thread.sleep(5_000); // silent peer
                return null;
            });
            EpollChannel ch = connect(manual);
            CompletableFuture<Integer> result = startRead1(ch, 400, virtual);
            manual.awaitTask(); // the read has armed its watchdog
            ch.close();
            assertEquals(-1, result.get(5, TimeUnit.SECONDS), "the close came first, so the read sees EOF");
            manual.runLastTask(); // the watchdog fires after it has lost
            assertEquals(-1, read1(ch, 400), "the losing watchdog must not turn the close into a timeout");
        }
    }

    @Test
    void closeEndsEveryReaderThatOverlapsOnOneChannel() throws Exception {
        // For example a body read on one thread and a close that drains the same body on another.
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
                Thread.sleep(5_000); // silent peer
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
                Thread.sleep(400); // both writers are blocked by now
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
                writer.get(30, TimeUnit.SECONDS); // on the parent one writer is never woken
            }
            peer.get(30, TimeUnit.SECONDS);
            assertEquals(2L * each, drained.get());
        }
    }

    @Test
    void overlappingReadersAreEachWokenForOneByte() throws Exception {
        Future<?> peer = serve(socket -> {
            Thread.sleep(300); // all readers are waiting by now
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
        // The writer has EPOLLOUT armed when the channel closes, so its cleanup runs on a closed channel.
        for (boolean virtual : new boolean[] {false, true}) {
            serve(socket -> {
                Thread.sleep(5_000); // never drains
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
        // The reactor can report readiness when a recv then finds nothing. The reader parks again, and that
        // second park must count against the same deadline, not a new one.
        for (boolean virtual : new boolean[] {false, true}) {
            serve(socket -> {
                Thread.sleep(3_000); // silent peer
                return null;
            });
            EpollChannel ch = connect(null); // no wheel timer: the deadline is enforced by timed parks
            long start = System.nanoTime();
            CompletableFuture<Integer> result = startRead1(ch, 400, virtual);
            Thread.sleep(300);
            ch.onReady(io.netty.channel.epoll.EpollAccess.EPOLLIN); // a readiness edge with no bytes behind it
            ExecutionException e = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
            long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();
            assertTrue(e.getCause() instanceof SocketTimeoutException, "got " + e.getCause());
            assertTrue(elapsedMs < 600, "a 400 ms deadline restarted at the 300 ms wake: " + elapsedMs + " ms");
        }
    }

    private void assertReadTimesOut(Timer readTimer, boolean virtual) throws Exception {
        Future<?> peer = serve(socket -> {
            readExactly(socket.getInputStream(), HELLO.length);
            Thread.sleep(3_000); // never answers within the client's deadline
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
        // The production wheel ticks every 100 ms, so its watchdog for a short deadline fires late and a
        // reply can reach the reader first. Model the worst case with a watchdog that never fires: then
        // only the reader's own check of the deadline can refuse the late reply.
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
                Thread.sleep(5_000); // silent peer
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
        // The timer has already marked the timeout expired when the read completes, so cancel() fails and
        // the callback still runs. It must not close a channel that the next exchange may already be using.
        ManualTimer manual = new ManualTimer();
        Future<?> peer = serve(socket -> {
            readExactly(socket.getInputStream(), HELLO.length);
            manual.awaitTask(); // reply only after the client has parked and armed its watchdog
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
        manual.runLastTask(); // the late callback of the read that is already over
        assertTrue(ch.isOpen(), "a late watchdog must not close the channel");
        write(ch, HELLO);
        assertArrayEquals(WORLD, read(ch, WORLD.length, 5_000), "the connection must still be usable");
        peer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void aWatchdogThatClaimsAReadWithDataInHandTimesTheReadOut() throws Exception {
        // The timer worker fires between the read's successful recv and its cancel. The watchdog is closing
        // the channel, so the read must report the timeout instead of handing back bytes from it.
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
            Thread.sleep(5_000); // silent peer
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
        // A pool that is closing stops its timer, which then refuses new tasks. A read on a connection that
        // is still leased must keep its deadline and must not fail with the timer's unchecked exception.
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
                Thread.sleep(5_000); // silent peer
                return null;
            });
            EpollChannel ch = connect(counting);
            long start = System.nanoTime();
            CompletableFuture<Integer> result = startRead1(ch, 600, virtual);
            counting.awaitArmed(); // the read is parked behind its watchdog
            HttpConnectionPool.stopAndExpire(poolTimer); // what closing the pool does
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
            Thread.sleep(10_000); // silent peer
            return null;
        });
        EpollChannel ch = connect(null);
        ch.kernelWaitSliceMs(30_000); // so only the kick can end the wait, not the end of a slice
        CompletableFuture<Integer> result = startRead1(ch, 0, false);
        awaitCondition(() -> ch.readKernelWaits() >= 1, "the reader registered with its kernel waiter");
        ch.close();
        assertEquals(-1, result.get(5, TimeUnit.SECONDS), "close must kick the reader out of epoll_wait");
    }

    @Test
    void closeKicksAPlatformWriterOutOfTheKernel() throws Exception {
        serve(socket -> {
            Thread.sleep(10_000); // never drains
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
            Thread.sleep(10_000); // never drains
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
        ch.kernelWaitSliceMs(30_000); // the interrupt alone does not wake the reader; the data does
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
                Socket socket = server.accept();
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
        EpollChannel ch = connect(timer, 0L); // no bounded wait: the virtual read has to park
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
            Thread.sleep(5_000); // never writes
            return null;
        });
        EpollChannel ch = connect(null, Duration.ofMillis(900).toNanos()); // the bound alone pins for 900 ms
        CompletableFuture<Integer> result = startRead1(ch, 0, true);
        Thread.sleep(150); // well inside the bounded wait
        long closedAt = System.nanoTime();
        ch.close();
        assertEquals(-1, result.get(5, TimeUnit.SECONDS));
        // Without the kick the reader only notices the close when the bound expires, 750 ms later.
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
        // Leave a kick on the pooled waiter that the next bounded wait takes, the way a late close() of
        // another channel does.
        EpollKernelWaiter pooled = EpollKernelWaiter.acquireShared();
        assumeTrue(pooled != null, "no pooled waiter available");
        pooled.kick();
        pooled.releaseShared();

        serve(socket -> {
            Thread.sleep(5_000); // silent peer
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
        // One slow reply forces a park (and so a registration); a run of prompt replies then lets the
        // latency average recover, the bounded wait take over, and the registration be dropped; a last
        // slow reply has to park and register again.
        int prompt = 40;
        Future<?> peer =
                serve(socket -> echo(socket, prompt + 2, round -> round == 0 || round == prompt + 1 ? 150 : 1));
        EpollChannel ch = connect(timer, Duration.ofMillis(20).toNanos());
        onVirtualThread(() -> {
            write(ch, HELLO);
            assertArrayEquals(HELLO, read(ch, HELLO.length, 5_000));
            assertTrue(ch.isRegistered(), "the slow first reply must have parked and registered");
            for (int i = 0; i < prompt; i++) {
                write(ch, WORLD);
                assertArrayEquals(WORLD, read(ch, WORLD.length, 5_000));
            }
            assertTrue(ch.fastWaitSocketWakes() >= 16, "prompt replies must be served by the bounded wait");
            assertFalse(ch.isRegistered(), "sixteen fast reads in a row drop the registration");
            write(ch, HELLO);
            assertArrayEquals(HELLO, read(ch, HELLO.length, 5_000));
            assertTrue(ch.isRegistered(), "the slow last reply must park and register again");
            return null;
        });
        peer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void readsThatFindTheirDataWaitingDropTheReactorRegistration() throws Exception {
        int buffered = 20;
        Future<?> peer = serve(socket -> {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            in.read(new byte[16]);
            Thread.sleep(150); // the first read parks and registers
            out.write(new byte[1 + buffered]); // everything else is already there when it is read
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
        assertArrayEquals(HELLO, read(ch, HELLO.length, 5_000)); // platform: kernel wait
        byte[] viaVirtual = onVirtualThread(() -> { // virtual: lazy reactor registration and park
            write(ch, WORLD);
            return read(ch, WORLD.length, 5_000);
        });
        assertArrayEquals(WORLD, viaVirtual);
        assertTrue(ch.isRegistered(), "the virtual read registered the channel");
        long kernelWaits = ch.readKernelWaits();
        write(ch, HELLO); // platform again on a channel that is now reactor-registered
        assertArrayEquals(HELLO, read(ch, HELLO.length, 5_000));
        assertTrue(ch.readKernelWaits() > kernelWaits, "the platform read still waits in the kernel");
        peer.get(10, TimeUnit.SECONDS);
    }

    // ---------------------------------------------------------------------
    // Kernel waiter, connect and reactor registration
    // ---------------------------------------------------------------------

    @Test
    void theWaiterTellsAKickASocketEventAndATimeoutApart() throws Exception {
        EpollKernelWaiter waiter = EpollKernelWaiter.current();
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
        waiter.add(ch.fd(), EpollAccess.EPOLLIN);
        try {
            // Wait until the bytes are there. Nothing reads them, so the socket stays readable.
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
                EpollKernelWaiter waiter = EpollKernelWaiter.acquireShared();
                assertTrue(waiter != null, "waiter " + i + " of the cap must be available");
                taken.add(waiter);
            }
            assertNull(EpollKernelWaiter.acquireShared(), "no waiter beyond the cap");
            assertEquals(EpollKernelWaiter.MAX_SHARED_WAITERS, EpollKernelWaiter.sharedWaiterCount());
        } finally {
            taken.forEach(EpollKernelWaiter::releaseShared);
        }
        EpollKernelWaiter again = EpollKernelWaiter.acquireShared();
        assertTrue(again != null, "a released waiter is available again");
        again.releaseShared();
    }

    @Test
    void aStaleKickDoesNotCompleteAPendingConnect() throws Exception {
        // Fill the accept queue of a listener that never accepts, so a further SYN stays unanswered and the
        // connect stays in EINPROGRESS until its deadline.
        List<Socket> fillers = new ArrayList<>();
        try (ServerSocket stalled = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            var remote = (InetSocketAddress) stalled.getLocalSocketAddress();
            boolean full = false;
            for (int i = 0; i < 16 && !full; i++) {
                Socket filler = new Socket();
                fillers.add(filler);
                try {
                    filler.connect(remote, 300);
                } catch (SocketTimeoutException e) {
                    full = true;
                }
            }
            assumeTrue(full, "could not fill the accept queue on this host");

            EpollKernelWaiter.current().kick(); // what a late close() of an earlier channel leaves behind
            long start = System.nanoTime();
            assertThrows(SocketTimeoutException.class,
                    () -> EpollChannel.connect(EpollRuntime.shared(), remote, 400, OPTIONS, null, 0L),
                    "the kick must not be taken for writability of the connecting socket");
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() >= 350,
                    "the connect must wait out its deadline");
        } finally {
            for (Socket filler : fillers) {
                filler.close();
            }
        }
    }

    @Test
    void aFailedReactorRegistrationLeavesNoChannelInTheTable() throws Exception {
        serve(socket -> null);
        EpollChannel ch = connect(null);
        // A private reactor, and a descriptor this test owns for its whole length: the reactor's own epoll
        // fd. The kernel refuses to add an epoll fd to itself, so the add fails every time.
        EpollReactor reactor = new EpollReactor("epoll-test", 1 << 16, 8);
        try {
            int fd = reactor.epfd();
            assertThrows(IOException.class, () -> reactor.register(fd, ch, EpollAccess.EPOLLIN));
            assertNull(reactor.channelAt(fd), "a failed registration must not leave the channel published");
        } finally {
            reactor.close();
        }
    }

    @Test
    void anFdTheReactorCannotMapIsRejected() {
        assertThrows(IOException.class, () -> EpollRuntime.shared().checkRegistrable(1 << 16));
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    /** Echo {@code rounds} messages (one per read), each after {@code delayMs(round)} milliseconds. */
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

    private EpollChannel connect(Timer readTimer) throws IOException {
        return connect(readTimer, EpollChannel.DEFAULT_FAST_WAIT_NANOS);
    }

    private EpollChannel connect(Timer readTimer, long fastWaitNanos) throws IOException {
        var remote = (InetSocketAddress) server.getLocalSocketAddress();
        EpollChannel ch = EpollChannel.connect(EpollRuntime.shared(), remote, 5_000, OPTIONS, readTimer, fastWaitNanos);
        synchronized (channels) {
            channels.add(ch);
        }
        return ch;
    }

    /** Accept one connection and run {@code handler} on it in the server pool. */
    private Future<?> serve(PeerHandler handler) {
        return serverPool.submit(() -> {
            try (Socket socket = server.accept()) {
                socket.setTcpNoDelay(true);
                return handler.handle(socket);
            }
        });
    }

    /**
     * A timer that never fires on its own: the test runs the captured task when it chooses to. Its timeouts
     * behave like those of a wheel timer whose worker has already picked them up: cancel() fails.
     */
    private static final class ManualTimer implements Timer {
        private final AtomicReference<io.netty.util.Timeout> last = new AtomicReference<>();
        /** Run the task from inside cancel(), the way a worker that fires at that instant does. */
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
                    return false; // too late to cancel
                }
            };
            last.set(timeout);
            return timeout;
        }

        @Override
        public Set<io.netty.util.Timeout> stop() {
            return Set.of();
        }

        /** Wait until a read has armed a watchdog. */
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

    /** Delegates to a real timer and lets a test wait until a read has armed a watchdog on it. */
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

    private interface PeerHandler {
        Object handle(Socket socket) throws Exception;
    }

    private static byte[] readExactly(InputStream in, int n) throws IOException {
        byte[] out = in.readNBytes(n);
        if (out.length < n) {
            throw new EOFException("peer closed after " + out.length + " of " + n + " bytes");
        }
        return out;
    }

    // The helpers below pass a raw address into a call that can block. The fence keeps the direct buffer
    // reachable until the call returns, so a GC cannot free the memory underneath the native read or write.

    private static void write(EpollChannel ch, byte[] bytes) throws IOException {
        ByteBuffer buf = ByteBuffer.allocateDirect(bytes.length);
        buf.put(bytes);
        try {
            ch.writeAddress(Buffer.memoryAddress(buf), 0, bytes.length);
        } finally {
            Reference.reachabilityFence(buf);
        }
    }

    private static byte[] read(EpollChannel ch, int n, int timeoutMs) throws IOException {
        ByteBuffer buf = ByteBuffer.allocateDirect(n);
        try {
            long base = Buffer.memoryAddress(buf);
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

    /** Reads at most one byte; returns -1 on EOF/close. */
    private static int read1(EpollChannel ch, int timeoutMs) throws IOException {
        ByteBuffer buf = ByteBuffer.allocateDirect(1);
        try {
            return ch.readAddress(Buffer.memoryAddress(buf), 0, 1, timeoutMs);
        } finally {
            Reference.reachabilityFence(buf);
        }
    }

    private static void awaitCondition(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting until: " + what);
            }
            Thread.sleep(2);
        }
    }

    /** Start {@link #read1} on a new platform or virtual thread. */
    private static CompletableFuture<Integer> startRead1(EpollChannel ch, int timeoutMs, boolean virtual) {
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

    private static <T> T onVirtualThread(Callable<T> body) throws Exception {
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
