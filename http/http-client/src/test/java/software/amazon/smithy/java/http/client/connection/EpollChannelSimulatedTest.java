/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.channel.ChannelException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.http.client.RequestOptions;
import software.amazon.smithy.java.http.client.dns.DnsResolver;

class EpollChannelSimulatedTest extends AbstractEpollChannelTest {

    private static final InetSocketAddress REMOTE = InetSocketAddress.createUnresolved("peer.invalid", 443);

    private SimulatedEpollKernel kernel;
    private EpollRuntime runtime;

    @Override
    void openBackend() throws IOException {
        kernel = new SimulatedEpollKernel();
        runtime = new EpollRuntime(kernel, 1, 1 << 16, 256);
        runtime.start();
    }

    @Override
    void closeBackend() {
        runtime.close();
        assertEquals(List.of(), kernel.violations(), "what the kernel would not have stopped");
    }

    // The simulator can exhaust descriptors in one test without changing the process limit.

    @Test
    void aRuntimeThatCannotBeBuiltReleasesWhatItTook() {
        SimulatedEpollKernel scarce = new SimulatedEpollKernel();
        for (int limit = 0; limit < 4; limit++) {
            scarce.limitDescriptors(limit); // two reactors need four descriptors
            assertThrows(ChannelException.class, () -> new EpollRuntime(scarce, 2, 1 << 16, 8));
            assertEquals(0, scarce.openDescriptors(), "descriptors left open at a limit of " + limit);
        }
    }

    @Test
    void anEventOfAClosedChannelDoesNotCompleteAConnectOnItsDescriptorNumber() throws Exception {
        // The reactor has an event of channel A in the batch of its last wait. Before it handles the event,
        // A is closed and the socket of a new connect takes the descriptor number of A.
        serve(socket -> {
            socket.setSoLinger(true, 0);
            Thread.sleep(100); // until the reader of A has parked
            socket.close(); // a reset: an error event, which wakes readers and writers
            return null;
        });
        EpollChannel a = connect(null, 0L); // no bounded wait: the read parks for the reactor
        int number = a.fd();
        kernel.holdReturns(thread -> thread.getName().endsWith("-poller"));
        try {
            Thread.ofVirtual().start(() -> {
                try {
                    read1(a, 0);
                } catch (IOException e) {
                    // the reset, or the close below
                }
            });
            kernel.awaitHeldReturn(10_000);
            a.close();
            CompletableFuture<Object> connect = new CompletableFuture<>();
            Thread.ofVirtual().start(() -> {
                try {
                    connect.complete(EpollChannel.connect(runtime, SimulatedEpollKernel.STALLING, 400, OPTIONS, null));
                } catch (Throwable t) {
                    connect.complete(t);
                }
            });
            // The connect has registered its socket with the reactor when the reactor has a channel there.
            awaitCondition(() -> runtime.channelAt(number) != null, "the connect takes the number of a");
            kernel.releaseReturns();
            Object result = connect.get(10, TimeUnit.SECONDS);
            if (result instanceof EpollChannel wrong) {
                wrong.close();
            }
            // Nobody answers the connect, so it can only time out.
            assertInstanceOf(SocketTimeoutException.class, result);
        } finally {
            kernel.releaseReturns();
        }
    }

    @Test
    void aFailedConnectReleasesItsDescriptor() throws Exception {
        EpollKernelWaiter.current(kernel); // the waiter of this thread, so that the connects do not create it
        int open = kernel.openDescriptors();
        assertThrows(IOException.class,
                () -> EpollChannel.connect(runtime, SimulatedEpollKernel.REFUSING, 2_000, OPTIONS, null));
        assertEquals(open, kernel.openDescriptors(), "after a refused connect");
        // A runtime whose table has no slot for the number that the socket gets.
        EpollRuntime small = new EpollRuntime(kernel, 1, 4, 8);
        try {
            int before = kernel.openDescriptors();
            assertThrows(IOException.class, () -> EpollChannel.connect(small, remote(), 2_000, OPTIONS, null));
            assertEquals(before, kernel.openDescriptors(), "after a connect that the reactor cannot map");
        } finally {
            small.close();
        }
        assertEquals(open, kernel.openDescriptors(), "after the close of the small runtime");
    }

    @Test
    void aConnectSetsTheSocketOptions() throws Exception {
        EpollChannel ch = EpollChannel.connect(runtime,
                remote(),
                2_000,
                new EpollChannel.SocketOptions(1234, 5678, true),
                null);
        try {
            assertEquals(
                    Map.of("TCP_NODELAY", true, "SO_KEEPALIVE", true, "SO_RCVBUF", 1234, "SO_SNDBUF", 5678),
                    kernel.accept(1_000).options());
        } finally {
            ch.close();
        }
        EpollChannel plain = connect(null);
        assertEquals(Map.of("TCP_NODELAY", true, "SO_KEEPALIVE", true), kernel.accept(1_000).options());
        plain.close();
    }

