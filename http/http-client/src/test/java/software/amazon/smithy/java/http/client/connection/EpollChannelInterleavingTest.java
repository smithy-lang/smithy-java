/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jetbrains.lincheck.Lincheck;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Small scenarios of {@link EpollChannel} and the pooled kernel waiters on {@link SimulatedEpollKernel},
 * under Lincheck's model checker. Run them with {@code ./gradlew :http:http-client:lincheckTest}.
 *
 * <p>Lincheck can switch threads at every read and write of a shared field. Fray switches only at locks,
 * parks and thread starts, so {@link EpollChannelScheduleTest} cannot see an ordering mistake between two
 * field accesses. Lincheck tries the schedules with one forced switch first, then those with two, and so
 * on, up to the number of invocations.
 *
 * <p>Lincheck does not schedule virtual threads and holds the clock still, so the scenarios use platform
 * threads and no deadlines.
 */
@Tag("lincheck")
class EpollChannelInterleavingTest {

    private static final int INVOCATIONS = Integer.getInteger("epoll.lincheck.invocations", 5_000);
    private static final EpollChannel.SocketOptions OPTIONS = new EpollChannel.SocketOptions(null, null, true);
    private static final InetSocketAddress REMOTE = InetSocketAddress.createUnresolved("peer.invalid", 443);
    private static final int NOT_RUN = Integer.MIN_VALUE;

    private interface Scenario {
        void run() throws Exception;
    }

    private static void explore(Scenario scenario) {
        Lincheck.runConcurrentTest(INVOCATIONS, () -> {
            try {
                scenario.run();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
    }

    @Test
    void aCloseEndsAReadThatWaitsInTheKernel() {
        explore(() -> {
            SimulatedEpollKernel kernel = new SimulatedEpollKernel();
            EpollChannel ch = connect(kernel);
            AtomicInteger read = new AtomicInteger(NOT_RUN);
            Thread reader = new Thread(() -> read.set(read1(ch)));
            reader.start();
            ch.close();
            reader.join();
            check(read.get() == -1, "the read returned " + read.get());
            check(kernel.violations().isEmpty(), kernel.violations().toString());
        });
    }

    @Test
    void aCloseEndsAWriteThatWaitsInTheKernel() {
        explore(() -> {
            SimulatedEpollKernel kernel = new SimulatedEpollKernel();
            EpollChannel ch = connect(kernel);
            kernel.accept(1_000).peerReceiveBuffer(0); // the peer does not read: the write has to wait
            AtomicInteger write = new AtomicInteger(NOT_RUN);
            Thread writer = new Thread(() -> {
                try {
                    ch.writeAddress(0L, 0, 1);
                    write.set(1);
                } catch (IOException e) {
                    write.set(-1);
                }
            });
            writer.start();
            ch.close();
            writer.join();
            check(write.get() == -1, "the write did not fail: " + write.get());
            check(kernel.violations().isEmpty(), kernel.violations().toString());
        });
    }

    @Test
    void aPooledWaiterIsLentToOneThreadAtATime() {
        explore(() -> {
            EpollKernelWaiter.SharedWaiters pool = new EpollKernelWaiter.SharedWaiters(new SimulatedEpollKernel());
            Set<EpollKernelWaiter> lent = ConcurrentHashMap.newKeySet();
            AtomicInteger twice = new AtomicInteger();
            Runnable borrower = () -> {
                for (int i = 0; i < 2; i++) {
                    EpollKernelWaiter waiter = pool.acquire();
                    if (waiter == null) {
                        continue;
                    }
                    if (!lent.add(waiter)) {
                        twice.incrementAndGet();
                    }
                    lent.remove(waiter);
                    waiter.releaseShared();
                }
            };
            Thread one = new Thread(borrower);
            Thread two = new Thread(borrower);
            one.start();
            two.start();
            one.join();
            two.join();
            check(twice.get() == 0, "a pooled waiter was lent to two threads at once");
            check(pool.created() <= 2, "two borrowers made " + pool.created() + " waiters");
        });
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static EpollChannel connect(SimulatedEpollKernel kernel) throws IOException {
        // The reactor is never started: only virtual threads need it.
        EpollRuntime runtime = new EpollRuntime(kernel, 1, 1 << 10, 8);
        EpollChannel ch = EpollChannel.connect(runtime, REMOTE, 0, OPTIONS, null);
        ch.kernelWaitSliceMs(-1); // wait without slices: only a kick or an event ends a wait
        return ch;
    }

    /** Read one byte, untimed. Returns 1, or -1 once the channel is closed or at end of stream. */
    private static int read1(EpollChannel ch) {
        try {
            return ch.readAddress(0L, 0, 1, 0);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
