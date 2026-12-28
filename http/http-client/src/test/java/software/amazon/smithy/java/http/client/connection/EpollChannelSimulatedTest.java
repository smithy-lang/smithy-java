/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.channel.ChannelException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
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
