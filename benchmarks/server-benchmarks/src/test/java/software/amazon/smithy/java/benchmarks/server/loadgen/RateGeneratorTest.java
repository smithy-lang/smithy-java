/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.benchmarks.server.loadgen.LoadGenerator.WindowListener;
import software.amazon.smithy.java.benchmarks.server.loadgen.RateGenerator.Result;
import software.amazon.smithy.java.benchmarks.server.loadgen.RateGenerator.StopRule;

class RateGeneratorTest {

    private static final String OK = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok";
    private static final byte[] POST = StubHttpServer.bytes(
            "POST /bucket/key HTTP/1.1\r\nHost: localhost\r\nContent-Length: 5\r\n\r\nhello");
    private static final long BODY = 2;
    private static final int WITHIN_10_MS = 2;
    private static final int WITHIN_50_MS = 3;

    private StubHttpServer server;
    private CannedResponder canned;
    private RateGenerator generator;

    @BeforeEach
    void setUp() throws IOException {
        server = new StubHttpServer(OK);
        canned = new CannedResponder(2);
        canned.answer(POST.length, StubHttpServer.bytes(OK));
        generator = new RateGenerator();
    }

    @AfterEach
    void tearDown() throws IOException {
        generator.close();
        canned.close();
        server.close();
    }

    private static long millis(long n) {
        return TimeUnit.MILLISECONDS.toNanos(n);
    }

    @Test
    void everyArrivalScheduledInTheWindowIsOfferedAndAccountedFor() throws IOException {
        generator.prepare(canned.address(), 16, 2, POST, 200, false, BODY);
        generator.begin(2_000);

        Result result = generator.window(millis(500), WindowListener.NONE, StopRule.NEVER);
        generator.end();

        assertThat(result.planned).as("2,000 a second for half a second").isBetween(999L, 1_001L);
        assertThat(result.scheduled).isEqualTo(result.planned);
        assertThat(result.sent).isEqualTo(result.planned);
        assertThat(result.completed).isEqualTo(result.planned);
        assertThat(result.failed + result.timedOut + result.unsent() + result.outstandingAtEnd).isZero();
        assertThat(result.conserved()).isTrue();
        assertThat(result.stoppedEarly).isFalse();
        assertThat(result.latency.count()).isEqualTo(result.planned);
        assertThat(result.serviceLatency.count()).isEqualTo(result.planned);
        assertThat(result.scheduleDelay.count()).isEqualTo(result.planned);
        assertThat(result.receiveGap.count()).isEqualTo(result.planned);
        assertThat(result.onTime[WITHIN_50_MS]).isEqualTo(result.planned);
        assertThat(result.achievedRate()).isCloseTo(2_000, Offset.offset(5.0));
        assertThat(result.threads).isEqualTo(2);
        assertThat(result.connections).isEqualTo(16);
        assertThat(result.perThread).hasSize(2);
        assertThat(result.perThread[0].planned + result.perThread[1].planned).isEqualTo(result.planned);
        assertThat(result.perThread[0].connections).isEqualTo(8);
    }

    @Test
    void aWindowAfterPracticeWindowsCountsOnlyItsOwnArrivals() throws IOException {
        generator.prepare(canned.address(), 16, 2, POST, 200, false, BODY);
        generator.begin(2_000);
        // Every edge marks a practice window. These come faster than a practice window lasts, so each replaces
        // one that is still open with requests in flight, and the last is still open when the real one is marked.
        for (int i = 0; i < 6; i++) {
            generator.edge(millis(100), edgeEpochMicros -> {});
        }

        Result result = generator.window(millis(500), WindowListener.NONE, StopRule.NEVER);
        generator.end();

        assertThat(result.planned).isBetween(999L, 1_001L);
        assertThat(result.scheduled).isEqualTo(result.planned);
        assertThat(result.sent).isEqualTo(result.planned);
        assertThat(result.completed).as("nothing of a practice window is counted").isEqualTo(result.planned);
        assertThat(result.failed + result.timedOut + result.unsent() + result.outstandingAtEnd).isZero();
        assertThat(result.conserved()).isTrue();
        assertThat(result.latency.count()).isEqualTo(result.planned);
        assertThat(result.scheduleDelay.count()).isEqualTo(result.planned);
        assertThat(result.receiveGap.count()).isEqualTo(result.planned);

        // Load can end while a practice window is open: it is nobody's to wait for.
        generator.begin(1_000);
        generator.edge(millis(50), edgeEpochMicros -> {});
        generator.end();
    }

    @Test
    void theWindowOwnsAnExactRangeOfTheScheduleAtAnyRate() throws IOException {
        generator.prepare(canned.address(), 6, 3, POST, 200, false, BODY);
        generator.begin(333.3);

        Result first = generator.window(millis(300), WindowListener.NONE, StopRule.NEVER);
        Result second = generator.window(millis(300), WindowListener.NONE, StopRule.NEVER);
        generator.end();

        for (Result result : List.of(first, second)) {
            assertThat(result.planned).as("counted one arrival at a time from the schedule's definition")
                    .isEqualTo(plannedByEnumeration(result));
            assertThat(result.planned).isBetween(99L, 101L);
            long perThread = 0;
            for (var thread : result.perThread) {
                perThread += thread.planned;
            }
            assertThat(perThread).isEqualTo(result.planned);
            assertThat(result.scheduled).isEqualTo(result.planned);
            assertThat(result.completed).isEqualTo(result.planned);
            assertThat(result.conserved()).isTrue();
            assertThat(result.announcedLate).isFalse();
        }
    }

