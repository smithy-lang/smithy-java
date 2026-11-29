/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.assertj.core.data.Percentage;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.benchmarks.Environment;
import software.amazon.smithy.java.benchmarks.server.loadgen.CpuTopology;
import software.amazon.smithy.java.benchmarks.server.loadgen.LatencyHistogram;
import software.amazon.smithy.java.benchmarks.server.loadgen.Pinning;
import software.amazon.smithy.java.benchmarks.server.loadgen.RateGenerator;
import software.amazon.smithy.java.benchmarks.server.loadgen.RateRules;
import software.amazon.smithy.model.node.ObjectNode;

class ServerRunReportTest {

    private static final ServerCase CBOR = ServerCases.build("rpcv2Cbor_PutItemRequest_ShallowMap_S", null);
    private static final ServerCase CBOR_2 = ServerCases.build("rpcv2Cbor_PutItemRequest_ShallowMap_M", null);
    /** 32 server CPUs on 16 cores, 64 generator CPUs: m7i.metal-24xl. */
    private static final Pinning.Plan PINNED = new Pinning.Plan(true, 16, "0-15,48-63", "16-47,64-95", 32, 64, null);
    private static final Pinning.Plan UNPINNED = Pinning.unpinned(10, "CPU pinning is only done on Linux");

    @Test
    void recordsThroughputLatencyAndCpuPerRequest() {
        // 1,000,000 requests in a 10 s window, 300 CPU-seconds of server time on 32 CPUs.
        ObjectNode result = ServerRunReport.benchmark(sample(CBOR, 256, 1_000_000, 10.0, 300.0, 100, 900), PINNED);

        assertThat(result.expectStringMember("id").getValue()).isEqualTo("rpcv2Cbor_PutItemRequest_ShallowMap_S@c256");
        assertThat(number(result, "requests_per_sec")).isEqualTo(100_000.0);
        assertThat(number(result, "cpu_micros_per_request")).isEqualTo(300.0);
        assertThat(number(result, "ops_per_cpu_sec")).isEqualTo(3_333.33);
        assertThat(number(result, "server_cpu_utilization")).isEqualTo(0.9375);
        assertThat(result.getMember("saturated")).as("no saturation claim").isEmpty();
        assertThat(result.expectStringMember("load_model").getValue()).isEqualTo("closed_loop");
        assertThat(result.expectBooleanMember("pinned").getValue()).isTrue();
        assertThat(number(result, "requests")).isEqualTo(1_000_000);
        assertThat(number(result, "wall_seconds")).isEqualTo(10.0);
        assertThat(number(result, "server_cpu_seconds")).isEqualTo(300.0);
        // 64 generator CPUs, 128 CPU-seconds over 10 s.
        assertThat(number(result, "loadgen_cpu_utilization")).isEqualTo(0.2);
        ObjectNode latency = result.expectObjectMember("latency_micros");
        assertThat(latency.getStringMap().keySet()).containsExactly("avg", "p50", "p90", "p99", "p999", "max");
        // Half the requests took 100 us and half 900 us.
        assertThat(number(latency, "avg")).isEqualTo(500.0);
        assertThat(number(latency, "p50")).isCloseTo(100.0, Percentage.withPercentage(1));
        assertThat(number(latency, "p99")).isCloseTo(900.0, Percentage.withPercentage(1));
        assertThat(number(latency, "max")).isEqualTo(900.0);
        assertThat(result.getMember("wall_validated")).isEmpty();
        assertThat(result.getMember("generator_capacity_ops_per_wall_sec")).isEmpty();
    }

