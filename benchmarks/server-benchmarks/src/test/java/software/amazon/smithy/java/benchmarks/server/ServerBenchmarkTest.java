/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.assertj.core.data.Percentage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.smithy.java.benchmarks.server.ServerBenchmarkOptions.Window;
import software.amazon.smithy.java.benchmarks.server.loadgen.LatencyHistogram;
import software.amazon.smithy.java.benchmarks.server.loadgen.LoadGenerator;
import software.amazon.smithy.java.benchmarks.server.loadgen.LoadGeneratorClient;
import software.amazon.smithy.java.benchmarks.server.loadgen.Pinning;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.node.ObjectNode;
import software.amazon.smithy.model.shapes.OperationShape;
import software.amazon.smithy.model.shapes.ShapeId;

@Timeout(120)
class ServerBenchmarkTest {

    private static final CurrentCase CURRENT = new CurrentCase();
    private static ServerTarget target;
    private static InetSocketAddress address;
    private static CaseClient cborClient;
    private static CaseClient restClient;

    @BeforeAll
    static void start() throws Exception {
        target = ServerTarget.create("current-netty");
        address = target.start(ServerDataPlaneService.create(CURRENT));
        cborClient = new CaseClient(ServerProtocol.RPC_V2_CBOR, address);
        restClient = new CaseClient(ServerProtocol.REST_JSON_1, address);
    }

    @AfterAll
    static void stop() throws Exception {
        cborClient.close();
        restClient.close();
        target.close();
    }

    @Test
    void everyCaseTheTargetSupportsPassesItsCheckedCall() {
        Map<String, String> knownFailures = target.knownFailures();
        int checked = 0;
        for (String id : ServerCases.canonicalIds()) {
            if (knownFailures.containsKey(id)) {
                continue;
            }
            CaseClient client =
                    ServerProtocol.forBenchmarkId(id) == ServerProtocol.RPC_V2_CBOR ? cborClient : restClient;
            ServerCase benchmarkCase = ServerCases.build(id, client);

            var call = ServerBenchmark.checkedCall(benchmarkCase, client, CURRENT);

            assertThat(call.response().status()).as(id).isBetween(200, 299);
            assertThat(new String(call.requestBytes(), StandardCharsets.ISO_8859_1)).as(id).contains(" HTTP/1.1\r\n");
            checked++;
        }
        assertThat(checked).isEqualTo(29 - knownFailures.size());
        assertThat(knownFailures).as("current-netty runs every canonical case").isEmpty();
    }

    @Test
    void theCurrentServerHasNoKnownFailures() {
        assertThat(target.knownFailures()).isEmpty();
    }

    @Test
    void requestCaseSendsTheFixtureAndResponseCaseReturnsIt() {
        ServerCase request = ServerCases.build("rpcv2Cbor_PutItemRequest_ShallowMap_L", cborClient);
        ServerCase response = ServerCases.build("rpcv2Cbor_GetItemOutput_L", cborClient);

        var requestCall = ServerBenchmark.checkedCall(request, cborClient, CURRENT);
        var responseCall = ServerBenchmark.checkedCall(response, cborClient, CURRENT);

        assertThat(request.source()).isEqualTo(ServerCase.Source.REQUEST);
        assertThat(response.source()).isEqualTo(ServerCase.Source.RESPONSE);
        assertThat(requestCall.requestBytes().length).isGreaterThan(10 * requestCall.response().body().length);
        assertThat(responseCall.response().body().length).isGreaterThan(10 * requestCall.response().body().length);
        assertThat(request.fingerprint()).hasSize(64).isNotEqualTo(response.fingerprint());
    }