    @Test
    void connectionsAreUsedInRotation() throws IOException {
        generator.prepare(server.address(), 8, 1, POST, 200, false, BODY);
        long prepared = server.requests.get();
        generator.begin(400);

        Result result = generator.window(millis(200), WindowListener.NONE, StopRule.NEVER);
        generator.end();

        assertThat(result.completed).isEqualTo(result.planned);
        assertThat(server.connections.get()).as("no connection was opened or replaced").isEqualTo(8);
        assertThat(server.requests.get()).isGreaterThanOrEqualTo(prepared + result.planned);
        assertThat(result.maxInUse).as("responses take far less than the 2.5 ms between arrivals").isLessThan(8);
    }

    @Test
    void theCountsAddUpWhenTheServerStallsAndRequestsTimeOut() throws IOException {
        generator.timeoutNanos(millis(150));
        generator.sweepNanos(millis(2));
        generator.prepare(server.address(), 4, 2, POST, 200, false, BODY);
        // Twenty more requests are answered. Every one after that is read and never answered.
        server.stallFromRequest = server.requests.get() + 21;
        generator.begin(200);

        Result result = generator.window(millis(400), WindowListener.NONE, StopRule.NEVER);

        assertThat(result.planned).isBetween(79L, 81L);
        assertThat(result.scheduled).isEqualTo(result.planned);
        assertThat(result.completed).as("only what was answered before the stall").isLessThanOrEqualTo(20);
        assertThat(result.timedOut).as("requests the server swallowed").isPositive();
        assertThat(result.unsentExpired).as("arrivals that never got a connection").isPositive();
        assertThat(result.sent).isEqualTo(result.completed + result.failed + result.timedOut);
        assertThat(result.scheduled).isEqualTo(result.sent + result.unsent());
        assertThat(result.conserved()).isTrue();
        assertThat(result.outstandingAtEnd).isZero();
        assertThat(result.outstandingAtClose).as("the window closed with arrivals unresolved").isPositive();
        assertThat(result.waitingAtClose).isPositive().isLessThanOrEqualTo(result.outstandingAtClose);
        assertThat(result.replacedConnections).as("a timed-out connection is replaced").isPositive();
        assertThat(result.exhaustedArrivals).as("arrivals that waited through a pass over the sockets")
                .isGreaterThanOrEqualTo(result.unsentExpired);
        assertThat(result.censoredWaits).as("the arrivals that waited longest never got a connection")
                .isEqualTo(result.unsentExpired);
        assertThat(result.maxCensoredWaitNanos).isGreaterThanOrEqualTo(millis(140));
        assertThat(result.onTime[WITHIN_50_MS]).as("only successes are on time").isEqualTo(result.completed);
        assertThat(result.onTimeFraction(WITHIN_50_MS)).isLessThan(0.3);
        assertThat(result.misses).as("every arrival that did not complete is a miss, once")
                .isEqualTo(result.planned - result.completed);
        assertThat(RateRules.STANDARD.pointFailures(result)).isNotEmpty();
    }

    @Test
    void aTimedOutRequestIsNotCountedAgainWhenItsResponseComesLate() throws IOException {
        generator.timeoutNanos(millis(60));
        generator.sweepNanos(millis(2));
        generator.prepare(server.address(), 4, 1, POST, 200, false, BODY);
        server.answerDelayMillis = 150;
        generator.begin(20);

        Result result = generator.window(millis(200), WindowListener.NONE, StopRule.NEVER);

        assertThat(result.planned).isBetween(3L, 5L);
        assertThat(result.timedOut).isEqualTo(result.planned);
        assertThat(result.completed).isZero();
        assertThat(result.conserved()).isTrue();
        assertThat(result.replacedConnections).isGreaterThanOrEqualTo(result.planned);
    }