    @Test
    void throughputCpuPerRequestAndUtilizationUseTheOneWindow() {
        // The window is 10 s. The server happened to observe 10.5 s between the two signals: that interval is
        // exported, but every rate is over the window.
        var sample = new ServerRunReport.Sample(CBOR,
                256,
                300,
                20,
                200,
                1_000_000,
                10_000_000_000L,
                histogram(1_000, 100, 100),
                10_500_000_000L,
                160_000_000_000L,
                64_000_000_000L,
                40,
                60,
                0,
                0,
                0,
                20.0,
                false);

        ObjectNode result = ServerRunReport.benchmark(sample, PINNED);

        assertThat(number(result, "wall_seconds")).isEqualTo(10.0);
        assertThat(number(result, "server_cpu_interval_seconds")).isEqualTo(10.5);
        assertThat(number(result, "requests_per_sec")).isEqualTo(100_000.0);
        assertThat(number(result, "cpu_micros_per_request")).isEqualTo(160.0);
        assertThat(number(result, "server_cpu_utilization")).as("160 CPU-seconds over 10 s on 32 CPUs").isEqualTo(0.5);
        assertThat(number(result, "loadgen_cpu_utilization")).as("64 CPU-seconds over 10 s on 64 CPUs").isEqualTo(0.1);
    }

    @Test
    void aReadingMoreThanOnePercentOfTheWindowAfterAnEdgeIsMarked() {
        ObjectNode clean = ServerRunReport.benchmark(withDelays(40, 99_999), PINNED);
        ObjectNode lateClose = ServerRunReport.benchmark(withDelays(40, 100_001), PINNED);
        ObjectNode lateOpen = ServerRunReport.benchmark(withDelays(250_000, 60), PINNED);
        // The same delay at both edges leaves the observed interval equal to the window. It is still late.
        ObjectNode shifted = ServerRunReport.benchmark(withDelays(300_000, 300_000), PINNED);

        assertThat(clean.expectBooleanMember("server_reading_late").getValue()).isFalse();
        assertThat(number(clean.expectObjectMember("server_reading_delay_micros"), "open")).isEqualTo(40);
        assertThat(number(clean.expectObjectMember("server_reading_delay_micros"), "close")).isEqualTo(99_999);
        assertThat(lateClose.expectBooleanMember("server_reading_late").getValue()).isTrue();
        assertThat(lateOpen.expectBooleanMember("server_reading_late").getValue()).isTrue();
        assertThat(shifted.expectBooleanMember("server_reading_late").getValue()).isTrue();
        assertThat(number(shifted, "server_cpu_interval_seconds")).isEqualTo(10.0);
        ObjectNode summary = ServerRunReport.summary(List.of(clean, lateClose, lateOpen, shifted))
                .expectObjectMember("closed_loop");
        assertThat(summary.expectNumberMember("late_reading_benchmarks").getValue().intValue()).isEqualTo(3);
    }

    /** A 10 s window whose edges the server read this many microseconds late. */
    private static ServerRunReport.Sample withDelays(long openDelayMicros, long closeDelayMicros) {
        return new ServerRunReport.Sample(CBOR,
                256,
                300,
                20,
                200,
                1_000,
                10_000_000_000L,
                histogram(1_000, 100, 100),
                10_000_000_000L,
                1_000_000_000L,
                1_000_000_000L,
                openDelayMicros,
                closeDelayMicros,
                0,
                0,
                0,
                20.0,
                false);
    }

    @Test
    void utilizationIsAPlainDiagnosticWithNoSaturationFlagAtAnyLevel() {
        ObjectNode busy = ServerRunReport.benchmark(sample(CBOR, 256, 1_000, 10.0, 288.0, 100, 100), PINNED);
        ObjectNode idle = ServerRunReport.benchmark(sample(CBOR, 256, 1_000, 10.0, 28.0, 100, 100), PINNED);
        ObjectNode oneConnection = ServerRunReport.benchmark(sample(CBOR, 1, 1_000, 10.0, 7.0, 100, 100), PINNED);

        assertThat(number(busy, "server_cpu_utilization")).isEqualTo(0.9);
        for (ObjectNode result : List.of(busy, idle, oneConnection)) {
            assertThat(result.getMember("saturated")).isEmpty();
            assertThat(result.expectStringMember("load_model").getValue()).isEqualTo("closed_loop");
        }
    }