    @Test
    void firstDifferenceNamesTheMemberThatDiffers() {
        ServerCase small = ServerCases.build("rpcv2Cbor_GetItemOutput_S", cborClient);
        ServerCase large = ServerCases.build("rpcv2Cbor_GetItemOutput_L", cborClient);
        ServerCase streamS = ServerCases.build("restJson1_GetObject_S", restClient);
        ServerCase streamM = ServerCases.build("restJson1_GetObject_M", restClient);

        assertThat(ServerCases.firstDifference(small.output(), small.output())).isNull();
        assertThat(ServerCases.firstDifference(small.output(), large.output())).startsWith("Item (expected ");
        assertThat(ServerCases.firstDifference(small.output(), null)).contains("missing");
        assertThat(ServerCases.firstDifference(streamS.output(), streamS.output())).isNull();
        assertThat(ServerCases.firstDifference(streamS.output(), streamS.output())).isNull();
        assertThat(ServerCases.firstDifference(streamS.output(), streamM.output())).isNotNull();
    }

    @Test
    void measuresAFixedWindowThroughTheLoadGenerator() throws Exception {
        ServerCase benchmarkCase = ServerCases.build("rpcv2Cbor_PutItemRequest_ShallowMap_S", cborClient);
        var call = ServerBenchmark.checkedCall(benchmarkCase, cborClient, CURRENT);
        try (var generator = LoadGeneratorClient.launch(LoadGeneratorClient.DEFAULT_JVM_FLAGS)) {
            generator.prepare(address,
                    4,
                    call.requestBytes(),
                    call.response().status(),
                    call.headRequest(),
                    call.response().body().length);

            var sample = ServerBenchmark.measure(generator, new Window(1, 2, 1, 1, 1, 2), benchmarkCase, 4, call);

            assertThat(sample.requests()).isPositive();
            assertThat(sample.latency().count()).as("one latency per request").isEqualTo(sample.requests());
            assertThat(sample.windowNanos()).as("the window is exactly what was asked for").isEqualTo(1_000_000_000L);
            // The server's CPU was read over the same second, give or take the delivery of two loopback messages.
            assertThat(sample.serverObservedNanos()).isBetween(990_000_000L, 1_010_000_000L);
            assertThat(sample.requestsPerSecond()).isEqualTo((double) sample.requests());
            assertThat(sample.serverCpuNanos()).isPositive();
            assertThat(sample.generatorCpuNanos()).isPositive();
            assertThat(sample.warmupSeconds()).isBetween(1.0, 3.0);
            assertThat(sample.latency().valueAtPercentile(50)).isPositive()
                    .isLessThanOrEqualTo(sample.latency().valueAtPercentile(99));
            assertThat(sample.latency().valueAtPercentile(99)).isLessThanOrEqualTo(sample.latency().max());
            // Four connections in a closed loop: mean latency times the rate is the number of connections.
            double inFlight = sample.latency().mean() / 1e9 * sample.requestsPerSecond();
            assertThat(inFlight).isBetween(3.5, 4.01);
        }
    }

    @Test
    void aReaderThatIsToldLateKnowsHowLateItWas() throws Exception {
        ServerCase benchmarkCase = ServerCases.build("rpcv2Cbor_PutItemRequest_ShallowMap_S", cborClient);
        var call = ServerBenchmark.checkedCall(benchmarkCase, cborClient, CURRENT);
        try (var generator = new LoadGenerator()) {
            generator.prepare(address,
                    2,
                    call.requestBytes(),
                    call.response().status(),
                    call.headRequest(),
                    call.response().body().length);
            long window = 200_000_000L;
            var prompt = new ServerBenchmark.WindowClock();
            var delayed = new ServerBenchmark.WindowClock();

            generator.runFor(window, prompt);
            // A reader that learns of each edge 30 ms after it happened, as a slow control channel would make it.
            generator.runFor(window, new LoadGenerator.WindowListener() {
                @Override
                public void opened(long edgeEpochMicros) throws IOException {
                    sleep(30);
                    delayed.opened(edgeEpochMicros);
                }

                @Override
                public void closed(long edgeEpochMicros) throws IOException {
                    sleep(30);
                    delayed.closed(edgeEpochMicros);
                }
            });

            assertThat(prompt.openDelayMicros()).isBetween(0L, 5_000L);
            assertThat(prompt.closeDelayMicros()).isBetween(0L, 5_000L);
            assertThat(delayed.openDelayMicros()).isBetween(30_000L, 60_000L);
            assertThat(delayed.closeDelayMicros()).isBetween(30_000L, 60_000L);
            // Both readings were equally late, so the interval between them still looks like the window.
            assertThat(delayed.observedNanos()).isBetween(window - 10_000_000L, window + 10_000_000L);
            assertThat(sampleWith(benchmarkCase, window, prompt).lateReading()).isFalse();
            assertThat(sampleWith(benchmarkCase, window, delayed).lateReading())
                    .as("30 ms is more than 1%% of a 200 ms window")
                    .isTrue();
        }
    }