    @Test
    void latencyRunsFromTheScheduledTimeWhenTheGeneratorIsLateAndTheResultIsInvalid() throws IOException {
        var stalled = new AtomicBoolean();
        generator.prepare(canned.address(), 8, 1, POST, 200, false, BODY);
        generator.begin(1_000);
        // Hold the generator's only thread for 40 ms in the middle of the window.
        long[] windowOpened = new long[1];
        generator.interference((thread, sequence) -> {
            if (windowOpened[0] != 0 && System.nanoTime() - windowOpened[0] > millis(100)
                    && stalled.compareAndSet(false, true)) {
                try {
                    Thread.sleep(40);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });

        Result result = generator.window(millis(300), new WindowListener() {
            @Override
            public void opened(long edgeEpochMicros) {
                windowOpened[0] = System.nanoTime();
            }
        }, StopRule.NEVER);
        generator.end();

        assertThat(stalled).isTrue();
        assertThat(result.completed).isEqualTo(result.planned);
        assertThat(result.conserved()).isTrue();
        // About forty arrivals came due while the thread was held. They were sent late and answered at once.
        assertThat(result.scheduleDelay.max()).isGreaterThanOrEqualTo(millis(35));
        assertThat(result.latency.max()).as("measured from when the request should have been sent")
                .isGreaterThanOrEqualTo(millis(35));
        assertThat(result.planned - result.onTime[WITHIN_10_MS]).as("arrivals more than 10 ms late")
                .isGreaterThanOrEqualTo(20);
        assertThat(result.serviceLatency.valueAtPercentile(50)).as("the server answered promptly throughout")
                .isLessThan(millis(10));
        assertThat(result.poolWait.count()).as("lateness is not pool wait").isLessThanOrEqualTo(result.queuedArrivals);

        assertThat(RateRules.STANDARD.generatorProblems(result))
                .as("a generator that fell 40 ms behind did not keep its schedule")
                .anyMatch(problem -> problem.startsWith("schedule delay"));
    }

    @Test
    void anArrivalThatWaitsForAConnectionKeepsItsScheduledTime() throws IOException {
        generator.prepare(server.address(), 1, 1, POST, 200, false, BODY);
        // One connection, 20 ms per response, an arrival every 10 ms: each waits 10 ms longer than the last.
        server.answerDelayMillis = 20;
        generator.begin(100);

        Result result = generator.window(millis(200), WindowListener.NONE, StopRule.NEVER);
        generator.end();

        assertThat(result.planned).isBetween(19L, 21L);
        assertThat(result.completed).isEqualTo(result.planned);
        assertThat(result.conserved()).isTrue();
        assertThat(result.queuedArrivals).isGreaterThanOrEqualTo(result.planned - 2);
        assertThat(result.exhaustedArrivals).isGreaterThanOrEqualTo(result.planned - 3);
        assertThat(result.maxQueueDepth).isGreaterThanOrEqualTo(8);
        assertThat(result.poolWait.max()).as("the last arrival waited for all the others").isGreaterThan(millis(150));
        // Latency includes the wait: the arrival was not re-stamped when it finally got a connection.
        assertThat(result.latency.max()).isGreaterThanOrEqualTo(result.poolWait.max() + millis(15));
        assertThat(result.serviceLatency.max()).as("write to response is one response time")
                .isLessThan(result.latency.max() / 2);
        assertThat(result.scheduleDelay.valueAtPercentile(50)).as("waiting for a connection is not schedule delay")
                .isLessThan(millis(5));
        assertThat(result.outstandingAtClose).isPositive();
        assertThat(RateRules.STANDARD.poolLimited(result)).as("flagged").isTrue();
        assertThat(RateRules.STANDARD.pointFailures(result))
                .as("waiting for a connection does not fail a point: every arrival completed within 50 ms or "
                        + "its lateness is what fails it")
                .noneMatch(failure -> failure.contains("pool"));
    }

    @Test
    void aFullQueueDropsArrivalsAndCountsThemUnsent() throws IOException {
        generator.waitingCapacity(4);
        generator.prepare(server.address(), 1, 1, POST, 200, false, BODY);
        server.answerDelayMillis = 100;
        generator.begin(200);

        Result result = generator.window(millis(200), WindowListener.NONE, StopRule.NEVER);
        generator.end();

        assertThat(result.unsentQueueFull).isPositive();
        assertThat(result.maxQueueDepth).isEqualTo(4);
        assertThat(result.conserved()).isTrue();
        assertThat(result.scheduled).isEqualTo(result.sent + result.unsentQueueFull);
        assertThat(RateRules.STANDARD.pointFailures(result)).anyMatch(failure -> failure.contains("could not be sent"));
    }

    @Test
    void aWindowThatHasCertainlyFailedIsStoppedAndReportedAsAProvedFailure() throws IOException {
        generator.sweepNanos(millis(2));
        generator.prepare(server.address(), 2, 1, POST, 200, false, BODY);
        server.answerDelayMillis = 100;
        generator.begin(200);
        boolean[] closed = new boolean[1];

        long start = System.nanoTime();
        Result result = generator.window(TimeUnit.SECONDS.toNanos(30), new WindowListener() {
            @Override
            public void closed(long edgeEpochMicros) {
                closed[0] = true;
            }
        }, new StopRule(0.01, -1, false));

        assertThat(System.nanoTime() - start).isLessThan(TimeUnit.SECONDS.toNanos(10));
        assertThat(result.stoppedEarly).isTrue();
        assertThat(result.stopReason).isEqualTo("late");
        assertThat(closed[0]).as("the window never reached its end").isFalse();
        assertThat(result.planned).isBetween(5_999L, 6_001L);
        assertThat(result.misses).as("more than 1% of the window's arrivals had missed").isGreaterThan(60);
        assertThat(result.notOffered).as("most of the window was never offered").isGreaterThan(5_000);
        assertThat(result.scheduled).isEqualTo(result.planned - result.notOffered);
        assertThat(result.cancelledWaiting).isPositive();
        assertThat(result.exhaustedArrivals).as("the arrivals cancelled while waiting had found the pool exhausted")
                .isGreaterThanOrEqualTo(result.cancelledWaiting);
        assertThat(result.censoredWaits).isEqualTo(result.cancelledWaiting);
        assertThat(result.conserved()).isTrue();
        assertThat(result.onTimeUpperBound()).isLessThan(0.99);
        assertThat(RateRules.STANDARD.pointFailures(result)).anyMatch(failure -> failure.startsWith("stopped early"));

        // The server is left with a backlog and the pool is gone: the generator has to be prepared again.
        assertThatThrownBy(() -> generator.begin(10)).isInstanceOf(IllegalStateException.class);
        generator.prepare(canned.address(), 2, 1, POST, 200, false, BODY);
        generator.begin(100);
        assertThat(generator.window(millis(100), WindowListener.NONE, StopRule.NEVER).conserved()).isTrue();
        generator.end();
    }

    @Test
    void aRequestTheSocketDoesNotTakeWholeIsWrittenInPiecesAndTimedFromItsFirstWrite() throws IOException {
        // Far more than a loopback socket's buffers hold on any system, so the write cannot finish until the
        // server reads.
        byte[] body = new byte[32 * 1024 * 1024];
        byte[] head = StubHttpServer.bytes("POST /big HTTP/1.1\r\nHost: localhost\r\nContent-Length: " + body.length
                + "\r\n\r\n");
        byte[] large = new byte[head.length + body.length];
        System.arraycopy(head, 0, large, 0, head.length);
        // The server reads the head, then waits 100 ms before it reads the body.
        server.bodyReadPauseMillis = 100;
        generator.prepare(server.address(), 2, 1, large, 200, false, BODY);
        generator.begin(4);

        Result result = generator.window(millis(500), WindowListener.NONE, StopRule.NEVER);
        generator.end();

        assertThat(result.planned).isBetween(1L, 3L);
        assertThat(result.completed).isEqualTo(result.planned);
        assertThat(result.conserved()).isTrue();
        assertThat(result.partialWrites).as("32 megabytes do not fit a socket buffer").isEqualTo(result.planned);
        assertThat(result.maxWriteNanos).isGreaterThanOrEqualTo(millis(80));
        assertThat(result.serviceLatency.valueAtPercentile(0)).as("timed from the first write attempt")
                .isGreaterThanOrEqualTo(millis(80));
        assertThat(result.sent).isEqualTo(result.planned);
    }

    @Test
    void anUnexpectedStatusIsAFailedArrivalNotASuccess() throws IOException {
        generator.prepare(server.address(), 4, 1, POST, 200, false, BODY);
        server.failFromRequest = server.requests.get() + 11;
        generator.begin(200);

        Result result = generator.window(millis(200), WindowListener.NONE, StopRule.NEVER);
        generator.end();

        assertThat(result.completed).isLessThanOrEqualTo(10);
        assertThat(result.failed).isEqualTo(result.planned - result.completed);
        assertThat(result.conserved()).isTrue();
        assertThat(result.onTime[WITHIN_50_MS]).as("a prompt error is not on time").isEqualTo(result.completed);
        assertThat(result.latency.count()).isEqualTo(result.completed);
    }

    @Test
    void aResponseOfTheWrongShapeFailsTheRun() throws IOException {
        generator.prepare(server.address(), 2, 1, POST, 200, false, BODY);
        server.response = StubHttpServer.bytes("HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nbad");
        generator.begin(100);

        assertThatThrownBy(() -> generator.window(millis(200), WindowListener.NONE, StopRule.NEVER))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("response body of 3 bytes, expected 2");
        assertThatThrownBy(() -> generator.begin(10)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void bytesThatAnswerNoRequestFailTheRun() throws IOException {
        generator.prepare(server.address(), 1, 1, POST, 200, false, BODY);
        server.answerTwiceRequest = server.requests.get() + 3;
        generator.begin(100);

        assertThatThrownBy(() -> generator.window(millis(300), WindowListener.NONE, StopRule.NEVER))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("bytes");
    }

    @Test
    void edgesAreEvenlySpacedWhateverHappensBetweenThem() throws Exception {
        generator.prepare(canned.address(), 4, 1, POST, 200, false, BODY);
        generator.begin(500);
        List<Long> edges = new ArrayList<>();

        var first = generator.edge(0, edges::add);
        // Being slow to ask for the next edge does not move it.
        Thread.sleep(30);
        var second = generator.edge(millis(50), edges::add);
        var third = generator.edge(millis(50), edges::add);
        generator.end();

        assertThat(edges.get(1) - edges.get(0)).isBetween(49_000L, 51_000L);
        assertThat(edges.get(2) - edges.get(1)).isBetween(49_000L, 51_000L);
        assertThat(second.arrivals).isGreaterThan(first.arrivals);
        assertThat(third.arrivals - second.arrivals).as("50 ms at 500 a second").isBetween(15L, 35L);
        assertThat(third.completions).isPositive();
        assertThat(third.lost).isZero();
    }

    @Test
    void endDrainsAndTheLoadCanBeginAgainOnAFreshSchedule() throws IOException {
        generator.prepare(server.address(), 2, 1, POST, 200, false, BODY);
        server.answerDelayMillis = 30;
        generator.begin(50);
        generator.window(millis(100), WindowListener.NONE, StopRule.NEVER);
        long before = server.requests.get();
        generator.end();
        long afterEnd = server.requests.get();

        generator.begin(100);
        Result result = generator.window(millis(100), WindowListener.NONE, StopRule.NEVER);
        generator.end();

        assertThat(afterEnd - before).as("nothing is offered once the load has ended").isLessThanOrEqualTo(3);
        assertThat(result.planned).isBetween(9L, 11L);
        assertThat(result.conserved()).isTrue();
        assertThat(server.connections.get()).as("the pool was kept").isEqualTo(2);
    }

    @Test
    void rejectsInvalidUse() throws IOException {
        assertThatThrownBy(() -> generator.begin(10)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> generator.prepare(server.address(), 1, 2, POST, 200, false, BODY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> generator.prepare(server.address(), 2, 1, POST, 201, false, BODY))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("got status 200, expected 201");
        generator.prepare(server.address(), 2, 1, POST, 200, false, BODY);
        assertThatThrownBy(() -> generator.begin(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> generator.window(1, WindowListener.NONE, StopRule.NEVER))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theControlChannelCarriesTheRateCommandsAndTheirResults() throws Exception {
        try (var listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                var loadGenerator = new LoadGenerator()) {
            CompletableFuture<Void> serving = CompletableFuture.runAsync(() -> {
                try (Socket control = listener.accept()) {
                    loadGenerator.serve(control.getInputStream(), control.getOutputStream());
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            var address = new InetSocketAddress("127.0.0.1", listener.getLocalPort());
            try (var client = LoadGeneratorClient.connect(address)) {
                assertThatThrownBy(() -> client.rateBegin(10))
                        .isInstanceOf(IOException.class)
                        .hasMessageContaining("prepare before begin");

                client.ratePrepare(canned.address(), 8, 2, POST, 200, false, BODY);
                client.rateBegin(1_000);
                List<Long> edges = new ArrayList<>();
                client.rateEdge(0, edges::add);
                var progress = client.rateEdge(millis(100), edges::add);
                long[] signals = new long[2];
                Result result = client.rateWindow(millis(200), new WindowListener() {
                    @Override
                    public void opened(long edgeEpochMicros) {
                        signals[0] = edgeEpochMicros;
                    }

                    @Override
                    public void closed(long edgeEpochMicros) {
                        signals[1] = edgeEpochMicros;
                    }
                }, RateRules.STANDARD.stopRule());
                client.rateEnd();
                client.collectGarbage();

                assertThat(edges).hasSize(2);
                assertThat(result.gcCount).as("no collection of the generator's own in the window").isZero();
                assertThat(edges.get(1) - edges.get(0)).isBetween(99_000L, 101_000L);
                assertThat(progress.arrivals).isBetween(80L, 140L);
                assertThat(signals[1] - signals[0]).isBetween(199_000L, 201_000L);
                assertThat(result.planned).isBetween(199L, 201L);
                assertThat(result.completed).isEqualTo(result.planned);
                assertThat(result.conserved()).isTrue();
                assertThat(result.offeredRate).isEqualTo(1_000);
                assertThat(result.latency.count()).isEqualTo(result.planned);
                assertThat(result.perThread).hasSize(2);
                assertThat(result.perThread[0].connections).isEqualTo(4);
                assertThat(result.stopReason).isEmpty();

                // The closed loop still works on the same channel afterwards.
                client.prepare(canned.address(), 2, POST, 200, false, BODY);
                assertThat(client.run(20).completed()).isEqualTo(20);
            }
            serving.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void theCannedResponderRebuildsAResponseOfTheSameShape() throws IOException {
        var chunked = new RawResponse(200,
                List.of(Map.entry("Transfer-Encoding", "chunked"), Map.entry("X-A", "b")),
                StubHttpServer.bytes("hello"));
        var reader = new Http1ResponseReader(new ByteArrayInputStream(CannedResponder.responseBytes(chunked)));
        RawResponse read = reader.read(false);

        assertThat(read.status()).isEqualTo(200);
        assertThat(read.headers()).hasSize(2);
        assertThat(read.body()).isEqualTo(StubHttpServer.bytes("hello"));
        assertThat(reader.hasUnreadBytes()).isFalse();
    }

    /**
     * How many arrivals the schedule puts in a result's window, found by walking the schedule: arrival n is due
     * round(n * interval) after the epoch and belongs to the window if that is in [open, close).
     */
    private static long plannedByEnumeration(Result result) {
        double interval = 1e9 / result.offeredRate;
        long open = result.openAfterEpochNanos;
        long close = open + result.windowNanos;
        long planned = 0;
        for (long n = 0;; n++) {
            long due = Math.round(n * interval);
            if (due >= close) {
                return planned;
            }
            if (due >= open) {
                planned++;
            }
        }
    }

    @Test
    void theFirstSequenceAtOrAfterAnInstantAgreesWithWalkingTheSchedule() {
        for (double rate : new double[] {1, 3, 333.3, 1_000, 123_456.7, 1_000_000}) {
            double interval = 1e9 / rate;
            for (long instant : new long[] {0,
                    1,
                    999,
                    1_000,
                    1_001,
                    20_000_000,
                    20_000_001,
                    333_333_333,
                    1_000_000_000}) {
                long expected = 0;
                while (Math.round(expected * interval) < instant) {
                    expected++;
                }
                assertThat(RateGenerator.sequenceAtOrAfter(instant, interval)).as("rate %s, instant %d", rate, instant)
                        .isEqualTo(expected);
            }
        }
    }

    @Test
    void theSnapshotAtTheWindowsCloseIsTakenBeforeTheGeneratorCatchesUp() throws IOException {
        generator.prepare(server.address(), 16, 1, POST, 200, false, BODY);
        server.answerDelayMillis = 5;
        generator.begin(1_000);
        long[] windowOpened = new long[1];
        var stalled = new AtomicBoolean();
        // Hold the only thread from 30 ms before the window closes until 30 ms after.
        generator.interference((thread, sequence) -> {
            if (windowOpened[0] != 0 && System.nanoTime() - windowOpened[0] > millis(270)
                    && stalled.compareAndSet(false, true)) {
                sleep(60);
            }
        });

        Result result = generator.window(millis(300), new WindowListener() {
            @Override
            public void opened(long edgeEpochMicros) {
                windowOpened[0] = System.nanoTime();
            }
        }, StopRule.NEVER);
        generator.end();

        assertThat(result.completed).isEqualTo(result.planned);
        assertThat(result.conserved()).isTrue();
        // At the close: the thirty or so arrivals that came due while the thread was held, and the requests that
        // were in flight when it was held, whose responses had arrived and were unread. When the thread wakes
        // it reads those responses first; the snapshot must not have waited for that.
        assertThat(result.outstandingAtClose).isBetween(33L, 60L);
        assertThat(result.waitingAtClose).as("the arrivals that came due in the stall had not been queued yet")
                .isZero();
    }

    @Test
    void everyArrivalThatMissesTheDeadlineIsCountedOnceWhenTheGeneratorFallsFarBehind() throws IOException {
        generator.sweepNanos(millis(1));
        generator.prepare(canned.address(), 8, 1, POST, 200, false, BODY);
        generator.begin(1_000);
        long[] windowOpened = new long[1];
        var stalled = new AtomicBoolean();
        // 120 ms, more than twice the 50 ms deadline: arrivals are reached after sweeps have passed their
        // deadlines, in several catch-up batches.
        generator.interference((thread, sequence) -> {
            if (windowOpened[0] != 0 && System.nanoTime() - windowOpened[0] > millis(100)
                    && stalled.compareAndSet(false, true)) {
                sleep(120);
            }
        });

        Result result = generator.window(millis(400), new WindowListener() {
            @Override
            public void opened(long edgeEpochMicros) {
                windowOpened[0] = System.nanoTime();
            }
        }, StopRule.NEVER);
        generator.end();

        assertThat(result.completed).isEqualTo(result.planned);
        assertThat(result.planned - result.onTime[WITHIN_50_MS]).as("arrivals that came due in the first 70 ms")
                .isBetween(55L, 100L);
        assertThat(result.misses).as("exactly the arrivals that were not on time, each once")
                .isEqualTo(result.planned - result.onTime[WITHIN_50_MS]);
    }

    @Test
    void aStallBeforeReadingAnErrorResponseMakesTheResultInvalidEvenWithThePunctualSchedule() throws IOException {
        generator.prepare(server.address(), 2, 1, POST, 200, false, BODY);
        server.failFromRequest = server.requests.get() + 1;
        generator.begin(20);
        boolean[] windowOpen = new boolean[1];
        long[] last = {-1};
        // Hold the thread for 30 ms right after each arrival is sent. The next is not due for 50 ms, so the
        // schedule is kept, while the error response sits unread.
        generator.interference((thread, sequence) -> {
            if (windowOpen[0] && last[0] >= 0 && sequence != last[0]) {
                sleep(30);
            }
            last[0] = sequence;
        });

        Result result = generator.window(millis(300), new WindowListener() {
            @Override
            public void opened(long edgeEpochMicros) {
                windowOpen[0] = true;
            }
        }, StopRule.NEVER);
        generator.end();

        assertThat(result.failed).as("every response was an error").isEqualTo(result.planned);
        assertThat(result.latency.count()).isZero();
        assertThat(result.scheduleDelay.max()).as("no arrival came due during a stall").isLessThan(millis(10));
        assertThat(result.receiveGap.count()).as("a failed response has a receive gap too").isEqualTo(result.planned);
        assertThat(result.receiveGap.max()).isGreaterThanOrEqualTo(millis(25));
        assertThat(result.loopGap.max()).isGreaterThanOrEqualTo(millis(25));
        assertThat(result.loopGap.valueAtPercentile(50)).as("most of the window's time went by in stalls")
                .isGreaterThanOrEqualTo(millis(25));
        assertThat(RateRules.STANDARD.generatorProblems(result))
                .as("not a valid server failure: the generator was not reading")
                .anyMatch(problem -> problem.startsWith("receive gap"))
                .anyMatch(problem -> problem.startsWith("loop gap"))
                .noneMatch(problem -> problem.startsWith("schedule delay"));
    }

    @Test
    void aResponseOfManyReadBuffersIsReadInOnePassAndHasAReceiveGap() throws IOException {
        int size = 1_000_000;
        byte[] head = StubHttpServer.bytes("HTTP/1.1 200 OK\r\nContent-Length: " + size + "\r\n\r\n");
        byte[] large = new byte[head.length + size];
        System.arraycopy(head, 0, large, 0, head.length);
        server.response = large;
        generator.prepare(server.address(), 2, 1, POST, 200, false, size);
        generator.begin(20);

        Result result = generator.window(millis(300), WindowListener.NONE, StopRule.NEVER);
        generator.end();

        assertThat(result.completed).isEqualTo(result.planned);
        assertThat(result.receiveGap.count()).isEqualTo(result.planned);
        assertThat(result.readBudgetExhausted).as("a megabyte is within one pass's budget").isZero();
        assertThat(result.maxReadPasses).as("a megabyte arrives over a few passes at most, not one buffer a pass")
                .isLessThan(16);
        assertThat(result.loopGap.count()).as("weighted by time: about the window and its tail, in nanoseconds")
                .isGreaterThanOrEqualTo(millis(290));
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void aResponseThatHasArrivedWholeIsReadInOnePassThoughItFillsMoreThanOneBuffer() throws IOException {
        // 100 KB: more than the 64 KB read buffer, and little enough to sit whole in a socket's receive buffer.
        int size = 100_000;
        byte[] head = StubHttpServer.bytes("HTTP/1.1 200 OK\r\nContent-Length: " + size + "\r\n\r\n");
        byte[] large = new byte[head.length + size];
        System.arraycopy(head, 0, large, 0, head.length);
        server.response = large;
        generator.prepare(server.address(), 2, 1, POST, 200, false, size);
        generator.begin(20);
        boolean[] windowOpen = new boolean[1];
        long[] last = {-1};
        // Hold the thread for 20 ms after each send, so the whole response is waiting when it reads again.
        generator.interference((thread, sequence) -> {
            if (windowOpen[0] && last[0] >= 0 && sequence != last[0]) {
                sleep(20);
            }
            last[0] = sequence;
        });

        Result result = generator.window(millis(300), new WindowListener() {
            @Override
            public void opened(long edgeEpochMicros) {
                windowOpen[0] = true;
            }
        }, StopRule.NEVER);
        generator.end();

        assertThat(result.completed).isEqualTo(result.planned);
        assertThat(result.maxReadPasses).as("two buffers, one pass").isEqualTo(1);
    }

    @Test
    void aResponseReadOverManyPassesKeepsTheTimeItsBytesMayHaveWaited() throws IOException {
        int size = 1_000_000;
        byte[] head = StubHttpServer.bytes("HTTP/1.1 200 OK\r\nContent-Length: " + size + "\r\n\r\n");
        byte[] large = new byte[head.length + size];
        System.arraycopy(head, 0, large, 0, head.length);
        server.response = large;
        // A pass may read 100 KB, so a megabyte takes ten passes or so, and each pass is made to last 2 ms.
        generator.pollByteBudget(100_000);
        generator.prepare(server.address(), 2, 1, POST, 200, false, size);
        generator.begin(10);
        boolean[] windowOpen = new boolean[1];
        generator.interference((thread, sequence) -> {
            if (windowOpen[0]) {
                sleep(2);
            }
        });

        Result result = generator.window(millis(300), new WindowListener() {
            @Override
            public void opened(long edgeEpochMicros) {
                windowOpen[0] = true;
            }
        }, StopRule.NEVER);
        generator.end();

        assertThat(result.completed).isEqualTo(result.planned);
        assertThat(result.maxReadPasses).isGreaterThanOrEqualTo(5);
        assertThat(result.readBudgetExhausted).as("the budget ran out again and again").isGreaterThanOrEqualTo(4);
        // The bytes left behind by the first pass that ran out of budget had been waiting since then. Reads
        // that came up short in between must not have made the generator forget it.
        assertThat(result.receiveGap.valueAtPercentile(0)).as("the smallest receive gap of any response")
                .isGreaterThanOrEqualTo(millis(8));
        assertThat(RateRules.STANDARD.generatorProblems(result)).anyMatch(problem -> problem.startsWith("receive gap"));
    }

    @Test
    void theSnapshotAtTheWindowsCloseIsTakenBeforeAResponseReadAcrossTheCloseIsCounted() throws IOException {
        generator.prepare(server.address(), 16, 1, POST, 200, false, BODY);
        server.answerDelayMillis = 5;
        generator.begin(1_000);
        long[] windowOpened = new long[1];
        long[] completedBeforeTheStall = {0};
        var stalled = new AtomicBoolean();
        // Hold the thread inside its pass over the sockets, about to read a response, from 30 ms before the
        // window closes until 30 ms after. That response is read, and so complete, after the close.
        generator.interference(new RateGenerator.Interference() {
            @Override
            public void beforeDispatch(int thread, long nextSequence) {}

            @Override
            public void beforeRead(int thread) {
                if (windowOpened[0] != 0 && System.nanoTime() - windowOpened[0] > millis(270)
                        && stalled.compareAndSet(false, true)) {
                    sleep(60);
                }
            }

            @Override
            public void beforeOutcome(int thread, boolean inWindow) {
                if (inWindow && !stalled.get()) {
                    completedBeforeTheStall[0]++;
                }
            }
        });

        Result result = generator.window(millis(300), new WindowListener() {
            @Override
            public void opened(long edgeEpochMicros) {
                windowOpened[0] = System.nanoTime();
            }
        }, StopRule.NEVER);
        generator.end();

        assertThat(stalled).isTrue();
        assertThat(result.completed).isEqualTo(result.planned);
        assertThat(result.outstandingAtClose)
                .as("at the close, exactly the arrivals whose response had not been read: the pass that was "
                        + "held went on to read several, and none of those may be missing")
                .isEqualTo(result.planned - completedBeforeTheStall[0]);
    }

    @Test
    void aGeneratorThatStallsAndThenTimesItsRequestsOutIsInvalid() throws IOException {
        generator.timeoutNanos(millis(100));
        generator.sweepNanos(millis(1));
        generator.prepare(server.address(), 8, 1, POST, 200, false, BODY);
        // Nothing is answered from here on.
        server.stallFromRequest = server.requests.get() + 1;
        generator.begin(40);
        long[] windowOpened = new long[1];
        var stalled = new AtomicBoolean();
        // After the window has closed, hold the thread for 300 ms. When it wakes, every request of the window
        // is past its timeout: it sweeps them and the window is resolved in that same pass.
        generator.interference((thread, sequence) -> {
            if (windowOpened[0] != 0 && System.nanoTime() - windowOpened[0] > millis(110)
                    && stalled.compareAndSet(false, true)) {
                sleep(300);
            }
        });

        Result result = generator.window(millis(100), new WindowListener() {
            @Override
            public void opened(long edgeEpochMicros) {
                windowOpened[0] = System.nanoTime();
            }
        }, StopRule.NEVER);

        assertThat(stalled).isTrue();
        assertThat(result.timedOut).isEqualTo(result.planned);
        assertThat(result.conserved()).isTrue();
        assertThat(result.scheduleDelay.max()).as("every arrival of the window was sent on time")
                .isLessThan(millis(10));
        assertThat(result.loopGap.max()).as("the pass that stalled is on record though no pass followed it")
                .isGreaterThanOrEqualTo(millis(290));
        assertThat(result.stalls).as("and noted by itself, with when it began")
                .anyMatch(stall -> stall.nanos() >= millis(290)
                        && Math.abs(LoadGenerator.epochMicros() - stall.startEpochMicros()) < 5_000_000);
        assertThat(result.stallCount).isGreaterThanOrEqualTo(1);
        assertThat(result.gcCount).as("the generator's own collections in the window").isGreaterThanOrEqualTo(0);
        assertThat(result.receiveGap.count()).as("a request that timed out has a receive-side figure")
                .isEqualTo(result.planned);
        assertThat(result.receiveGap.max()).isGreaterThanOrEqualTo(millis(290));
        assertThat(RateRules.STANDARD.generatorProblems(result))
                .as("the timeouts follow a generator stall: not a valid server failure")
                .anyMatch(problem -> problem.startsWith("loop gap"))
                .anyMatch(problem -> problem.startsWith("receive gap"));
    }

    @Test
    void aCollectionOfTheGeneratorsJvmInOrAtTheEdgeOfAWindowIsCounted() throws IOException {
        generator.prepare(canned.address(), 4, 1, POST, 200, false, BODY);
        generator.begin(200);

        // One collection as the window opens, on the thread that reads the counters, and one inside it.
        Result result = generator.window(millis(200), new WindowListener() {
            @Override
            public void opened(long edgeEpochMicros) {
                System.gc();
                Thread.ofPlatform().daemon().start(() -> {
                    sleep(60);
                    System.gc();
                });
            }
        }, StopRule.NEVER);
        Result quiet = generator.window(millis(100), WindowListener.NONE, StopRule.NEVER);
        generator.end();

        assertThat(result.gcCount).isGreaterThanOrEqualTo(2);
        assertThat(result.gcMillis).isGreaterThanOrEqualTo(0);
        assertThat(quiet.gcCount).as("a window without a collection says so").isZero();
    }
}