    @Test
    void unpinnedResultsAreMarkedAndUseAllProcessors() {
        ObjectNode result = ServerRunReport.benchmark(sample(CBOR, 256, 1_000, 10.0, 50.0, 100, 100), UNPINNED);

        assertThat(result.expectBooleanMember("pinned").getValue()).isFalse();
        // 50 CPU-seconds over 10 s on 10 processors.
        assertThat(number(result, "server_cpu_utilization")).isEqualTo(0.5);
    }

    @Test
    void aWindowThatCompiledForMoreThanFivePercentIsUnderWarmed() {
        var quiet = new ServerRunReport.Sample(CBOR,
                1,
                300,
                20,
                200,
                1_000,
                10_000_000_000L,
                histogram(1_000, 100, 100),
                10_000_000_000L,
                1_000_000_000L,
                1_000_000_000L,
                40,
                60,
                500,
                0,
                0,
                20.0,
                false);
        var busy = new ServerRunReport.Sample(CBOR,
                1,
                300,
                20,
                200,
                1_000,
                10_000_000_000L,
                histogram(1_000, 100, 100),
                10_000_000_000L,
                1_000_000_000L,
                -1,
                40,
                60,
                501,
                3,
                40,
                60.0,
                true);

        assertThat(ServerRunReport.benchmark(quiet, PINNED).expectBooleanMember("under_warmed").getValue()).isFalse();
        ObjectNode flagged = ServerRunReport.benchmark(busy, PINNED);
        assertThat(flagged.expectBooleanMember("under_warmed").getValue()).isTrue();
        assertThat(flagged.expectObjectMember("warmup").expectBooleanMember("hit_cap").getValue()).isTrue();
        assertThat(number(flagged, "gc_count")).isEqualTo(3);
        assertThat(flagged.getMember("loadgen_cpu_utilization")).as("generator CPU unknown").isEmpty();
    }

    @Test
    void summaryUsesGeometricMeansForThroughputAndMediansForLatency() {
        List<ObjectNode> results = List.of(
                ServerRunReport.benchmark(sample(CBOR, 1, 100_000, 10.0, 5.0, 100, 100), PINNED),
                ServerRunReport.benchmark(sample(CBOR_2, 1, 400_000, 10.0, 5.0, 300, 300), PINNED),
                ServerRunReport.benchmark(sample(CBOR, 256, 9_000_000, 10.0, 300.0, 200, 200), PINNED),
                ServerRunReport.benchmark(sample(CBOR_2, 256, 1_000_000, 10.0, 100.0, 400, 400), PINNED));

        ObjectNode summary = ServerRunReport.summary(results).expectObjectMember("closed_loop");

        ObjectNode c1 = summary.expectObjectMember("concurrency").expectObjectMember("c1");
        assertThat(number(c1, "requests_per_sec")).as("geometric mean of 10,000 and 40,000").isEqualTo(20_000.0);
        assertThat(number(c1.expectObjectMember("latency_micros_median"), "p50")).as("median of 100 and 300")
                .isCloseTo(200.0, Percentage.withPercentage(1));
        ObjectNode c256 = summary.expectObjectMember("protocols_by_concurrency").expectObjectMember("RpcV2Cbor@c256");
        assertThat(number(c256, "requests_per_sec")).isEqualTo(300_000.0);
        assertThat(c256.expectNumberMember("benchmark_count").getValue().intValue()).isEqualTo(2);
        assertThat(summary.getMember("overall")).as("connection counts are not combined").isEmpty();
        assertThat(summary.getMember("unsaturated_benchmarks")).isEmpty();
        assertThat(summary.expectNumberMember("under_warmed_benchmarks").getValue().intValue()).isZero();
    }