    @Test
    void aWarmupSliceReadLateAtEitherEdgeDoesNotCountAsQuiet() throws IOException {
        long slice = 1_000_000_000L;
        long now = LoadGenerator.epochMicros();
        // No compilation happens between two readings taken back to back, so only lateness can differ.
        var prompt = new ServerBenchmark.WindowClock();
        prompt.opened(now);
        prompt.closed(LoadGenerator.epochMicros());
        var lateOpen = new ServerBenchmark.WindowClock();
        lateOpen.opened(now - 10_001);
        lateOpen.closed(LoadGenerator.epochMicros());
        var lateClose = new ServerBenchmark.WindowClock();
        lateClose.opened(LoadGenerator.epochMicros());
        lateClose.closed(LoadGenerator.epochMicros() - 10_001);
        var almostLate = new ServerBenchmark.WindowClock();
        almostLate.opened(LoadGenerator.epochMicros() - 5_000);
        almostLate.closed(LoadGenerator.epochMicros() - 5_000);

        assertThat(ServerBenchmark.quietSlice(prompt, slice)).isTrue();
        assertThat(ServerBenchmark.quietSlice(almostLate, slice)).as("5 ms is within 1%% of a one-second slice")
                .isTrue();
        assertThat(ServerBenchmark.quietSlice(lateOpen, slice)).isFalse();
        assertThat(ServerBenchmark.quietSlice(lateClose, slice)).isFalse();
        assertThat(lateOpen.jitMillis()).as("it is the lateness, not compilation, that disqualifies it").isLessThan(20);
    }

    private static void sleep(long millis) throws IOException {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }

    private static ServerRunReport.Sample sampleWith(
            ServerCase benchmarkCase,
            long window,
            ServerBenchmark.WindowClock clock
    )
            throws IOException {
        return new ServerRunReport.Sample(benchmarkCase,
                2,
                1,
                1,
                200,
                1,
                window,
                new LatencyHistogram(),
                clock.observedNanos(),
                clock.cpuNanos(),
                0,
                clock.openDelayMicros(),
                clock.closeDelayMicros(),
                clock.jitMillis(),
                clock.gcCount(),
                clock.gcMillis(),
                0,
                false);
    }

    @Test
    void serializesARequestInOriginFormWithHostFirstAndHeadersAsGiven() {
        var request = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("http://127.0.0.1:8123/service/S/operation/Op?a=b"))
                .setHeaders(HttpHeaders.of(Map.of("content-length", List.of("3"), "smithy-protocol", List.of("x"))))
                .setBody(DataStream.ofBytes(new byte[] {1, 2, 3}));

        String wire = new String(CaseClient.toHttp1Bytes(request), StandardCharsets.ISO_8859_1);

