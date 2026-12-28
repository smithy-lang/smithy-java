/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.extension.ExtendWith;
import org.pastalab.fray.junit.junit5.FrayTestExtension;
import org.pastalab.fray.junit.junit5.annotations.FrayTest;

/**
 * Waits and closes of {@link EpollChannel} on platform threads, run under many thread schedules by Fray on
 * {@link SimulatedEpollKernel}. Run them with {@code ./gradlew :http:http-client:frayTest}. The ordinary
 * test task skips them, because it does not run on the JDK that Fray instruments.
 *
 * <p>Each test states an outcome that must hold in every schedule. A wait that a close fails to end is a
 * deadlock, which Fray reports. A call on a stale descriptor number, or an event of a closed socket, is in
 * {@link SimulatedEpollKernel#violations()}.
 *
 * <p>Fray does not schedule virtual threads, so only platform threads run here. All waits are untimed: a
 * thread is either runnable or blocked on the kernel.
 */
@ExtendWith(FrayTestExtension.class)
class EpollChannelScheduleTest {

    private static final int ITERATIONS = 1_000;
    private static final EpollChannel.SocketOptions OPTIONS = new EpollChannel.SocketOptions(null, null, true);
    private static final InetSocketAddress REMOTE = InetSocketAddress.createUnresolved("peer.invalid", 443);
    private static final int NOT_RUN = Integer.MIN_VALUE;

    private SimulatedEpollKernel kernel;
    private EpollRuntime runtime;

    @FrayTest(iterations = ITERATIONS)
    void aCloseEndsEveryReadOfAThreadThatWaitsInTheKernel() throws Exception {
        EpollChannel ch = connect();
        SimulatedEpollKernel.SimulatedSock peer = kernel.accept(1_000);
        AtomicInteger first = new AtomicInteger(NOT_RUN);
        AtomicInteger second = new AtomicInteger(NOT_RUN);
        Thread reader = start(() -> {
            first.set(read1(ch));
            second.set(read1(ch));
        });
        peer.peerSend(1);
        ch.close();
        reader.join();
        assertTrue(first.get() == 1 || first.get() == -1, "a byte, or the close: " + first.get());
        assertEquals(-1, second.get(), "the close ends the second read");
        assertEquals(List.of(), kernel.violations());
    }

    @FrayTest(iterations = ITERATIONS)
    void aSocketThatOutlivesItsDescriptorIsNeverTakenForTheNextSocket() throws Exception {
        EpollChannel a = connect();
        SimulatedEpollKernel.SimulatedSock peerA = kernel.accept(1_000);
        EpollChannel b = connect();
        SimulatedEpollKernel.SimulatedSock peerB = kernel.accept(1_000);
        Runnable copy = kernel.hold(a.fd()); // a copy of the descriptor elsewhere: the socket outlives its close
        AtomicInteger fromA = new AtomicInteger(NOT_RUN);
        AtomicInteger fromB = new AtomicInteger(NOT_RUN);
        // a has no bytes yet, so its reader waits in the kernel unless the close comes first.
        Thread owner = start(() -> {
            fromA.set(read1(a));
            fromB.set(read1(b)); // the waiter of this thread goes from a to b
        });
        Thread closer = start(a::close);
        closer.join();
        peerA.peerSend(1); // nobody reads it: the socket of a is readable from here on
        peerB.peerSend(1);
        owner.join();
        assertTrue(fromA.get() == 1 || fromA.get() == -1, "a byte, or the close: " + fromA.get());
        assertEquals(1, fromB.get(), "the read on b returns the byte of b");
        assertEquals(List.of(), kernel.violations());
        b.close();
        copy.run();
    }

    @FrayTest(iterations = ITERATIONS)
    void aCloseIsNotLostWhenItsReaderCameFromAnotherChannel() throws Exception {
        EpollChannel a = connect();
        SimulatedEpollKernel.SimulatedSock peerA = kernel.accept(1_000);
        EpollChannel b = connect();
        AtomicInteger fromB = new AtomicInteger(NOT_RUN);
        Thread owner = start(() -> {
            read1(a);
            fromB.set(read1(b)); // b never gets a byte: only the close can end this read
        });
        Thread closerA = start(a::close);
        peerA.peerSend(1);
        b.close();
        owner.join();
        closerA.join();
        assertEquals(-1, fromB.get());
        assertEquals(List.of(), kernel.violations());
    }

    @FrayTest(iterations = ITERATIONS)
    void oneCloseEndsAReaderAndAWriterThatBothWait() throws Exception {
        EpollChannel ch = connect();
        kernel.accept(1_000).peerReceiveBuffer(0); // the peer does not read: the write has to wait
        AtomicInteger read = new AtomicInteger(NOT_RUN);
        AtomicReference<String> write = new AtomicReference<>();
        Thread reader = start(() -> read.set(read1(ch)));
        Thread writer = start(() -> {
            try {
                ch.writeAddress(0L, 0, 1);
                write.set("written");
            } catch (IOException e) {
                write.set("closed");
            }
        });
        ch.close();
        reader.join();
        writer.join();
        assertEquals(-1, read.get());
        assertEquals("closed", write.get());
        assertEquals(List.of(), kernel.violations());
    }

    @FrayTest(iterations = ITERATIONS)
    void twoThreadsThatUseOneConnectionInTurnEachGetTheirByte() throws Exception {
        EpollChannel ch = connect();
        SimulatedEpollKernel.SimulatedSock peer = kernel.accept(1_000);
        AtomicInteger first = new AtomicInteger(NOT_RUN);
        AtomicInteger second = new AtomicInteger(NOT_RUN);
        Thread feeder = start(() -> {
            peer.peerSend(1);
            peer.peerSend(1);
        });
        Thread one = start(() -> first.set(read1(ch)));
        one.join();
        Thread two = start(() -> second.set(read1(ch)));
        two.join();
        feeder.join();
        assertEquals(1, first.get());
        assertEquals(1, second.get());
        assertEquals(List.of(), kernel.violations());
        ch.close();
    }

    @FrayTest(iterations = ITERATIONS)
    void aConnectThatTakesTheNumberOfAClosingChannelUsesItsOwnSocket() throws Exception {
        EpollChannel a = connect();
        SimulatedEpollKernel.SimulatedSock peerA = kernel.accept(1_000);
        AtomicInteger fromA = new AtomicInteger(NOT_RUN);
        AtomicInteger fromB = new AtomicInteger(NOT_RUN);
        Thread reader = start(() -> fromA.set(read1(a)));
        Thread closer = start(a::close);
        Thread connector = start(() -> {
            try {
                EpollChannel b = connect(); // gets the number of a if the close released it first
                kernel.accept(1_000).peerSend(1);
                fromB.set(read1(b));
                b.close();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        peerA.peerSend(1);
        reader.join();
        closer.join();
        connector.join();
        assertTrue(fromA.get() == 1 || fromA.get() == -1, "a byte, or the close: " + fromA.get());
        assertEquals(1, fromB.get(), "the read on b returns the byte of b");
        assertEquals(List.of(), kernel.violations());
    }

    private EpollChannel connect() throws IOException {
        if (kernel == null) {
            kernel = new SimulatedEpollKernel();
            runtime = new EpollRuntime(kernel, 1, 1 << 10, 8); // never started: only virtual threads need the reactor
        }
        EpollChannel ch = EpollChannel.connect(runtime, REMOTE, 0, OPTIONS, null);
        ch.kernelWaitSliceMs(-1); // wait without slices: blocked means blocked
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

    private static Thread start(Runnable body) {
        Thread thread = new Thread(body);
        thread.start();
        return thread;
    }
}