    @Test
    void metadataRecordsThePinningAndTheWindow() throws Exception {
        var options = ServerBenchmarkOptions.parse(new String[] {"--instance-type", "m7i.metal-24xl"});
        ObjectNode environment = Environment.capture("m7i.metal-24xl");
        try (ServerTarget target = ServerTarget.create("current-netty")) {
            ObjectNode pinned = ServerRunReport.metadata(options,
                    target,
                    PINNED,
                    environment,
                    Instant.EPOCH,
                    Instant.EPOCH.plusSeconds(60),
                    true,
                    0,
                    List.of(),
                    null);
            ObjectNode unpinned = ServerRunReport.metadata(options,
                    target,
                    UNPINNED,
                    environment,
                    Instant.EPOCH,
                    Instant.EPOCH.plusSeconds(60),
                    true,
                    0,
                    List.of(),
                    null);

            assertThat(pinned.expectBooleanMember("pinned").getValue()).isTrue();
            ObjectNode pinning = pinned.expectObjectMember("pinning");
            assertThat(pinning.expectStringMember("server_cpus").getValue()).isEqualTo("0-15,48-63");
            assertThat(pinning.expectStringMember("generator_cpus").getValue()).isEqualTo("16-47,64-95");
            assertThat(pinning.expectStringMember("server_physical_cores").getValue()).isEqualTo("16");
            assertThat(pinned.expectNumberMember("measure_seconds").getValue().intValue()).isEqualTo(10);
            assertThat(pinned.expectArrayMember("concurrency_levels").getElements()).hasSize(2);
            assertThat(pinned.expectStringMember("metric").getValue()).isEqualTo("requests_per_sec");
            assertThat(pinned.getMember("saturated_at_utilization")).isEmpty();
            assertThat(pinned.expectArrayMember("load_models").getElements()).as("open and closed").hasSize(2);
            assertThat(unpinned.expectBooleanMember("pinned").getValue()).isFalse();
            assertThat(unpinned.expectObjectMember("pinning").expectStringMember("unpinned_reason").getValue())
                    .contains("only done on Linux");
            assertThat(unpinned.getMember("generator_capacity_probe")).isEmpty();

            ObjectNode report = ServerRunReport.report(unpinned,
                    List.of(ServerRunReport.benchmark(sample(CBOR, 256, 1_000, 10.0, 5.0, 100, 100), UNPINNED)));
            var printed = new ByteArrayOutputStream();
            ServerRunReport.printSummary(report, Path.of("out.json"), new PrintStream(printed, true, "UTF-8"));
            String text = printed.toString(StandardCharsets.UTF_8);
            assertThat(report.expectStringMember("schema").getValue()).isEqualTo("smithy-java/server-benchmark/2");
            assertThat(text).contains("NOT PINNED: CPU pinning is only done on Linux")
                    .contains("Connection counts are not combined")
                    .doesNotContain("Overall")
                    .doesNotContain("aturat")
                    .contains("Under-warmed benchmarks: 0")
                    .contains("c256");
        }
    }

    @Test
    void theExampleSplitIsWhatPinningProducesForAnSmtHost() {
        // The plan used above is not made up: 48 cores with two threads each, numbered like m7i.metal-24xl.
        List<List<Integer>> cores = new ArrayList<>();
        for (int core = 0; core < 48; core++) {
            cores.add(List.of(core, core + 48));
        }
        CpuTopology.Split split = new CpuTopology(cores).split(16);

        assertThat(CpuTopology.formatList(split.serverCpus())).isEqualTo(PINNED.serverCpus());
        assertThat(CpuTopology.formatList(split.generatorCpus())).isEqualTo(PINNED.generatorCpus());
    }

    /** A sample with half its requests at each of two latencies, given in microseconds. */
    private static ServerRunReport.Sample sample(
            ServerCase benchmarkCase,
            int concurrency,
            long requests,
            double wallSeconds,
            double serverCpuSeconds,
            long lowMicros,
            long highMicros
    ) {
        long wall = (long) (wallSeconds * 1e9);
        return new ServerRunReport.Sample(
                benchmarkCase,
                concurrency,
                300,
                20,
                200,
                requests,
                wall,
                histogram(requests, lowMicros, highMicros),
                wall,
                (long) (serverCpuSeconds * 1e9),
                128_000_000_000L,
                40,
                60,
                0,
                0,
                0,
                20.0,
                false);
    }