        assertThat(wire).startsWith("POST /service/S/operation/Op?a=b HTTP/1.1\r\nHost: 127.0.0.1:8123\r\n");
        assertThat(wire).contains("\r\ncontent-length: 3\r\n").contains("\r\nsmithy-protocol: x\r\n");
        assertThat(wire).endsWith("\r\n\r\n\u0001\u0002\u0003");
    }

    @Test
    void refusesARequestWhoseBodyDoesNotMatchItsContentLength() {
        var request = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("http://127.0.0.1:8123/"))
                .setHeaders(HttpHeaders.of(Map.of("content-length", List.of("9"))))
                .setBody(DataStream.ofBytes(new byte[] {1, 2, 3}));

        assertThatThrownBy(() -> CaseClient.toHttp1Bytes(request)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void checksFramingOfARequestWithoutABodyToo() {
        var declaresALength = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("http://127.0.0.1:8123/"))
                .setHeaders(HttpHeaders.of(Map.of("content-length", List.of("9"))));
        var chunked = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("http://127.0.0.1:8123/"))
                .setHeaders(HttpHeaders.of(Map.of("transfer-encoding", List.of("chunked"))));
        var empty = HttpRequest.create().setMethod("GET").setUri(SmithyUri.of("http://127.0.0.1:8123/x"));
        var emptyWithZero = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("http://127.0.0.1:8123/x"))
                .setHeaders(HttpHeaders.of(Map.of("content-length", List.of("0"))));

        // Either would leave the server waiting for body bytes that never come.
        assertThatThrownBy(() -> CaseClient.toHttp1Bytes(declaresALength))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Content-Length 9");
        assertThatThrownBy(() -> CaseClient.toHttp1Bytes(chunked))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Transfer-Encoding");
        assertThat(new String(CaseClient.toHttp1Bytes(empty), StandardCharsets.ISO_8859_1))
                .isEqualTo("GET /x HTTP/1.1\r\nHost: 127.0.0.1:8123\r\n\r\n");
        assertThat(new String(CaseClient.toHttp1Bytes(emptyWithZero), StandardCharsets.ISO_8859_1))
                .endsWith("content-length: 0\r\n\r\n");
    }

    @Test
    void fingerprintCoversStatusHeadersBindingAndEveryPart() {
        var getObject = ServerCases.model()
                .expectShape(ShapeId.from("com.amazonaws.sdk.benchmark#GetObject"), OperationShape.class);
        var putObject = ServerCases.model()
                .expectShape(ShapeId.from("com.amazonaws.sdk.benchmark#PutObject"), OperationShape.class);
        byte[] body = {1, 2, 3};
        String base = ServerCases.fingerprint(getObject, ServerCase.Source.RESPONSE, b("200"), b("etag: a"), body);

        assertThat(base).hasSize(64)
                .isEqualTo(
                        ServerCases.fingerprint(getObject, ServerCase.Source.RESPONSE, b("200"), b("etag: a"), body));
        assertThat(ServerCases.fingerprint(getObject, ServerCase.Source.RESPONSE, b("206"), b("etag: a"), body))
                .isNotEqualTo(base);
        assertThat(ServerCases.fingerprint(getObject, ServerCase.Source.RESPONSE, b("200"), b("etag: b"), body))
                .isNotEqualTo(base);
        assertThat(ServerCases.fingerprint(putObject, ServerCase.Source.RESPONSE, b("200"), b("etag: a"), body))
                .isNotEqualTo(base);
        assertThat(ServerCases.fingerprint(getObject, ServerCase.Source.REQUEST, b("200"), b("etag: a"), body))
                .isNotEqualTo(base);
        // Parts are length-prefixed, so moving a byte between neighbours changes the hash.
        assertThat(ServerCases.fingerprint(getObject, ServerCase.Source.RESPONSE, b("ab"), b("c")))
                .isNotEqualTo(ServerCases.fingerprint(getObject, ServerCase.Source.RESPONSE, b("a"), b("bc")));
    }

    @Test
    void realCasesWithTheSameOperationHaveDifferentFingerprints() {
        ServerCase small = ServerCases.build("rpcv2Cbor_GetItemOutput_S", cborClient);
        ServerCase large = ServerCases.build("rpcv2Cbor_GetItemOutput_L", cborClient);

        assertThat(small.fingerprint()).isNotEqualTo(large.fingerprint());
        assertThat(small.fixtureBodyBytes()).isPositive().isLessThan(large.fixtureBodyBytes());
        assertThat(ServerCases.build("rpcv2Cbor_PutItemRequest_ShallowMap_S", cborClient).fixtureBodyBytes())
                .isEqualTo(ServerCase.NO_FIXTURE);
    }

    @Test
    void aResponseFixtureThatLostItsWorkloadIsRefused() {
        ServerCase response = ServerCases.build("rpcv2Cbor_GetItemOutput_M", cborClient);
        // What the handler would return if the decoder had skipped the Item member.
        var withoutItem = response.operation().outputBuilder().build();

        assertThatThrownBy(() -> ServerCases.requireWorkload(response.id(), response.operation(), withoutItem))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'Item'");
        ServerCases.requireWorkload(response.id(), response.operation(), response.output());
        ServerCases.requireWorkload("rpcv2Cbor_GetItemOutput_Baseline", response.operation(), withoutItem);
    }

    @Test
    void aResponseFarSmallerThanItsFixtureIsRefused() {
        assertThatThrownBy(() -> ServerBenchmark.requireResponseSize("case", 1_000, 499, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("499 bytes")
                .hasMessageContaining("1000 bytes");
        ServerBenchmark.requireResponseSize("case", 1_000, 500, false);
        ServerBenchmark.requireResponseSize("case", 1_000, 0, true);
        ServerBenchmark.requireResponseSize("case", ServerCase.NO_FIXTURE, 0, false);
        ServerBenchmark.requireResponseSize("case", 0, 0, false);
    }

    @Test
    void aWholeQuickRunWritesAReportWithEveryField(@TempDir Path directory) throws Exception {
        Path output = directory.resolve("run.json");
        var options = ServerBenchmarkOptions.parse(new String[] {
                "--quick",
                "--load",
                "closed",
                "--concurrency",
                "2",
                "--filter",
                "rpcv2Cbor_PutItemRequest_ShallowMap_S,restJson1_GetObject_S",
                "--output",
                output.toString(),
                "--instance-type",
                "test"});

        Pinning.Plan plan = Pinning.unpinned(Runtime.getRuntime().availableProcessors(), "a unit test");

        int exit = ServerBenchmark.run(options, options.selectCaseIds(), plan);

        assertThat(exit).isZero();
        ObjectNode report = Node.parse(Files.readString(output)).expectObjectNode();
        var benchmarks = report.expectArrayMember("benchmarks").getElements();
        assertThat(benchmarks).hasSize(2);
        for (Node node : benchmarks) {
            ObjectNode benchmark = node.expectObjectNode();
            long requests = benchmark.expectNumberMember("requests").getValue().longValue();
            double wallSeconds = benchmark.expectNumberMember("wall_seconds").getValue().doubleValue();
            assertThat(requests).isPositive();
            assertThat(wallSeconds).as("the quick window, exactly").isEqualTo(2.0);
            assertThat(benchmark.expectNumberMember("server_cpu_interval_seconds").getValue().doubleValue())
                    .isBetween(1.98, 2.02);
            ObjectNode delays = benchmark.expectObjectMember("server_reading_delay_micros");
            assertThat(delays.expectNumberMember("open").getValue().longValue()).isBetween(0L, 20_000L);
            assertThat(delays.expectNumberMember("close").getValue().longValue()).isBetween(0L, 20_000L);
            assertThat(benchmark.expectBooleanMember("server_reading_late").getValue()).isFalse();
            assertThat(benchmark.expectStringMember("id").getValue()).endsWith("@c2");
            assertThat(benchmark.expectNumberMember("requests_per_sec").getValue().doubleValue())
                    .isCloseTo(requests / wallSeconds, Percentage.withPercentage(0.1));
            ObjectNode latency = benchmark.expectObjectMember("latency_micros");
            assertThat(latency.getStringMap().keySet()).containsExactly("avg", "p50", "p90", "p99", "p999", "max");
            assertThat(latency.expectNumberMember("p50").getValue().doubleValue()).isPositive();
            assertThat(benchmark.expectNumberMember("cpu_micros_per_request").getValue().doubleValue()).isPositive();
            assertThat(benchmark.expectNumberMember("ops_per_cpu_sec").getValue().doubleValue()).isPositive();
            assertThat(benchmark.expectNumberMember("server_cpu_utilization").getValue().doubleValue()).isPositive();
            assertThat(benchmark.expectNumberMember("loadgen_cpu_utilization").getValue().doubleValue()).isPositive();
            assertThat(benchmark.getMember("saturated")).isEmpty();
            assertThat(benchmark.expectStringMember("load_model").getValue()).isEqualTo("closed_loop");
            assertThat(benchmark.expectBooleanMember("pinned").getValue()).isFalse();
            assertThat(benchmark.getMember("wall_validated")).isEmpty();
        }
        ObjectNode metadata = report.expectObjectMember("metadata");
        assertThat(metadata.expectBooleanMember("quick").getValue()).isTrue();
        assertThat(metadata.expectBooleanMember("pinned").getValue()).isFalse();
        assertThat(metadata.expectObjectMember("pinning").expectStringMember("unpinned_reason").getValue())
                .isEqualTo("a unit test");
        assertThat(report.expectStringMember("schema").getValue()).isEqualTo("smithy-java/server-benchmark/2");
        assertThat(metadata.expectObjectMember("selection").expectArrayMember("filters").getElements()).hasSize(2);
        assertThat(metadata.expectArrayMember("server_protocol_providers").getElements()).isNotEmpty();
        assertThat(metadata.expectArrayMember("skipped_cases").getElements()).isEmpty();
        ObjectNode summary = report.expectObjectMember("summary");
        assertThat(summary.getMember("overall")).isEmpty();
        assertThat(summary.getMember("open_loop")).as("nothing ran in the open loop").isEmpty();
        assertThat(metadata.getMember("open_loop")).isEmpty();
        assertThat(summary.expectObjectMember("closed_loop")
                .expectObjectMember("concurrency")
                .expectObjectMember("c2")
                .expectNumberMember("benchmark_count")
                .getValue()
                .intValue()).isEqualTo(2);
    }

    private static byte[] b(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void aWholeQuickOpenLoopRunWritesAPointWithItsAccountingAndTheSelfCheck(@TempDir Path directory)
            throws Exception {
        Path output = directory.resolve("open.json");
        var options = ServerBenchmarkOptions.parse(new String[] {
                "--quick",
                "--load",
                "open",
                "--rates",
                "300",
                "--pool",
                "8",
                "--generator-threads",
                "2",
                "--self-check",
                "--filter",
                "rpcv2Cbor_PutItemRequest_ShallowMap_S",
                "--output",
                output.toString(),
                "--instance-type",
                "test"});
        Pinning.Plan plan = Pinning.unpinned(Runtime.getRuntime().availableProcessors(), "a unit test");

        // This test is about what a full window reports. On a machine busy enough to delay seven requests by
        // 50 ms the window is stopped early, correctly, and there is nothing to check: run it again, twice at
        // most, rather than fail on the machine.
        ObjectNode report = null;
        ObjectNode point = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            int exit = ServerBenchmark.run(options, options.selectCaseIds(), plan);
            assertThat(exit).isZero();
            report = Node.parse(Files.readString(output)).expectObjectNode();
            var benchmarks = report.expectArrayMember("benchmarks").getElements();
            assertThat(benchmarks).hasSize(1);
            point = benchmarks.get(0).expectObjectNode();
            if (!point.expectBooleanMember("stopped_early").getValue()) {
                break;
            }
        }
        assertThat(point.expectStringMember("id").getValue()).isEqualTo("rpcv2Cbor_PutItemRequest_ShallowMap_S@r300");
        assertThat(point.expectStringMember("load_model").getValue()).isEqualTo("open_loop");
        assertThat(point.expectNumberMember("offered_rps").getValue().longValue()).isEqualTo(300);
        assertThat(point.expectNumberMember("connection_pool").getValue().intValue()).isEqualTo(8);
        assertThat(point.expectNumberMember("generator_threads").getValue().intValue()).isEqualTo(2);
        long planned = point.expectNumberMember("planned").getValue().longValue();
        assertThat(planned).as("300 a second for the quick window of 2 s").isBetween(599L, 601L);
        assertThat(point.expectBooleanMember("counts_add_up").getValue()).isTrue();
        assertThat(point.expectBooleanMember("stopped_early").getValue()).isFalse();
        assertThat(point.expectNumberMember("scheduled").getValue().longValue()).isEqualTo(planned);
        assertThat(point.expectNumberMember("completed").getValue().longValue()).isEqualTo(planned);
        for (String count : List.of("failed", "timed_out", "unsent", "outstanding_at_end", "not_offered")) {
            assertThat(point.expectNumberMember(count).getValue().longValue()).as(count).isZero();
        }
        assertThat(point.expectObjectMember("on_time_fraction").getStringMap().keySet())
                .containsExactly("within_1ms", "within_5ms", "within_10ms", "within_50ms");
        assertThat(point.expectObjectMember("on_time_fraction")
                .expectNumberMember("within_50ms")
                .getValue()
                .doubleValue()).isGreaterThan(0.9);
        assertThat(point.expectObjectMember("latency_micros").getStringMap().keySet())
                .containsExactly("avg", "p50", "p90", "p99", "p999", "max");
        assertThat(point.expectObjectMember("service_latency_micros")
                .expectNumberMember("p50")
                .getValue()
                .doubleValue()).isPositive();
        assertThat(point.expectNumberMember("achieved_rps").getValue().doubleValue())
                .isCloseTo(300, Percentage.withPercentage(1));
        assertThat(point.expectNumberMember("wall_seconds").getValue().doubleValue()).isEqualTo(2.0);
        assertThat(point.expectNumberMember("server_cpu_interval_seconds").getValue().doubleValue())
                .isBetween(1.98, 2.02);
        assertThat(point.expectNumberMember("cpu_micros_per_request").getValue().doubleValue()).isPositive();
        assertThat(point.expectNumberMember("server_cpu_utilization").getValue().doubleValue()).isPositive();
        ObjectNode generator = point.expectObjectMember("generator");
        assertThat(generator.expectObjectMember("schedule_delay_micros").getStringMap().keySet())
                .containsExactly("p50", "p99", "p9999", "max");
        assertThat(generator.expectObjectMember("receive_gap_micros").getStringMap().keySet())
                .containsExactly("p50", "p99", "p9999", "max");
        assertThat(generator.expectArrayMember("threads").getElements()).hasSize(2);
        ObjectNode pool = point.expectObjectMember("pool");
        assertThat(pool.getStringMap().keySet()).contains("wait_micros",
                "max_in_use_sum_of_thread_maxima",
                "censored_waits",
                "exhausted_arrivals",
                "queued_arrivals",
                "max_queue_depth",
                "replaced_connections",
                "max_out_of_service_sum_of_thread_maxima");
        assertThat(generator.expectObjectMember("loop_gap_micros").getStringMap().keySet())
                .containsExactly("p50", "p99", "p9999", "max");
        assertThat(point.expectObjectMember("settle").expectNumberMember("wall_seconds").getValue().doubleValue())
                .isGreaterThanOrEqualTo(1.0);
        assertThat(point.getMember("valid")).isPresent();
        assertThat(point.getMember("point_failed")).isPresent();

        ObjectNode metadata = report.expectObjectMember("metadata");
        assertThat(metadata.expectArrayMember("load_models").getElements()).hasSize(1);
        ObjectNode open = metadata.expectObjectMember("open_loop");
        assertThat(open.expectNumberMember("connection_pool").getValue().intValue()).isEqualTo(8);
        assertThat(open.expectObjectMember("rate_table").expectBooleanMember("overridden_by_rates_option").getValue())
                .isTrue();
        assertThat(open.expectObjectMember("rate_table").expectStringMember("sha256").getValue()).hasSize(64);
        assertThat(open.expectObjectMember("rules").getStringMap().keySet())
                .containsExactly("generator_kept_schedule", "point_fails", "pool_limited", "early_stop");
        assertThat(point.getMember("pool_limited")).isPresent();
        ObjectNode selfCheck = open.expectObjectMember("generator_self_check");
        var checks = selfCheck.expectArrayMember("checks").getElements();
        assertThat(checks).as("one case selected, so smallest and largest are the same").hasSize(1);
        ObjectNode check = checks.get(0).expectObjectNode();
        assertThat(check.expectNumberMember("offered_rps").getValue().longValue()).as("1.5 times 300").isEqualTo(450);
        assertThat(check.expectNumberMember("completed").getValue().longValue())
                .isEqualTo(check.expectNumberMember("planned").getValue().longValue());
        assertThat(check.expectObjectMember("canned_response_latency_micros")
                .expectNumberMember("p50")
                .getValue()
                .doubleValue())
                .isPositive();
        ObjectNode summary = report.expectObjectMember("summary").expectObjectMember("open_loop");
        assertThat(summary.expectNumberMember("points").getValue().intValue()).isEqualTo(1);
        assertThat(report.expectObjectMember("summary").getMember("closed_loop")).isEmpty();
    }

    @Test
    void aFailedPointIsAResultAndTheServerIsRestartedBeforeTheNextOne(@TempDir Path directory) throws Exception {
        Path output = directory.resolve("failed.json");
        // Every handler call sleeps 20 ms under one lock, so the server answers 50 requests a second at most.
        var options = ServerBenchmarkOptions.parse(new String[] {
                "--quick",
                "--load",
                "open",
                "--rates",
                "400,300",
                "--pool",
                "4",
                "--generator-threads",
                "1",
                "--inject-lock-sleep-micros",
                "20000",
                "--filter",
                "rpcv2Cbor_PutItemRequest_ShallowMap_S",
                "--output",
                output.toString(),
                "--instance-type",
                "test"});
        Pinning.Plan plan = Pinning.unpinned(Runtime.getRuntime().availableProcessors(), "a unit test");

        int exit = ServerBenchmark.run(options, options.selectCaseIds(), plan);

        assertThat(exit).as("a failed point does not fail the run").isZero();
        ObjectNode report = Node.parse(Files.readString(output)).expectObjectNode();
        var benchmarks = report.expectArrayMember("benchmarks").getElements();
        assertThat(benchmarks).as("the second point ran after the first failed").hasSize(2);
        for (Node node : benchmarks) {
            ObjectNode point = node.expectObjectNode();
            assertThat(point.expectBooleanMember("point_failed").getValue()).isTrue();
            assertThat(point.expectBooleanMember("stopped_early").getValue()).isTrue();
            assertThat(point.expectBooleanMember("counts_add_up").getValue()).isTrue();
            assertThat(point.expectNumberMember("not_offered").getValue().longValue()).isPositive();
            assertThat(point.getMember("on_time_fraction")).as("no fractions of a window that was not run").isEmpty();
            assertThat(point.getMember("latency_micros")).isEmpty();
            assertThat(point.getMember("achieved_rps")).isEmpty();
            ObjectNode bounds = point.expectObjectMember("on_time_fraction_bounds").expectObjectMember("within_50ms");
            // Stopped on whichever failure was proved first: arrivals past 50 ms, or the pool exhausted, which
            // proves nothing about the fraction.
            assertThat(bounds.expectNumberMember("upper").getValue().doubleValue()).isLessThanOrEqualTo(1.0);
            assertThat(point.expectArrayMember("point_failure_reasons").getElements()).isNotEmpty();
            assertThat(bounds.expectNumberMember("lower").getValue().doubleValue())
                    .isLessThanOrEqualTo(bounds.expectNumberMember("upper").getValue().doubleValue());
            assertThat(point.expectObjectMember("warmup").expectNumberMember("overloaded_slices").getValue().intValue())
                    .isPositive();
        }
        ObjectNode open = report.expectObjectMember("metadata").expectObjectMember("open_loop");
        assertThat(open.expectNumberMember("server_restarts_after_failed_points").getValue().intValue()).isEqualTo(2);
        // On a busy machine the generator may itself be late in a window this short, which makes a point invalid
        // rather than failed. Either way it is not a pass, and the server was restarted after it.
        ObjectNode summary = report.expectObjectMember("summary").expectObjectMember("open_loop");
        assertThat(summary.expectArrayMember("failed_points").getElements().size()
                + summary.expectArrayMember("invalid_points").getElements().size()).isEqualTo(2);
        assertThat(summary.expectNumberMember("passed").getValue().intValue()).isZero();
    }
}
