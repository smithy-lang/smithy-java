/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import software.amazon.smithy.java.benchmarks.server.loadgen.LoadGenerator.RunResult;

@Timeout(60)
class LoadGeneratorTest {

    private static final String OK = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok";
    private static final String CHUNKED = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nok\r\n0\r\n\r\n";
    private static final byte[] POST = StubHttpServer.bytes(
            "POST /service/S/operation/Op HTTP/1.1\r\nHost: localhost\r\nContent-Length: 4\r\n\r\nbody");
    private static final byte[] HEAD = StubHttpServer.bytes("HEAD /bucket/key HTTP/1.1\r\nHost: localhost\r\n\r\n");

    /** Length of the stub server's "ok" body. */
    private static final long BODY = 2;

    private StubHttpServer server;
    private LoadGenerator generator;

    @BeforeEach
    void start() throws IOException {
        server = new StubHttpServer(OK);
        generator = new LoadGenerator();
    }

    @AfterEach
    void stop() throws IOException {
        generator.close();
        server.close();
    }

    @Test
    void sendsExactlyTheRequestedNumberOfRequestsOnOneConnection() throws IOException {
        generator.prepare(server.address(), 1, POST, 200, false, BODY);
        long afterPrepare = server.requests.get();

        RunResult result = generator.run(1_000);

        assertThat(afterPrepare).isEqualTo(1);
        assertThat(result.completed()).isEqualTo(1_000);
        assertThat(server.requests.get() - afterPrepare).isEqualTo(1_000);
        assertThat(server.connections.get()).isEqualTo(1);
        assertThat(result.wallNanos()).isPositive();
    }

    @Test
    void spreadsARunOverEveryConnectionAndStopsAtTheBudget() throws IOException {
        generator.prepare(server.address(), 8, POST, 200, false, BODY);
        long afterPrepare = server.requests.get();

        RunResult first = generator.run(1_003);
        RunResult second = generator.run(5);

        assertThat(afterPrepare).isEqualTo(8);
        assertThat(server.connections.get()).isEqualTo(8);
        assertThat(first.completed()).isEqualTo(1_003);
        // Fewer requests than connections: the idle connections must not send anything.
        assertThat(second.completed()).isEqualTo(5);
        assertThat(server.requests.get() - afterPrepare).isEqualTo(1_008);
    }

    @Test
    void replaysTheRequestBytesUnchanged() throws IOException {
        server.recordRequests = true;
        generator.prepare(server.address(), 2, POST, 200, false, BODY);
        generator.run(10);

        assertThat(server.requestHeads).hasSize(12)
                .allMatch(head -> head.startsWith("POST /service/S/operation/Op HTTP/1.1\r\nHost: localhost\r\n"));
        assertThat(server.requestBodies).hasSize(12).containsOnly("body");
    }

    @Test
    void framesChunkedResponses() throws IOException {
        server.response = StubHttpServer.bytes(CHUNKED);
        generator.prepare(server.address(), 4, POST, 200, false, BODY);

        assertThat(generator.run(400).completed()).isEqualTo(400);
    }

    @Test
    void headResponsesHaveNoBody() throws IOException {
        server.response = StubHttpServer.bytes("HTTP/1.1 200 OK\r\nContent-Length: 12345\r\n\r\n");
        generator.prepare(server.address(), 2, HEAD, 200, true, 0);

        assertThat(generator.run(100).completed()).isEqualTo(100);
    }

    @Test
    void prepareFailsWhenTheFirstResponseHasTheWrongStatus() {
        server.response = StubHttpServer.bytes("HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\n\r\n");

        assertThatThrownBy(() -> generator.prepare(server.address(), 2, POST, 200, false, BODY))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("status 500");
    }

    @Test
    void aWrongStatusDuringARunFailsItAndRequiresPrepare() throws IOException {
        generator.prepare(server.address(), 4, POST, 200, false, BODY);
        server.failFromRequest = server.requests.get() + 50;

        assertThatThrownBy(() -> generator.run(100_000))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Got status 500");
        assertThat(server.requests.get()).isLessThan(10_000);
        assertThatThrownBy(() -> generator.run(10)).isInstanceOf(IllegalStateException.class);

        server.failFromRequest = 0;
        generator.prepare(server.address(), 4, POST, 200, false, BODY);
        assertThat(generator.run(100).completed()).isEqualTo(100);
    }