    private static LatencyHistogram histogram(long requests, long lowMicros, long highMicros) {
        var histogram = new LatencyHistogram();
        for (long i = 0; i < Math.min(requests, 1_000); i++) {
            histogram.record((i % 2 == 0 ? lowMicros : highMicros) * 1_000);
        }
        return histogram;
    }

    private static double number(ObjectNode node, String member) {
        return node.expectNumberMember(member).getValue().doubleValue();
    }

    /** A window of 10 s at 1,000 a second in which every arrival completed in 200 us, on 2 threads. */
    private static RateGenerator.Result rateResult() {
        var r = new RateGenerator.Result();
        r.offeredRate = 1_000;
        r.threads = 2;
        r.connections = 1_024;
        r.windowNanos = 10_000_000_000L;
        r.planned = r.scheduled = r.sent = r.completed = 10_000;
        for (int i = 0; i < r.completed; i++) {
            r.latency.record(200_000);
            r.serviceLatency.record(150_000);
            r.scheduleDelay.record(5_000);
            r.receiveGap.record(3_000);
        }
        Arrays.fill(r.onTime, r.completed);
        r.cpuNanos = 6_400_000_000L;
        r.perThread = new RateGenerator.ThreadSummary[] {new RateGenerator.ThreadSummary(),
                new RateGenerator.ThreadSummary()};
        return r;
    }

    private static ServerRunReport.RateSample rateSample(RateGenerator.Result result, boolean readings) {
        return new ServerRunReport.RateSample(CBOR,
                1_000,
                100,
                50,
                200,
                result,
                readings,
                10_100_000_000L,
                32_320_000_000L,
                40,
                60,
                0,
                1,
                2,
                7,
                21.0,
                false,
                3,
                1.0,
                false);
    }

    @Test
    void anOpenLoopPointRecordsItsAccountingFractionsAndBothLatencies() {
        ObjectNode point = ServerRunReport.rateBenchmark(rateSample(rateResult(), true), PINNED, RateRules.STANDARD);

        assertThat(point.expectStringMember("id").getValue()).isEqualTo("rpcv2Cbor_PutItemRequest_ShallowMap_S@r1000");
        assertThat(point.expectStringMember("load_model").getValue()).isEqualTo("open_loop");
        assertThat(number(point, "offered_rps")).isEqualTo(1_000);
        assertThat(number(point, "connection_pool")).isEqualTo(1_024);
        assertThat(point.expectBooleanMember("valid").getValue()).isTrue();
        assertThat(point.expectBooleanMember("point_failed").getValue()).isFalse();
        assertThat(point.expectBooleanMember("counts_add_up").getValue()).isTrue();
        assertThat(number(point, "achieved_rps")).isEqualTo(1_000.0);
        assertThat(number(point.expectObjectMember("on_time_fraction"), "within_1ms")).isEqualTo(1.0);
        assertThat(number(point.expectObjectMember("latency_micros"), "p99")).isCloseTo(200.0,
                Percentage.withPercentage(1));
        assertThat(number(point.expectObjectMember("service_latency_micros"), "p99")).isCloseTo(150.0,
                Percentage.withPercentage(1));
        // 32.32 CPU-seconds over the 10.1 s the server actually sampled, on 32 CPUs: not over the 10 s window.
        assertThat(number(point, "server_cpu_utilization")).isEqualTo(0.1);
        assertThat(number(point, "server_cpu_interval_seconds")).isEqualTo(10.1);
        assertThat(number(point, "server_cpu_read_bracket_micros")).isEqualTo(7);
        assertThat(point.expectBooleanMember("pool_limited").getValue()).isFalse();
        assertThat(number(point, "cpu_micros_per_request")).isEqualTo(3_232.0);
        assertThat(number(point.expectObjectMember("generator"), "cpu_utilization")).isEqualTo(0.01);
        assertThat(number(point.expectObjectMember("warmup"), "overloaded_slices")).isEqualTo(3);
    }