    @Test
    void aVirtualThreadWatchesForWritabilityOnlyWhileItWaitsForIt() throws Exception {
        // The reactor reports writability on every edge. A channel that keeps asking for it after its
        // connect or its write gets a wake for each of them.
        CountDownLatch readAgain = new CountDownLatch(1);
        Future<?> peer = serve(socket -> {
            Thread.sleep(300); // let the client fill the socket buffers and park
            socket.getInputStream().readNBytes(1 << 20);
            readAgain.await();
            socket.getInputStream().readNBytes(1 << 20);
            return null;
        });
        EpollChannel ch = onVirtualThread(() -> connect(null));
        assertEquals(0, kernel.interest(ch.fd()) & EpollKernel.EPOLLOUT, "after the connect");
        onVirtualThread(() -> {
            write(ch, new byte[1 << 20]);
            return null;
        });
        assertTrue(ch.isRegistered(), "the write must have waited through the reactor");
        assertEquals(0, kernel.interest(ch.fd()) & EpollKernel.EPOLLOUT, "after the write");
        // The same for a gathering write.
        CompletableFuture<Object> written = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                written.complete(ch.writev(new ByteBuffer[] {ByteBuffer.allocateDirect(1 << 20)}, 0, 1));
            } catch (Throwable t) {
                written.complete(t);
            }
        });
        awaitCondition(() -> (kernel.interest(ch.fd()) & EpollKernel.EPOLLOUT) != 0, "the write waits for room");
        readAgain.countDown();
        assertEquals(1L << 20, written.get(10, TimeUnit.SECONDS));
        assertEquals(0, kernel.interest(ch.fd()) & EpollKernel.EPOLLOUT, "after the gathering write");
        peer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void aWaiterThatCannotBeCreatedReleasesWhatItTook() throws Exception {
        int open = kernel.openDescriptors();
        // Room for the epoll set and no more: the eventfd fails.
        kernel.limitDescriptors(open + 1);
        try {
            CompletableFuture<Throwable> failure = new CompletableFuture<>();
            Thread.ofPlatform().start(() -> {
                try {
                    EpollKernelWaiter.current(kernel);
                    failure.complete(null);
                } catch (Throwable t) {
                    failure.complete(t);
                }
            });
            assertInstanceOf(IOException.class, failure.get(5, TimeUnit.SECONDS));
            assertEquals(open, kernel.openDescriptors(), "after a thread-local waiter failed");
            // Room for the epoll set and the eventfd: the timerfd of a pooled waiter fails.
            kernel.limitDescriptors(open + 2);
            EpollKernelWaiter.SharedWaiters pool = new EpollKernelWaiter.SharedWaiters(kernel);
            assertNull(pool.acquire());
            assertEquals(0, pool.created());
            assertEquals(open, kernel.openDescriptors(), "after a pooled waiter failed");
        } finally {
            kernel.limitDescriptors(Integer.MAX_VALUE);
        }
    }

    @Test
    void theWaiterOfAThreadThatEndedIsReleased() throws Exception {
        int open = kernel.openDescriptors();
        Thread user = Thread.ofPlatform().start(() -> {
            try {
                EpollKernelWaiter.current(kernel);
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        user.join();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (kernel.openDescriptors() != open && System.nanoTime() < deadline) {
            System.gc(); // the cleaner releases the descriptors once the waiter is unreachable
            Thread.sleep(20);
        }
        assertEquals(open, kernel.openDescriptors(), "the epoll set and the eventfd of the ended thread");
        // A pooled waiter has a timerfd as well.
        EpollKernelWaiter.SharedWaiters pool = new EpollKernelWaiter.SharedWaiters(kernel);
        pool.acquire().releaseShared();
        assertEquals(open + 3, kernel.openDescriptors());
        pool = null;
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (kernel.openDescriptors() != open && System.nanoTime() < deadline) {
            System.gc();
            Thread.sleep(20);
        }
        assertEquals(open, kernel.openDescriptors(), "the descriptors of the pooled waiter");
    }

    @Test
    void closingARuntimeWakesItsPollers() throws Exception {
        SimulatedEpollKernel own = new SimulatedEpollKernel();
        EpollRuntime started = new EpollRuntime(own, 2, 1 << 10, 8);
        started.start();
        awaitCondition(() -> own.blockedWaits() == 2, "both pollers wait in the kernel");
        long start = System.nanoTime();
        started.close();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        // A poller that is not woken makes the close wait a second for it, per reactor.
        assertTrue(elapsedMs < 700, "the close took " + elapsedMs + " ms");
        assertEquals(0, own.openDescriptors());
    }

    @Test
    void aBoundedWaitThatCannotAddItsSocketLeavesTheReadToTheReactor() throws Exception {
        // A process can run out of epoll watches. The bounded wait is only a shortcut, so the read goes on.
        Future<?> peer = serve(socket -> {
            Thread.sleep(200); // until the reader has parked
            socket.getOutputStream().write(WORLD);
            socket.getOutputStream().flush();
            Thread.sleep(200);
            socket.getOutputStream().write(WORLD);
            socket.getOutputStream().flush();
            return null;
        });
        EpollChannel ch = connect(null);
        // The first epoll_ctl of the read is the add to the pooled waiter. The reactor's add comes after it.
        kernel.failControls(LinuxModel.EPOLL_CTL_ADD, 1);
        onVirtualThread(() -> {
            assertEquals(WORLD.length, read(ch, WORLD.length, 5_000).length);
            assertEquals(1, ch.readParks(), "the read parked for the reactor");
            assertEquals(WORLD.length, read(ch, WORLD.length, 5_000).length);
            return null;
        });
        assertEquals(0, ch.fastWaitSocketWakes(), "the channel does not try the bounded wait again");
        assertEquals(2, ch.readParks());
        peer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void aRuntimeThatClosesBeforeItsPollerEndsLeavesTheEventBufferToThePoller() throws Exception {
        SimulatedEpollKernel own = new SimulatedEpollKernel();
        EpollRuntime slow = new EpollRuntime(own, 1, 1 << 10, 8);
        slow.start();
        awaitCondition(() -> own.blockedWaits() == 1, "the poller waits in the kernel");
        // The close wakes the poller. The poller has the event of that wake and has not handled it yet.
        own.holdReturns(thread -> thread.getName().endsWith("-poller"));
        try {
            slow.close(); // gives up on the poller after a second
            own.awaitHeldReturn(5_000);
            assertEquals(2, own.openDescriptors(), "the poller still uses its epoll set");
        } finally {
            own.releaseReturns();
        }
        awaitCondition(() -> own.openDescriptors() == 0, "the poller releases the set when it ends");
        assertEquals(List.of(), own.violations());
    }

    @Test
    void aConnectWithoutADescriptorFailsOnceAndBlamesNoAddress() throws Exception {
        List<InetAddress> blamed = new ArrayList<>();
        DnsResolver twoAddresses = new DnsResolver() {
            @Override
            public List<InetAddress> resolve(String host) throws IOException {
                return List.of(InetAddress.getByName("192.0.2.1"), InetAddress.getByName("192.0.2.2"));
            }

            @Override
            public void reportFailure(InetAddress address) {
                blamed.add(address);
            }
        };
        ConnectionConfig config = ConnectionConfig.builder().dnsResolver(twoAddresses).build();
        try (HttpConnectionPool pool = new HttpConnectionPool(config, runtime)) {
            kernel.limitDescriptors(kernel.openDescriptors());
            Throwable failure = assertThrows(Throwable.class,
                    () -> pool.acquire(Route.direct("http", "two.example.com", 80), 1, RequestOptions.defaults()));
            // Descriptor allocation fails before the handshake with either address.
            assertEquals(List.of(), blamed);
            boolean kernelFailure = false;
            for (Throwable t = failure; t != null; t = t.getCause()) {
                kernelFailure |= t instanceof ChannelException;
            }
            assertTrue(kernelFailure, "the failure of the kernel call must reach the caller: " + failure);
        } finally {
            kernel.limitDescriptors(Integer.MAX_VALUE);
        }
    }

    @Override
    EpollRuntime runtime() {
        return runtime;
    }

    @Override
    EpollKernel kernel() {
        return kernel;
    }

    @Override
    InetSocketAddress remote() {
        return REMOTE;
    }

    @Override
    Socket accept() throws IOException {
        return new SimulatedPeerSocket(kernel.accept(10_000));
    }

    @Override
    InetSocketAddress refusingRemote() {
        return SimulatedEpollKernel.REFUSING;
    }

    @Test
    void aWaiterThatCannotReplaceItsSetTriesAgain() throws Exception {
        EpollKernelWaiter waiter = runtime.sharedWaiters().acquire();
        Runnable release = strand(waiter);
        try {
            serve(socket -> {
                Thread.sleep(5_000);
                return null;
            });
            EpollChannel b = connect(null);
            // Use a limit that still blocks allocation after the waiter closes the old set.
            int open = kernel.openDescriptors();
            kernel.limitDescriptors(open - 1);
            for (int attempt = 0; attempt < 3; attempt++) {
                assertThrows(IOException.class, () -> waiter.add(b.fd(), EpollKernel.EPOLLIN));
                assertEquals(open - 1, kernel.openDescriptors(), "descriptors after a failed attempt");
            }
            waiter.kick();
            kernel.limitDescriptors(Integer.MAX_VALUE);
            waiter.add(b.fd(), EpollKernel.EPOLLIN);
            try {
                assertEquals(open, kernel.openDescriptors());
                assertEquals(EpollKernelWaiter.KICKED, waiter.await(1_000), "the new set sees the kick");
                assertEquals(EpollKernelWaiter.TIMEOUT, waiter.awaitNanos(TimeUnit.MILLISECONDS.toNanos(5)));
            } finally {
                waiter.remove(b.fd());
            }
        } finally {
            kernel.limitDescriptors(Integer.MAX_VALUE);
            release.run();
            waiter.releaseShared();
        }
    }

    @Override
    Runnable holdOpen(EpollChannel channel) {
        return kernel.hold(channel.fd());
    }

    @Override
    Stalled stalledRemote() {
        return new Stalled() {
            @Override
            public InetSocketAddress remote() {
                return SimulatedEpollKernel.STALLING;
            }

            @Override
            public void close() {}
        };
    }
}