    @Test
    void aServerThatStopsAnsweringFailsTheRunInsteadOfHangingIt() throws IOException {
        generator.stallNanos(TimeUnit.MILLISECONDS.toNanos(300));
        generator.prepare(server.address(), 2, POST, 200, false, BODY);
        server.stallFromRequest = server.requests.get() + 10;

        assertThatThrownBy(() -> generator.run(1_000))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("No request completed");
        assertThatThrownBy(() -> generator.run(10)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aFailureOnOneConnectionUnblocksAPeerThatIsAlreadyBlocked() throws IOException {
        generator.prepare(server.address(), 2, POST, 200, false, BODY);
        // The next request is never answered. The one after it, on the other connection, gets a 500, but only
        // once the first is known to be stalled: the peer is blocked in its read before the failure happens.
        long next = server.requests.get() + 1;
        server.stallRequest = next;
        server.failFromRequest = next + 1;
        server.failWaitsForAStall = true;
        long start = System.nanoTime();

        assertThatThrownBy(() -> generator.run(1_000))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Got status 500");

        assertThat(server.stalled.get()).isEqualTo(1);
        server.close();
        assertThat(server.liveServingThreads()).isZero();
        // Well inside the 30 s read timeout and the 60 s stall period: the peer was closed, not waited for.
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start)).isLessThan(10);
    }

    @Test
    void aServerThatStopsReadingFailsTheRunEvenThoughWritesHaveNoTimeout() throws IOException {
        // Far larger than the socket buffers, so the write itself blocks once the server stops reading.
        byte[] head = StubHttpServer.bytes("POST /big HTTP/1.1\r\nHost: localhost\r\nContent-Length: 33554432\r\n\r\n");
        byte[] large = Arrays.copyOf(head, head.length + 33_554_432);
        generator.stallNanos(TimeUnit.MILLISECONDS.toNanos(300));
        generator.prepare(server.address(), 2, large, 200, false, BODY);
        server.stopReading = true;

        assertThatThrownBy(() -> generator.run(100))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("No request completed");

        assertThat(server.stalled.get()).isEqualTo(2);
        // The stub's stalled threads end when it is closed, not when the test JVM exits.
        server.close();
        assertThat(server.liveServingThreads()).isZero();
    }

    @Test
    void aRunInterruptedMidFlightDoesNotDisturbTheNextPreparation() throws Exception {
        generator.prepare(server.address(), 2, POST, 200, false, BODY);
        server.stallFromRequest = server.requests.get() + 1;
        var outcome = new CompletableFuture<Throwable>();
        var runner = new Thread(() -> {
            try {
                generator.run(1_000);
                outcome.complete(null);
            } catch (Throwable t) {
                outcome.complete(t);
            }
        });
        runner.start();
        awaitStalled(2);

        runner.interrupt();

        assertThat(outcome.get(10, TimeUnit.SECONDS))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Interrupted");
        runner.join(10_000);
        // The interrupted run's workers may still be unwinding. Whatever they close must be their own
        // connections, not the ones prepared now.
        server.stallFromRequest = 0;
        for (int round = 0; round < 20; round++) {
            generator.prepare(server.address(), 2, POST, 200, false, BODY);
            assertThat(generator.run(200).completed()).isEqualTo(200);
        }
    }

    @Test
    void repeatedPreparationKeepsRequestAccountingExact() throws Exception {
        // Each round must replace the workers and connections without losing or adding requests.
        // This test does not reproduce retirement while a worker chooses its run.
        // Direct run assignment prevents that race.
        for (int round = 0; round < 200; round++) {
            generator.prepare(server.address(), 4, POST, 200, false, BODY);
            long before = server.requests.get();

            assertThat(generator.run(40).completed()).isEqualTo(40);

            assertThat(server.requests.get() - before).isEqualTo(40);
        }
    }