    @Test
    void onlySuccessfulCompletionsAreOnTimeAndAllPlannedArrivalsAreTheDenominator() {
        RateGenerator.Result r = rateResult();
        // 101 of the 10,000 got a prompt error instead of a response.
        r.completed -= 101;
        r.failed = 101;
        Arrays.fill(r.onTime, r.completed);

        ObjectNode point = ServerRunReport.rateBenchmark(rateSample(r, true), PINNED, RateRules.STANDARD);

        assertThat(number(point.expectObjectMember("on_time_fraction"), "within_50ms")).isEqualTo(0.9899);
        assertThat(number(point.expectObjectMember("on_time_count"), "within_50ms")).as("the exact numerator")
                .isEqualTo(9_899);
        assertThat(point.expectBooleanMember("point_failed").getValue()).isTrue();
        assertThat(point.expectBooleanMember("valid").getValue()).as("the generator did its part").isTrue();
        assertThat(number(point, "failed")).isEqualTo(101);
    }

    @Test
    void aGeneratorThatDidNotKeepItsScheduleMakesThePointInvalidWhateverElseItShows() {
        RateGenerator.Result r = rateResult();
        for (int i = 0; i < 200; i++) {
            r.scheduleDelay.record(2_000_000);
        }
        // The same point also looks like a server failure.
        r.completed -= 500;
        r.timedOut = 500;
        Arrays.fill(r.onTime, r.completed);

        ObjectNode point = ServerRunReport.rateBenchmark(rateSample(r, true), PINNED, RateRules.STANDARD);
        ObjectNode summary = ServerRunReport.summary(List.of(point)).expectObjectMember("open_loop");

        assertThat(point.expectBooleanMember("valid").getValue()).isFalse();
        assertThat(point.expectArrayMember("invalid_reasons").getElements()).isNotEmpty();
        assertThat(summary.expectArrayMember("invalid_points").getElements()).hasSize(1);
        assertThat(summary.expectArrayMember("failed_points").getElements())
                .as("an invalid point is not reported as a server failure")
                .isEmpty();
        assertThat(number(summary, "passed")).isZero();
    }

    @Test
    void countsThatDoNotAddUpMakeThePointInvalid() {
        RateGenerator.Result r = rateResult();
        r.sent -= 1;

        ObjectNode point = ServerRunReport.rateBenchmark(rateSample(r, true), PINNED, RateRules.STANDARD);

        assertThat(point.expectBooleanMember("counts_add_up").getValue()).isFalse();
        assertThat(point.expectBooleanMember("valid").getValue()).isFalse();
    }

    @Test
    void anEarlyStopIsAProvedFailureWithBoundsAndNoFullWindowFigures() {
        RateGenerator.Result r = rateResult();
        r.stoppedEarly = true;
        r.stopReason = "late";
        r.scheduled = 2_000;
        r.notOffered = 8_000;
        r.sent = 1_900;
        r.cancelledWaiting = 100;
        r.completed = 1_700;
        r.outstandingAtEnd = 200;
        r.misses = 101;
        Arrays.fill(r.onTime, 1_650);

        ObjectNode point = ServerRunReport.rateBenchmark(rateSample(r, false), PINNED, RateRules.STANDARD);

        assertThat(point.expectBooleanMember("stopped_early").getValue()).isTrue();
        assertThat(point.expectBooleanMember("point_failed").getValue()).isTrue();
        assertThat(point.expectBooleanMember("counts_add_up").getValue()).isTrue();
        assertThat(number(point, "planned")).isEqualTo(10_000);
        assertThat(number(point, "scheduled")).isEqualTo(2_000);
        assertThat(number(point, "not_offered")).isEqualTo(8_000);
        assertThat(number(point.expectObjectMember("unsent_reasons"), "cancelled_at_stop")).isEqualTo(100);
        ObjectNode bounds = point.expectObjectMember("on_time_fraction_bounds").expectObjectMember("within_50ms");
        // 101 of 10,000 planned arrivals certainly missed: at most 98.99% can have been on time, not the 5%
        // that 101 of 2,000 would suggest, and at least the 1,650 that already were.
        assertThat(number(bounds, "upper")).isEqualTo(0.9899);
        assertThat(number(bounds, "lower")).isEqualTo(0.165);
        assertThat(number(point.expectObjectMember("on_time_count_so_far"), "within_50ms")).isEqualTo(1_650);
        assertThat(number(point, "misses")).isEqualTo(101);
        assertThat(point.getMember("on_time_count")).isEmpty();

        // Printed bounds never claim more than was proved: the lower one is rounded down, the upper one up.
        r.planned = 3_000_000;
        r.notOffered = r.planned - r.scheduled;
        r.misses = 1;
        Arrays.fill(r.onTime, 2);
        ObjectNode fine = ServerRunReport.rateBenchmark(rateSample(r, false), PINNED, RateRules.STANDARD)
                .expectObjectMember("on_time_fraction_bounds")
                .expectObjectMember("within_50ms");
        assertThat(number(fine, "lower")).as("2 of 3,000,000 is 0.00000067").isEqualTo(0.0);
        assertThat(number(fine, "upper")).as("2,999,999 of 3,000,000 is 0.99999967").isEqualTo(1.0);
        assertThat(point.getMember("on_time_fraction")).isEmpty();
        assertThat(point.getMember("latency_micros")).isEmpty();
        assertThat(point.getMember("achieved_rps")).isEmpty();
        assertThat(point.getMember("server_cpu_utilization")).as("the closing edge was never read").isEmpty();
    }

    @Test
    void summariesArePerLoadModel() {
        ObjectNode closed = ServerRunReport.benchmark(sample(CBOR, 256, 1_000_000, 10.0, 300.0, 100, 900), PINNED);
        ObjectNode open = ServerRunReport.rateBenchmark(rateSample(rateResult(), true), PINNED, RateRules.STANDARD);

        ObjectNode summary = ServerRunReport.summary(List.of(closed, open));

        assertThat(summary.getStringMap().keySet()).containsExactly("open_loop", "closed_loop");
        assertThat(number(summary.expectObjectMember("open_loop"), "points")).isEqualTo(1);
        assertThat(number(summary.expectObjectMember("open_loop"), "passed")).isEqualTo(1);
        assertThat(summary.expectObjectMember("closed_loop")
                .expectObjectMember("concurrency")
                .getStringMap()
                .keySet()).containsExactly("c256");
    }

    @Test
    void arrivalsThatWaitedForAConnectionFlagThePointAndDoNotFailIt() {
        RateGenerator.Result r = rateResult();
        r.queuedArrivals = 101;
        r.exhaustedArrivals = 101;

        ObjectNode point = ServerRunReport.rateBenchmark(rateSample(r, true), PINNED, RateRules.STANDARD);

        assertThat(point.expectBooleanMember("pool_limited").getValue()).as("more than 1% of 10,000 waited").isTrue();
        assertThat(point.expectBooleanMember("point_failed").getValue()).isFalse();
        assertThat(point.expectBooleanMember("valid").getValue()).isTrue();
        assertThat(point.getMember("on_time_fraction")).as("it still reports what it measured").isPresent();
        assertThat(RateRules.STANDARD.stopRule().maxExhaustedFraction()).as("waiting never stops a window")
                .isNegative();

        r.queuedArrivals = 100;
        assertThat(ServerRunReport.rateBenchmark(rateSample(r, true), PINNED, RateRules.STANDARD)
                .expectBooleanMember("pool_limited")
                .getValue()).isFalse();

        // An arrival that could not be sent at all still fails the point.
        r.sent -= 1;
        r.completed -= 1;
        r.unsentExpired = 1;
        Arrays.fill(r.onTime, r.completed);
        assertThat(ServerRunReport.rateBenchmark(rateSample(r, true), PINNED, RateRules.STANDARD)
                .expectBooleanMember("point_failed")
                .getValue()).isTrue();
    }
}