    private void awaitStalled(int connections) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (server.stalled.get() < connections) {
            assertThat(System.nanoTime()).as("connections stalled in time").isLessThan(deadline);
            Thread.sleep(5);
        }
    }

    private static Map.Entry<Process, InetSocketAddress> startChild() throws IOException {
        Process child = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                LoadGenerator.class.getName(),
                LoadGenerator.EXIT_ON_STDIN_CLOSE).redirectErrorStream(true).start();
        var output = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8));
        String line;
        while ((line = output.readLine()) != null && !line.startsWith(LoadGenerator.READY)) {}
        if (line == null) {
            child.destroyForcibly();
            throw new IOException("The child exited before it was ready");
        }
        String[] hostAndPort = line.substring(LoadGenerator.READY.length()).strip().split(":");
        return Map.entry(child, new InetSocketAddress(hostAndPort[0], Integer.parseInt(hostAndPort[1])));
    }

    @Test
    void childExitsWhenItsStandardInputClosesWhileIdle() throws Exception {
        Process child = startChild().getKey();
        try {
            // What happens to the pipe when the harness that launched it dies.
            child.getOutputStream().close();

            assertThat(child.waitFor(10, TimeUnit.SECONDS)).as("the child exited").isTrue();
        } finally {
            child.destroyForcibly();
        }
    }

    @Test
    void childExitsWhenItsStandardInputClosesDuringARun() throws Exception {
        var started = startChild();
        Process child = started.getKey();
        try (var client = LoadGeneratorClient.connect(started.getValue())) {
            client.prepare(server.address(), 2, POST, 200, false, BODY);
            server.stallFromRequest = server.requests.get() + 1;
            CompletableFuture<Void> run = CompletableFuture.runAsync(() -> {
                try {
                    client.run(1_000);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            // Both workers are blocked reading responses that will never come, and RUN has not returned.
            awaitStalled(2);

            child.getOutputStream().close();

            assertThat(child.waitFor(10, TimeUnit.SECONDS)).as("the child exited mid-run").isTrue();
            assertThatThrownBy(() -> run.get(10, TimeUnit.SECONDS)).hasRootCauseInstanceOf(IOException.class);
        } finally {
            child.destroyForcibly();
        }
    }

    @Test
    void aBodyOfTheRightLengthWithOtherBytesPassesPrepareAndRuns() throws IOException {
        // A protocol may put a per-request value in the body: same length, different bytes on every response.
        server.response = StubHttpServer.bytes("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nko");

        generator.prepare(server.address(), 2, POST, 200, false, BODY);

        assertThat(generator.run(20).completed()).isEqualTo(20);
    }

    @Test
    void prepareFailsWhenAConnectionReturnsABodyOfAnotherLength() {
        server.response = StubHttpServer.bytes("HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nok!");

        assertThatThrownBy(() -> generator.prepare(server.address(), 2, POST, 200, false, BODY))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("got a response body of 3 bytes, expected 2");
        assertThatThrownBy(() -> generator.prepare(server.address(), 2, POST, 200, false, -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aServerThatStartsReturningEmptyBodiesFailsTheRun() throws IOException {
        generator.prepare(server.address(), 4, POST, 200, false, BODY);
        // Right status, well framed, no content: less work for the server, so it must not be counted.
        server.response = StubHttpServer.bytes("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n");

        assertThatThrownBy(() -> generator.run(10_000))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("response body of 0 bytes, expected 2");
    }

    @Test
    void aServerThatStartsReturningAnotherBodyFailsTheRun() throws IOException {
        generator.prepare(server.address(), 4, POST, 200, false, BODY);
        server.response = StubHttpServer.bytes(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n2\r\nde\r\n0\r\n\r\n");

        assertThatThrownBy(() -> generator.run(10_000))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("response body of 5 bytes, expected 2");
    }

    @Test
    void aServerThatStopsSendingAHeaderFailsTheRun() throws IOException {
        server.response = StubHttpServer.bytes("HTTP/1.1 200 OK\r\nETag: abc\r\nContent-Length: 2\r\n\r\nok");
        generator.prepare(server.address(), 4, POST, 200, false, BODY);
        // Same status and body. The header-bound part of the output is gone.
        server.response = StubHttpServer.bytes(OK);

        assertThatThrownBy(() -> generator.run(10_000))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Got 1 response headers, expected 2");
    }

    @Test
    void aHeadResponseThatLosesItsHeadersFailsTheRun() throws IOException {
        server.response = StubHttpServer.bytes("HTTP/1.1 200 OK\r\nETag: abc\r\nContent-Length: 10\r\n\r\n");
        generator.prepare(server.address(), 2, HEAD, 200, true, 0);
        server.response = StubHttpServer.bytes("HTTP/1.1 200 OK\r\n\r\n");

        assertThatThrownBy(() -> generator.run(1_000))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Got 0 response headers, expected 2");
    }

    @Test
    void aServerThatAnswersARequestTwiceFailsTheRun() throws IOException {
        generator.prepare(server.address(), 1, POST, 200, false, BODY);
        // Every later response on that connection would answer the request before it.
        server.answerTwiceRequest = server.requests.get() + 1;

        assertThatThrownBy(() -> generator.run(10_000))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("belong to no request");
        assertThat(server.requests.get()).isLessThan(100);
    }

    @Test
    void aServerThatClosesConnectionsFailsTheRun() throws IOException {
        generator.prepare(server.address(), 1, POST, 200, false, BODY);
        server.response = StubHttpServer.bytes("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");

        assertThatThrownBy(() -> generator.run(10))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("keep-alive");
    }

    @Test
    void prepareReplacesEarlierConnections() throws IOException {
        generator.prepare(server.address(), 3, POST, 200, false, BODY);
        generator.prepare(server.address(), 2, POST, 200, false, BODY);

        assertThat(generator.run(20).completed()).isEqualTo(20);
        assertThat(server.connections.get()).isEqualTo(5);
        assertThat(server.requests.get()).isEqualTo(25);
    }

    @Test
    void rejectsInvalidArguments() {
        assertThatThrownBy(() -> generator.run(10)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> generator.prepare(server.address(), 0, POST, 200, false, BODY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> generator.prepare(server.address(), 1, new byte[0], 200, false, BODY))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void controlChannelPreparesRunsAndReportsErrors() throws Exception {
        try (var listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> serving = CompletableFuture.runAsync(() -> {
                try (Socket control = listener.accept()) {
                    generator.serve(control.getInputStream(), control.getOutputStream());
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            var address = new InetSocketAddress("127.0.0.1", listener.getLocalPort());
            try (var client = LoadGeneratorClient.connect(address)) {
                assertThatThrownBy(() -> client.run(10))
                        .isInstanceOf(IOException.class)
                        .hasMessageContaining("prepare before run");

                client.prepare(server.address(), 4, POST, 200, false, BODY);
                RunResult result = client.run(500);
                assertThat(result.completed()).isEqualTo(500);
                assertThat(result.wallNanos()).isPositive();
                assertThat(server.requests.get()).isEqualTo(504);

                assertThatThrownBy(() -> client.prepare(server.address(), 4, POST, 201, false, BODY))
                        .isInstanceOf(IOException.class)
                        .hasMessageContaining("got status 200, expected 201");

                client.prepare(server.address(), 1, POST, 200, false, BODY);
                assertThat(client.run(7).completed()).isEqualTo(7);
            }
            serving.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void controlChannelEndsWhenTheHarnessDisconnects() throws Exception {
        try (var listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> serving = CompletableFuture.runAsync(() -> {
                try (Socket control = listener.accept()) {
                    generator.serve(control.getInputStream(), control.getOutputStream());
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            // Connect and drop the connection without a QUIT, as a harness that died would.
            new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort()).close();

            serving.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void aWindowIsExactlyAsLongAsAskedAndCountsOnlyWhatCompletedInIt() throws IOException {
        generator.prepare(server.address(), 4, POST, 200, false, BODY);
        long afterPrepare = server.requests.get();
        long window = TimeUnit.MILLISECONDS.toNanos(300);

        long start = System.nanoTime();
        RunResult result = generator.runFor(window);
        long elapsed = System.nanoTime() - start;

        assertThat(result.wallNanos()).as("the wall time is the window, not the time until workers stopped")
                .isEqualTo(window);
        assertThat(elapsed).isGreaterThanOrEqualTo(window);
        assertThat(result.completed()).isPositive();
        long sent = server.requests.get() - afterPrepare;
        // Each connection may have had one request in flight when the window closed. Those were answered and
        // read, so the connections stay usable, but they are not counted.
        assertThat(sent - result.completed()).isBetween(0L, 4L);
        assertThat(result.latency().count()).as("one latency per counted request").isEqualTo(result.completed());
        assertThat(result.requestsPerSecond()).isEqualTo(result.completed() * 1e9 / window);
        assertThat(generator.run(8).completed()).isEqualTo(8);
    }

    @Test
    void aRequestInFlightWhenTheWindowClosesIsReadButNotCounted() throws IOException {
        server.answerDelayMillis = 50;
        generator.prepare(server.address(), 2, POST, 200, false, BODY);
        long afterPrepare = server.requests.get();

        // Each connection completes a request at about 50 and 100 ms and has a third in flight at 120 ms.
        RunResult result = generator.runFor(TimeUnit.MILLISECONDS.toNanos(120));

        assertThat(result.completed()).as("two connections, two completions each within the window").isEqualTo(4);
        assertThat(result.latency().count()).isEqualTo(4);
        assertThat(result.wallNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(120));
        assertThat(server.requests.get() - afterPrepare).as("the two in flight were sent and answered").isEqualTo(6);
        assertThat(result.latency().max()).as("no latency is recorded for the uncounted requests")
                .isLessThan(TimeUnit.MILLISECONDS.toNanos(120));
        // The uncounted responses were read to the end: the next run starts clean.
        server.answerDelayMillis = 0;
        assertThat(generator.run(10).completed()).isEqualTo(10);
    }

    @Test
    void latencyRunsFromJustBeforeTheWriteToTheResponse() throws IOException {
        server.answerDelayMillis = 20;
        generator.prepare(server.address(), 3, POST, 200, false, BODY);

        RunResult result = generator.run(30);

        assertThat(result.latency().count()).isEqualTo(30);
        long p50 = result.latency().valueAtPercentile(50);
        assertThat(p50).isBetween(TimeUnit.MILLISECONDS.toNanos(20), TimeUnit.MILLISECONDS.toNanos(40));
        assertThat(result.latency().max()).isGreaterThanOrEqualTo(p50);
        // Closed loop: three connections each waiting 20 ms per request complete about 150 requests a second.
        assertThat(result.requestsPerSecond()).isBetween(75.0, 150.0);
    }

    @Test
    void theTimestampsOfARequestBracketOnlyItsWriteAndRead() throws Exception {
        server.answerDelayMillis = 30;
        try (var connection = ReplayConnection.open(server.address())) {
            connection.replay(POST, false);
            long firstResponse = connection.lastResponseNanos();
            // Time passes between two requests on one connection, as it does while a worker records a latency,
            // checks the deadline or is descheduled. It belongs to neither request.
            Thread.sleep(200);
            connection.replay(POST, false);

            long latency = connection.lastResponseNanos() - connection.lastWriteNanos();
            assertThat(latency).isBetween(TimeUnit.MILLISECONDS.toNanos(30), TimeUnit.MILLISECONDS.toNanos(150));
            assertThat(connection.lastWriteNanos() - firstResponse)
                    .isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(200));
        }
    }

    @Test
    void theListenerIsToldWhenTheWindowOpensAndWhenItsTimeIsUpBeforeResultsAreGathered() throws IOException {
        server.answerDelayMillis = 40;
        generator.prepare(server.address(), 2, POST, 200, false, BODY);
        long window = TimeUnit.MILLISECONDS.toNanos(100);
        long[] opened = new long[1];
        long[] closed = new long[1];
        long[] sentAtClose = new long[1];
        long afterPrepare = server.requests.get();

        RunResult result = generator.runFor(window, new LoadGenerator.WindowListener() {
            @Override
            public void opened(long edge) {
                opened[0] = System.nanoTime();
            }

            @Override
            public void closed(long edge) {
                closed[0] = System.nanoTime();
                sentAtClose[0] = server.requests.get() - afterPrepare;
            }
        });
        long returned = System.nanoTime();

        assertThat(closed[0] - opened[0]).as("the two signals are one window apart")
                .isBetween(window, window + TimeUnit.MILLISECONDS.toNanos(20));
        // The requests in flight took until about 120 ms to finish; the close signal did not wait for them.
        assertThat(returned - closed[0]).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(10));
        assertThat(result.completed()).isEqualTo(4);
        assertThat(sentAtClose[0]).isEqualTo(6);
    }

    @Test
    void connectionsStartTogetherWhenTheWindowOpens() throws IOException {
        server.answerDelayMillis = 300;
        generator.prepare(server.address(), 16, POST, 200, false, BODY);

        // Every connection's first response comes 300 ms after it starts and its second after 600 ms. A
        // connection that started with the window completes exactly one request in 500 ms, with 200 ms to
        // spare either way, so a slow machine does not change the count; one that started late completes none.
        RunResult result = generator.runFor(TimeUnit.MILLISECONDS.toNanos(500));

        assertThat(result.completed()).as("16 connections, one completion each").isEqualTo(16);
    }

    @Test
    void eachRunReportsOnlyItsOwnLatencies() throws IOException {
        generator.prepare(server.address(), 2, POST, 200, false, BODY);

        assertThat(generator.run(50).latency().count()).isEqualTo(50);
        assertThat(generator.run(7).latency().count()).isEqualTo(7);
    }

    @Test
    void aFailureDuringATimedRunFailsItPromptly() throws IOException {
        generator.prepare(server.address(), 4, POST, 200, false, BODY);
        server.failFromRequest = server.requests.get() + 20;

        long start = System.nanoTime();
        assertThatThrownBy(() -> generator.runFor(TimeUnit.SECONDS.toNanos(30)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Got status 500");
        assertThat(System.nanoTime() - start).isLessThan(TimeUnit.SECONDS.toNanos(10));
        assertThatThrownBy(() -> generator.runFor(1_000_000)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsANonPositiveRunTime() throws IOException {
        generator.prepare(server.address(), 1, POST, 200, false, BODY);

        assertThatThrownBy(() -> generator.runFor(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theControlChannelCarriesTimedRunsAndLatencies() throws Exception {
        try (var client = LoadGeneratorClient.launch(LoadGeneratorClient.DEFAULT_JVM_FLAGS, List.of())) {
            server.answerDelayMillis = 5;
            client.prepare(server.address(), 2, POST, 200, false, BODY);
            long afterPrepare = server.requests.get();

            RunResult timed = client.runFor(TimeUnit.MILLISECONDS.toNanos(200));
            RunResult counted = client.run(10);

            assertThat(timed.completed()).isPositive();
            assertThat(timed.wallNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(200));
            assertThat(timed.latency().count()).isEqualTo(timed.completed());
            assertThat(timed.latency().valueAtPercentile(50)).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(5));
            assertThat(timed.latency().max()).isGreaterThanOrEqualTo(timed.latency().valueAtPercentile(99));
            assertThat(counted.completed()).isEqualTo(10);
            assertThat(counted.latency().count()).isEqualTo(10);
            assertThat(server.requests.get() - afterPrepare - timed.completed() - 10).isBetween(0L, 2L);
        }
    }

    @Test
    void theWindowIsSignalledEvenWhenEveryConnectionHasStoppedByTheTimeTheControllerWakes() throws IOException {
        // No delay: at the deadline every connection finishes its last request within microseconds.
        generator.prepare(server.address(), 2, POST, 200, false, BODY);
        for (int attempt = 0; attempt < 20; attempt++) {
            int[] closed = new int[1];
            generator.runFor(TimeUnit.MILLISECONDS.toNanos(5), new LoadGenerator.WindowListener() {
                @Override
                public void closed(long edge) {
                    closed[0]++;
                }
            });
            assertThat(closed[0]).as("attempt %d", attempt).isEqualTo(1);
        }
    }

    @Test
    void theControlChannelSignalsTheWindowToTheHarness() throws Exception {
        try (var client = LoadGeneratorClient.launch(LoadGeneratorClient.DEFAULT_JVM_FLAGS, List.of())) {
            client.prepare(server.address(), 2, POST, 200, false, BODY);
            long window = TimeUnit.MILLISECONDS.toNanos(300);
            List<String> events = new ArrayList<>();
            long[] times = new long[2];

            RunResult result = client.runFor(window, new LoadGenerator.WindowListener() {
                @Override
                public void opened(long edge) {
                    times[0] = System.nanoTime();
                    events.add("opened");
                }

                @Override
                public void closed(long edge) {
                    times[1] = System.nanoTime();
                    events.add("closed");
                }
            });

            assertThat(events).containsExactly("opened", "closed");
            // What the harness sees is the generator's window, shifted by the delivery of two small messages.
            assertThat(times[1] - times[0]).isBetween(window - TimeUnit.MILLISECONDS.toNanos(10),
                    window + TimeUnit.MILLISECONDS.toNanos(10));
            assertThat(result.wallNanos()).isEqualTo(window);
            // A failing run reports its error instead of the remaining signals, and the channel stays usable.
            server.failFromRequest = server.requests.get() + 5;
            assertThatThrownBy(() -> client.runFor(TimeUnit.SECONDS.toNanos(20), new LoadGenerator.WindowListener() {}))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("Got status 500");
            server.failFromRequest = 0;
            client.prepare(server.address(), 1, POST, 200, false, BODY);
            assertThat(client.run(3).completed()).isEqualTo(3);
        }
    }

    @Test
    void childProcessServesTheControlChannel() throws Exception {
        try (var client = LoadGeneratorClient.launch(LoadGeneratorClient.DEFAULT_JVM_FLAGS)) {
            client.prepare(server.address(), 2, POST, 200, false, BODY);

            RunResult result = client.run(200);

            assertThat(result.completed()).isEqualTo(200);
            assertThat(server.requests.get()).isEqualTo(202);
            assertThat(result.cpuNanos()).isNotNegative();
        }
    }
}
