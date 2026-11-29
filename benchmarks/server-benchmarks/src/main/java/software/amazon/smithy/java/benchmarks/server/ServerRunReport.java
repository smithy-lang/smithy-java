/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.NumberFormat;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;
import software.amazon.smithy.java.benchmarks.server.loadgen.LatencyHistogram;
import software.amazon.smithy.java.benchmarks.server.loadgen.LoadGeneratorClient;
import software.amazon.smithy.java.benchmarks.server.loadgen.Pinning;
import software.amazon.smithy.java.benchmarks.server.loadgen.RateGenerator;
import software.amazon.smithy.java.benchmarks.server.loadgen.RateRules;
import software.amazon.smithy.java.server.core.ServerProtocolProvider;
import software.amazon.smithy.model.node.ArrayNode;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.node.ObjectNode;

/** Builds and writes per-run results: throughput on pinned cores, latency, and CPU per request. */
final class ServerRunReport {

    static final String SCHEMA = "smithy-java/server-benchmark/2";
    static final String CLOSED_LOOP = "closed_loop";
    static final String OPEN_LOOP = "open_loop";
    private static final List<String> ON_TIME_NAMES = List.of("within_1ms", "within_5ms", "within_10ms", "within_50ms");
    static final String METRIC = "requests_per_sec";

    /** A result whose server counters were read later than this share of the window after an edge is flagged. */
    static final double LATE_READING_SHARE = 0.01;
    /** A window that spends more than this share of its wall time compiling is flagged. */
    static final double UNDER_WARMED_JIT_SHARE = 0.05;

    private static final List<String> PERCENTILES = List.of("avg", "p50", "p90", "p99", "p999", "max");

    private ServerRunReport() {}

    /**
     * Everything measured for one (case, concurrency) pair.
     *
     * @param requests requests whose response was fully read within the window
     * @param windowNanos the measurement window, exactly. Requests per second, CPU per request and utilization
     *        all use this one interval
     * @param latency per-request latency in nanoseconds
     * @param serverObservedNanos time between the server process learning that the window opened and that it
     *        closed, which is the interval its CPU time was read over. It differs from the window only by the
     *        delivery time of two loopback messages, and is exported so that can be seen
     * @param serverCpuNanos server process CPU time over that interval
     * @param generatorCpuNanos generator process CPU time over the window, or negative if unknown
     * @param openDelayMicros how long after the window opened the server process read its CPU, JIT and GC
     *        counters, by the wall clock both processes share
     * @param closeDelayMicros the same for the window's end
     */
    record Sample(
            ServerCase benchmarkCase,
            int concurrency,
            int requestBytes,
            int responseBytes,
            int status,
            long requests,
            long windowNanos,
            LatencyHistogram latency,
            long serverObservedNanos,
            long serverCpuNanos,
            long generatorCpuNanos,
            long openDelayMicros,
            long closeDelayMicros,
            long jitMillis,
            long gcCount,
            long gcMillis,
            double warmupSeconds,
            boolean warmupHitCap) {

        double requestsPerSecond() {
            return requests * 1e9 / windowNanos;
        }

        double cpuMicrosPerRequest() {
            return requests == 0 ? 0 : serverCpuNanos / 1e3 / requests;
        }

        double serverCpuUtilization(Pinning.Plan plan) {
            return (double) serverCpuNanos / windowNanos / plan.serverCpuCount();
        }

        /**
         * True if the server's counters were read more than {@link #LATE_READING_SHARE} of the window after
         * either of its edges, so its CPU figures cover a noticeably different interval than its requests.
         */
        boolean lateReading() {
            double limitMicros = windowNanos / 1e3 * LATE_READING_SHARE;
            return Math.abs(openDelayMicros) > limitMicros || Math.abs(closeDelayMicros) > limitMicros;
        }

        boolean underWarmed() {
            return jitMillis * 1e6 / windowNanos > UNDER_WARMED_JIT_SHARE;
        }
    }

    static ObjectNode benchmark(Sample sample, Pinning.Plan plan) {
        var c = sample.benchmarkCase();
        LatencyHistogram latency = sample.latency();
        double utilization = sample.serverCpuUtilization(plan);
        var builder = Node.objectNodeBuilder()
                .withMember("id", ServerBenchmarkOptions.benchmarkId(c.id(), sample.concurrency()))
                .withMember("case_id", c.id())
                .withMember("protocol", c.protocol().summaryName())
                .withMember("operation", c.operationName())
                .withMember("source", c.source().label())
                .withMember("load_model", CLOSED_LOOP)
                .withMember("concurrency", sample.concurrency())
                .withMember("workload_fingerprint", c.fingerprint())
                .withMember("pinned", plan.pinned())
                .withMember("requests_per_sec", round(sample.requestsPerSecond(), 2))
                .withMember("latency_micros",
                        Node.objectNodeBuilder()
                                .withMember("avg", round(latency.mean() / 1e3, 1))
                                .withMember("p50", micros(latency.valueAtPercentile(50)))
                                .withMember("p90", micros(latency.valueAtPercentile(90)))
                                .withMember("p99", micros(latency.valueAtPercentile(99)))
                                .withMember("p999", micros(latency.valueAtPercentile(99.9)))
                                .withMember("max", micros(latency.max()))
                                .build())
                .withMember("cpu_micros_per_request", round(sample.cpuMicrosPerRequest(), 3))
                .withMember("ops_per_cpu_sec",
                        round(sample.serverCpuNanos() == 0 ? 0 : sample.requests() * 1e9 / sample.serverCpuNanos(), 2))
                .withMember("server_cpu_utilization", round(utilization, 4));
        builder.withMember("requests", sample.requests())
                .withMember("wall_seconds", round(sample.windowNanos() / 1e9, 6))
                .withMember("server_cpu_seconds", round(sample.serverCpuNanos() / 1e9, 6))
                .withMember("server_cpu_interval_seconds", round(sample.serverObservedNanos() / 1e9, 6))
                .withMember("server_reading_delay_micros",
                        Node.objectNodeBuilder()
                                .withMember("open", sample.openDelayMicros())
                                .withMember("close", sample.closeDelayMicros())
                                .build())
                .withMember("server_reading_late", sample.lateReading())
                .withMember("gc_count", sample.gcCount())
                .withMember("gc_millis", sample.gcMillis())
                .withMember("jit_millis", sample.jitMillis())
                .withMember("under_warmed", sample.underWarmed())
                .withMember("warmup",
                        Node.objectNodeBuilder()
                                .withMember("wall_seconds", round(sample.warmupSeconds(), 3))
                                .withMember("hit_cap", sample.warmupHitCap())
                                .build());
        if (sample.generatorCpuNanos() >= 0) {
            builder.withMember("loadgen_cpu_utilization",
                    round((double) sample.generatorCpuNanos() / sample.windowNanos() / plan.generatorCpuCount(), 4));
        }
        return builder.withMember("response_status", sample.status())
                .withMember("request_bytes", sample.requestBytes())
                .withMember("response_bytes", sample.responseBytes())
                .build();
    }

    /**
     * Everything measured for one (case, rate) pair.
     *
     * @param result what happened to the arrivals scheduled in the window
     * @param readings true if the server's counters were read at both edges of the window; false after an early
     *        stop, which never reaches the closing edge
     * @param serverObservedNanos the interval the server's CPU time was read over, between the middles of the two
     *        clock brackets it was read in. JIT and GC counters are read just after the CPU time at each edge
     *        and have no brackets of their own: the reading delays bound when they were read. All of them
     *        describe an interval of the process, not the window's arrivals, some of which complete after it
     * @param cpuReadBracketMicros the wider of the two brackets the CPU time was read in
     * @param overloadedSlices warmup slices in which more than the allowed share of arrivals was late or lost
     * @param settleSeconds how long the rate was offered between the collection and the window
     * @param settleHitCap true if arrivals were still waiting for connections when the window had to open
     */
    record RateSample(
            ServerCase benchmarkCase,
            long rate,
            int requestBytes,
            int responseBytes,
            int status,
            RateGenerator.Result result,
            boolean readings,
            long serverObservedNanos,
            long serverCpuNanos,
            long openDelayMicros,
            long closeDelayMicros,
            long jitMillis,
            long gcCount,
            long gcMillis,
            long cpuReadBracketMicros,
            double warmupSeconds,
            boolean warmupHitCap,
            int overloadedSlices,
            double settleSeconds,
            boolean settleHitCap) {

        /** Why the result says nothing about the server, or empty. Takes precedence over {@link #failures}. */
        List<String> problems(RateRules rules) {
            return rules.generatorProblems(result);
        }

        /** Why the server, with this connection pool, did not carry the rate, or empty. */
        List<String> failures(RateRules rules) {
            return rules.pointFailures(result);
        }

        boolean lateReading() {
            double limitMicros = result.windowNanos / 1e3 * LATE_READING_SHARE;
            return readings && (Math.abs(openDelayMicros) > limitMicros || Math.abs(closeDelayMicros) > limitMicros);
        }

        boolean underWarmed() {
            return readings && jitMillis * 1e6 / serverObservedNanos > UNDER_WARMED_JIT_SHARE;
        }
    }

    static ObjectNode rateBenchmark(RateSample sample, Pinning.Plan plan, RateRules rules) {
        var c = sample.benchmarkCase();
        RateGenerator.Result r = sample.result();
        List<String> problems = sample.problems(rules);
        List<String> failures = sample.failures(rules);
        var builder = Node.objectNodeBuilder()
                .withMember("id", ServerBenchmarkOptions.rateBenchmarkId(c.id(), sample.rate()))
                .withMember("case_id", c.id())
                .withMember("protocol", c.protocol().summaryName())
                .withMember("operation", c.operationName())
                .withMember("source", c.source().label())
                .withMember("load_model", OPEN_LOOP)
                .withMember("offered_rps", sample.rate())
                .withMember("connection_pool", r.connections)
                .withMember("generator_threads", r.threads)
                .withMember("workload_fingerprint", c.fingerprint())
                .withMember("pinned", plan.pinned())
                // An invalid result says nothing about the server. A failed point is a result: the server, with
                // this connection pool, did not carry the rate.
                .withMember("valid", problems.isEmpty())
                .withMember("invalid_reasons", Node.fromStrings(problems))
                .withMember("point_failed", !failures.isEmpty())
                .withMember("point_failure_reasons", Node.fromStrings(failures))
                // More than the declared share of arrivals waited for a connection. Not a failure: the wait is
                // inside their latency. It says the connection pool shaped this result.
                .withMember("pool_limited", rules.poolLimited(r))
                .withMember("stopped_early", r.stoppedEarly)
                .withMember("planned", r.planned)
                .withMember("scheduled", r.scheduled)
                .withMember("sent", r.sent)
                .withMember("completed", r.completed)
                .withMember("failed", r.failed)
                .withMember("timed_out", r.timedOut)
                .withMember("unsent", r.unsent())
                .withMember("unsent_reasons",
                        Node.objectNodeBuilder()
                                .withMember("queue_full", r.unsentQueueFull)
                                .withMember("expired_waiting", r.unsentExpired)
                                .withMember("cancelled_at_stop", r.cancelledWaiting)
                                .build())
                .withMember("outstanding_at_end", r.outstandingAtEnd)
                .withMember("not_offered", r.notOffered)
                .withMember("counts_add_up", r.conserved())
                .withMember("outstanding_at_window_close", r.outstandingAtClose)
                .withMember("waiting_at_window_close", r.waitingAtClose);
        int last = RateGenerator.ON_TIME_NANOS.length - 1;
        if (r.stoppedEarly) {
            // The window was not run to its end, so there are no fractions or percentiles of it. What is proved
            // is a range for the share of its planned arrivals that could have been on time.
            // The exact counts behind the bounds: lower = on time so far / planned, upper = (planned - misses) /
            // planned. A comparison uses these, not the rounded fractions.
            builder.withMember("misses", r.misses)
                    .withMember("on_time_count_so_far",
                            Node.objectNodeBuilder().withMember(ON_TIME_NAMES.get(last), r.onTime[last]).build())
                    .withMember("on_time_fraction_bounds",
                            Node.objectNodeBuilder()
                                    .withMember(ON_TIME_NAMES.get(last),
                                            Node.objectNodeBuilder()
                                                    // Rounded outward, so the printed range still contains
                                                    // the proved one.
                                                    .withMember("lower", Math.floor(r.onTimeFraction(last) * 1e6) / 1e6)
                                                    .withMember("upper", Math.ceil(r.onTimeUpperBound() * 1e6) / 1e6)
                                                    .build())
                                    .build());
        } else {
            var onTime = Node.objectNodeBuilder();
            var onTimeCounts = Node.objectNodeBuilder();
            for (int i = 0; i <= last; i++) {
                onTime.withMember(ON_TIME_NAMES.get(i), round(r.onTimeFraction(i), 6));
                onTimeCounts.withMember(ON_TIME_NAMES.get(i), r.onTime[i]);
            }
            // The fractions are rounded for reading. The counts, over planned, are exact.
            builder.withMember("on_time_fraction", onTime.build())
                    .withMember("on_time_count", onTimeCounts.build())
                    .withMember("latency_micros", percentiles(r.latency))
                    .withMember("service_latency_micros", percentiles(r.serviceLatency))
                    .withMember("achieved_rps", round(r.achievedRate(), 2));
        }
        if (sample.readings()) {
            builder.withMember("cpu_micros_per_request",
                    round(r.completed == 0 ? 0 : sample.serverCpuNanos() / 1e3 / r.completed, 3))
                    .withMember("server_cpu_utilization",
                            round((double) sample.serverCpuNanos() / sample.serverObservedNanos()
                                    / plan.serverCpuCount(), 4))
                    .withMember("server_cpu_seconds", round(sample.serverCpuNanos() / 1e9, 6))
                    .withMember("server_cpu_interval_seconds", round(sample.serverObservedNanos() / 1e9, 6))
                    .withMember("server_cpu_read_bracket_micros", sample.cpuReadBracketMicros())
                    .withMember("server_reading_delay_micros",
                            Node.objectNodeBuilder()
                                    .withMember("open", sample.openDelayMicros())
                                    .withMember("close", sample.closeDelayMicros())
                                    .build())
                    .withMember("server_reading_late", sample.lateReading())
                    .withMember("gc_count", sample.gcCount())
                    .withMember("gc_millis", sample.gcMillis())
                    .withMember("jit_millis", sample.jitMillis())
                    .withMember("under_warmed", sample.underWarmed());
        }
        var generator = Node.objectNodeBuilder()
                .withMember("schedule_delay_micros", tail(r.scheduleDelay))
                .withMember("receive_gap_micros", tail(r.receiveGap))
                .withMember("loop_gap_micros", tail(r.loopGap))
                .withMember("read_budget_exhausted", r.readBudgetExhausted)
                .withMember("max_read_passes", r.maxReadPasses)
                // The generator JVM's own collections, read from shortly before the window opened until just
                // after it closed, so one at an edge is counted, never missed; -1 if the window was stopped.
                .withMember("gc_count", r.gcCount)
                .withMember("gc_millis", r.gcMillis)
                // Loop gaps over a millisecond, all threads, and the first of them per thread with when each
                // began, to set against the generator JVM's log.
                .withMember("stall_count", r.stallCount)
                .withMember("stalls", stalls(r))
                .withMember("partial_writes", r.partialWrites)
                .withMember("max_write_micros", micros(r.maxWriteNanos))
                .withMember("announced_late", r.announcedLate);
        if (r.cpuNanos >= 0) {
            generator.withMember("cpu_utilization",
                    round((double) r.cpuNanos / r.windowNanos / plan.generatorCpuCount(), 4));
        }
        generator.withMember("threads", threads(r));
        return builder.withMember("generator", generator.build())
                .withMember("pool",
                        Node.objectNodeBuilder()
                                .withMember("wait_micros",
                                        Node.objectNodeBuilder()
                                                .withMember("p50", micros(r.poolWait.valueAtPercentile(50)))
                                                .withMember("p99", micros(r.poolWait.valueAtPercentile(99)))
                                                .withMember("max", micros(r.poolWait.max()))
                                                .build())
                                .withMember("total_wait_seconds",
                                        round(r.poolWait.mean() * r.poolWait.count() / 1e9, 6))
                                // Arrivals that gave up waiting, expired or cancelled, are not in wait_micros:
                                // their waits are cut short, so they are counted and totalled here instead.
                                .withMember("censored_waits",
                                        Node.objectNodeBuilder()
                                                .withMember("count", r.censoredWaits)
                                                .withMember("total_seconds", round(r.censoredWaitNanos / 1e9, 6))
                                                .withMember("max_micros", micros(r.maxCensoredWaitNanos))
                                                .build())
                                .withMember("queued_arrivals", r.queuedArrivals)
                                .withMember("exhausted_arrivals", r.exhaustedArrivals)
                                // Each thread's own highest, added up. The threads need not have peaked together.
                                .withMember("max_in_use_sum_of_thread_maxima", r.maxInUse)
                                .withMember("max_queue_depth", r.maxQueueDepth)
                                .withMember("replaced_connections", r.replacedConnections)
                                .withMember("max_out_of_service_sum_of_thread_maxima", r.maxOutOfService)
                                .build())
                .withMember("wall_seconds", round(r.windowNanos / 1e9, 6))
                .withMember("warmup",
                        Node.objectNodeBuilder()
                                .withMember("wall_seconds", round(sample.warmupSeconds(), 3))
                                .withMember("hit_cap", sample.warmupHitCap())
                                .withMember("overloaded_slices", sample.overloadedSlices())
                                .build())
                .withMember("settle",
                        Node.objectNodeBuilder()
                                .withMember("wall_seconds", round(sample.settleSeconds(), 3))
                                .withMember("hit_cap", sample.settleHitCap())
                                .build())
                .withMember("response_status", sample.status())
                .withMember("request_bytes", sample.requestBytes())
                .withMember("response_bytes", sample.responseBytes())
                .build();
    }

    static ArrayNode stalls(RateGenerator.Result r) {
        List<Node> stalls = new ArrayList<>();
        for (RateGenerator.Stall stall : r.stalls) {
            stalls.add(Node.objectNodeBuilder()
                    .withMember("thread", stall.thread())
                    .withMember("start_epoch_micros", stall.startEpochMicros())
                    .withMember("micros", micros(stall.nanos()))
                    .build());
        }
        return ArrayNode.fromNodes(stalls);
    }

    /** Each generator thread's part in a window. */
    static ArrayNode threads(RateGenerator.Result r) {
        List<Node> threads = new ArrayList<>();
        for (RateGenerator.ThreadSummary t : r.perThread) {
            threads.add(Node.objectNodeBuilder()
                    .withMember("planned", t.planned)
                    .withMember("connections", t.connections)
                    .withMember("schedule_delay_micros_p99", micros(t.scheduleDelayP99Nanos))
                    .withMember("schedule_delay_micros_max", micros(t.scheduleDelayMaxNanos))
                    .withMember("receive_gap_micros_p99", micros(t.receiveGapP99Nanos))
                    .withMember("receive_gap_micros_max", micros(t.receiveGapMaxNanos))
                    .withMember("loop_gap_micros_p99", micros(t.loopGapP99Nanos))
                    .withMember("loop_gap_micros_max", micros(t.loopGapMaxNanos))
                    .withMember("max_in_use", t.maxInUse)
                    .withMember("queued_arrivals", t.queuedArrivals)
                    .withMember("exhausted_arrivals", t.exhaustedArrivals)
                    .withMember("max_queue_depth", t.maxQueueDepth)
                    .build());
        }
        return ArrayNode.fromNodes(threads);
    }

    static ObjectNode percentiles(LatencyHistogram latency) {
        return Node.objectNodeBuilder()
                .withMember("avg", round(latency.mean() / 1e3, 1))
                .withMember("p50", micros(latency.valueAtPercentile(50)))
                .withMember("p90", micros(latency.valueAtPercentile(90)))
                .withMember("p99", micros(latency.valueAtPercentile(99)))
                .withMember("p999", micros(latency.valueAtPercentile(99.9)))
                .withMember("max", micros(latency.max()))
                .build();
    }

    static ObjectNode tail(LatencyHistogram histogram) {
        return Node.objectNodeBuilder()
                .withMember("p50", micros(histogram.valueAtPercentile(50)))
                .withMember("p99", micros(histogram.valueAtPercentile(99)))
                .withMember("p9999", micros(histogram.valueAtPercentile(99.99)))
                .withMember("max", micros(histogram.max()))
                .build();
    }

    /** The rules open-loop results were judged by, so a result says what judged it. */
    static ObjectNode rules(RateRules rules) {
        return Node.objectNodeBuilder()
                .withMember("generator_kept_schedule",
                        Node.objectNodeBuilder()
                                .withMember("schedule_delay_micros_p99_max", rules.scheduleDelayP99Nanos() / 1_000)
                                .withMember("schedule_delay_micros_p9999_max",
                                        rules.scheduleDelayP9999Nanos() / 1_000)
                                .withMember("receive_gap_micros_p99_max", rules.receiveGapP99Nanos() / 1_000)
                                .withMember("receive_gap_micros_p9999_max", rules.receiveGapP9999Nanos() / 1_000)
                                .withMember("loop_gap_micros_p99_of_time_max", rules.receiveGapP99Nanos() / 1_000)
                                .withMember("loop_gap_micros_p9999_of_time_max",
                                        rules.receiveGapP9999Nanos() / 1_000)
                                .withMember("note",
                                        "declared tolerances, not proof of an undistorted arrival stream; a result "
                                                + "outside them is invalid, which takes precedence over a failed "
                                                + "point")
                                .build())
                .withMember("point_fails",
                        Node.objectNodeBuilder()
                                .withMember("on_time_fraction_within_50ms_below", rules.minOnTimeFraction())
                                .withMember("any_arrival_unsent", true)
                                .build())
                .withMember("pool_limited",
                        Node.objectNodeBuilder()
                                .withMember("queued_arrivals_fraction_above", rules.poolLimitedFraction())
                                .withMember("note",
                                        "a flag, not a failure and never a reason to stop a window: the wait for "
                                                + "a connection is inside latency, which runs from the scheduled "
                                                + "time")
                                .build())
                .withMember("early_stop",
                        "when more than " + (1 - rules.minOnTimeFraction()) + " of the planned arrivals have "
                                + "certainly missed 50 ms, or an arrival is unsent")
                .build();
    }

    static ObjectNode metadata(
            ServerBenchmarkOptions options,
            ServerTarget target,
            Pinning.Plan plan,
            ObjectNode environment,
            Instant started,
            Instant finished,
            boolean backgroundJitDisabled,
            int benchmarkCount,
            List<ObjectNode> skippedCases,
            ObjectNode openLoop
    ) {
        var pinning = Node.objectNodeBuilder();
        Pinning.describe(plan).forEach((key, value) -> pinning.withMember(key, Node.from(String.valueOf(value))));
        var window = options.window();
        List<String> loadModels = new ArrayList<>();
        if (options.openLoop()) {
            loadModels.add(OPEN_LOOP);
        }
        if (options.closedLoop()) {
            loadModels.add(CLOSED_LOOP);
        }
        var builder = Node.objectNodeBuilder()
                .withMember("lang", "Java")
                .withMember("sdk", "smithy-java")
                .withMember("sdk_version", environment.expectStringMember("sdk_version").getValue())
                .withMember("side", "server")
                .withMember("load_models", Node.fromStrings(loadModels))
                .withMember("metric", METRIC)
                .withMember("measurement",
                        "completed requests per second at fixed closed-loop connection counts on pinned cores: "
                                + "requests whose response was fully read within a fixed wall-clock window, per "
                                + "second of that window; latency per request from just before the write to the "
                                + "response fully read, measured by the load generator, response checks excluded; "
                                + "CPU, JIT and GC of the server process, read when the generator signals that "
                                + "the window opens and closes; each signal carries the edge's wall-clock time, "
                                + "and server_reading_delay_micros is how long after it the reading was taken")
                .withMember("window", window.describe())
                .withMember("warmup_min_seconds", window.warmupMinSeconds())
                .withMember("warmup_max_seconds", window.warmupMaxSeconds())
                .withMember("measure_seconds", window.measureSeconds())
                .withMember("concurrency_levels",
                        ArrayNode.fromNodes(options.concurrency()
                                .stream()
                                .map(level -> (Node) Node.from(level))
                                .toList()))
                .withMember("pinned", plan.pinned())
                .withMember("pinning", pinning.build())
                .withMember("quick", options.quick())
                .withMember("background_jit_compilation_disabled", backgroundJitDisabled)
                .withMember("mode", options.mode())
                .withMember("target", target.name())
                .withMember("target_description", target.description())
                .withMember("load_generator", LoadGeneratorClient.DESCRIPTION)
                .withMember("load_generator_jvm_flags", Node.fromStrings(ServerBenchmark.generatorJvmFlags(options)))
                .withMember("handler", "returns an output built before measurement")
                // Results depend on what else ran in the same JVM, so a filtered run is not a full run.
                .withMember("selection",
                        Node.objectNodeBuilder()
                                .withMember("protocols",
                                        Node.fromStrings(options.protocols()
                                                .stream()
                                                .map(ServerProtocol::idPrefix)
                                                .toList()))
                                .withMember("filters", Node.fromStrings(options.filters()))
                                .build())
                .withMember("server_protocol_providers", serverProtocolProviders())
                .withMember("region", ServerProtocol.REGION)
                .withMember("instance", environment.expectStringMember("instance").getValue())
                .withMember("commit", environment.expectStringMember("commit").getValue())
                .withMember("branch", environment.expectStringMember("branch").getValue());
        if (options.injectSpinMicros() > 0 || options.injectLockSleepMicros() > 0) {
            builder.withMember("injected",
                    Node.objectNodeBuilder()
                            .withMember("spin_micros", options.injectSpinMicros())
                            .withMember("lock_sleep_micros", options.injectLockSleepMicros())
                            .build());
        }
        if (openLoop != null) {
            builder.withMember("open_loop", openLoop);
        }
        if (options.notes() != null) {
            builder.withMember("notes", options.notes());
        }
        return builder.withMember("run_started_utc", started.toString())
                .withMember("run_finished_utc", finished.toString())
                .withMember("run_duration_seconds", round(Duration.between(started, finished).toMillis() / 1000.0, 3))
                .withMember("benchmark_count", benchmarkCount)
                .withMember("skipped_cases", ArrayNode.fromNodes(skippedCases.toArray(new Node[0])))
                .withMember("environment", environment)
                .build();
    }

    /**
     * Records protocol providers because each request can incur failed claims from preceding providers.
     * Precision determines claim order. Order among providers with equal precision is unspecified.
     */
    static ArrayNode serverProtocolProviders() {
        List<Node> providers = new ArrayList<>();
        for (var provider : ServiceLoader.load(ServerProtocolProvider.class,
                ServerProtocolProvider.class.getClassLoader())) {
            providers.add(Node.objectNodeBuilder()
                    .withMember("protocol", provider.getProtocolId().toString())
                    .withMember("precision", provider.precision())
                    .withMember("provider", provider.getClass().getName())
                    .build());
        }
        providers.sort(Comparator.comparing(node -> node.expectObjectNode().expectStringMember("protocol").getValue()));
        return ArrayNode.fromNodes(providers);
    }

    static ObjectNode report(ObjectNode metadata, List<ObjectNode> benchmarks) {
        return Node.objectNodeBuilder()
                .withMember("schema", SCHEMA)
                .withMember("metadata", metadata)
                .withMember("benchmarks", ArrayNode.fromNodes(benchmarks.toArray(new Node[0])))
                .withMember("summary", summary(benchmarks))
                .build();
    }

    /**
     * Per protocol and connection count, and per connection count: the geometric mean of requests per second, and
     * for latency the median across benchmarks of each percentile. Latency is not averaged geometrically, and
     * nothing is combined across connection counts: they are different workloads.
     */
    static ObjectNode summary(List<ObjectNode> benchmarks) {
        List<ObjectNode> closed = new ArrayList<>();
        List<ObjectNode> open = new ArrayList<>();
        for (var benchmark : benchmarks) {
            (benchmark.expectStringMember("load_model").getValue().equals(OPEN_LOOP) ? open : closed).add(benchmark);
        }
        // Per mode. Nothing is combined across modes.
        var builder = Node.objectNodeBuilder();
        if (!open.isEmpty()) {
            builder.withMember(OPEN_LOOP, openLoopSummary(open));
        }
        if (!closed.isEmpty()) {
            builder.withMember(CLOSED_LOOP, closedLoopSummary(closed));
        }
        return builder.build();
    }

    /**
     * Counts of points by outcome and their ids. Rates are absolute and differ by case, so points are not
     * averaged: a point is read by itself.
     */
    static ObjectNode openLoopSummary(List<ObjectNode> benchmarks) {
        List<String> invalid = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        int passed = 0;
        int lateReadings = 0;
        int underWarmed = 0;
        for (var benchmark : benchmarks) {
            String id = benchmark.expectStringMember("id").getValue();
            if (!benchmark.expectBooleanMember("valid").getValue()) {
                invalid.add(id);
            } else if (benchmark.expectBooleanMember("point_failed").getValue()) {
                failed.add(id);
            } else {
                passed++;
            }
            lateReadings += benchmark.getBooleanMemberOrDefault("server_reading_late", false) ? 1 : 0;
            underWarmed += benchmark.getBooleanMemberOrDefault("under_warmed", false) ? 1 : 0;
        }
        return Node.objectNodeBuilder()
                .withMember("points", benchmarks.size())
                .withMember("passed", passed)
                .withMember("failed_points", Node.fromStrings(failed))
                .withMember("invalid_points", Node.fromStrings(invalid))
                .withMember("under_warmed_benchmarks", underWarmed)
                .withMember("late_reading_benchmarks", lateReadings)
                .build();
    }

    static ObjectNode closedLoopSummary(List<ObjectNode> benchmarks) {
        Map<String, List<ObjectNode>> byLevel = new LinkedHashMap<>();
        Map<String, List<ObjectNode>> byProtocolAndLevel = new LinkedHashMap<>();
        int underWarmed = 0;
        int lateReadings = 0;
        for (var benchmark : benchmarks) {
            String protocol = benchmark.expectStringMember("protocol").getValue();
            String level = "c" + benchmark.expectNumberMember("concurrency").getValue().intValue();
            byLevel.computeIfAbsent(level, k -> new ArrayList<>()).add(benchmark);
            byProtocolAndLevel.computeIfAbsent(protocol + "@" + level, k -> new ArrayList<>()).add(benchmark);
            underWarmed += benchmark.expectBooleanMember("under_warmed").getValue() ? 1 : 0;
            lateReadings += benchmark.expectBooleanMember("server_reading_late").getValue() ? 1 : 0;
        }
        return Node.objectNodeBuilder()
                .withMember("protocols_by_concurrency", groups(byProtocolAndLevel))
                .withMember("concurrency", groups(byLevel))
                .withMember("under_warmed_benchmarks", underWarmed)
                .withMember("late_reading_benchmarks", lateReadings)
                .build();
    }

    private static ObjectNode groups(Map<String, List<ObjectNode>> groups) {
        var builder = Node.objectNodeBuilder();
        groups.forEach((name, members) -> {
            var latency = Node.objectNodeBuilder();
            for (String percentile : PERCENTILES) {
                latency.withMember(percentile, median(members, percentile));
            }
            builder.withMember(name,
                    Node.objectNodeBuilder()
                            .withMember("requests_per_sec", geometricMean(members, "requests_per_sec"))
                            .withMember("cpu_micros_per_request", geometricMean(members, "cpu_micros_per_request"))
                            .withMember("latency_micros_median", latency.build())
                            .withMember("benchmark_count", members.size())
                            .build());
        });
        return builder.build();
    }

    private static double geometricMean(List<ObjectNode> benchmarks, String member) {
        if (benchmarks.isEmpty()) {
            return 0;
        }
        double logSum = 0;
        for (var benchmark : benchmarks) {
            logSum += Math.log(number(benchmark, member));
        }
        return round(Math.exp(logSum / benchmarks.size()), 2);
    }

    private static double median(List<ObjectNode> benchmarks, String percentile) {
        List<Double> values = new ArrayList<>();
        for (var benchmark : benchmarks) {
            values.add(number(benchmark.expectObjectMember("latency_micros"), percentile));
        }
        values.sort(null);
        int middle = values.size() / 2;
        return values.size() % 2 == 1 ? values.get(middle)
                : round((values.get(middle - 1) + values.get(middle)) / 2, 1);
    }

    static void write(ObjectNode report, Path path) {
        try {
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            Files.writeString(path, Node.prettyPrintJson(report) + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write " + path, e);
        }
    }

    static void printSummary(ObjectNode report, Path output, PrintStream out) {
        var metadata = report.expectObjectMember("metadata");
        var summary = report.expectObjectMember("summary");
        var environment = metadata.expectObjectMember("environment");
        out.println();
        out.printf(Locale.ROOT,
                "smithy-java server benchmark: %d benchmarks, target %s, mode %s, on %s, %s %s%s%s%n",
                metadata.expectNumberMember("benchmark_count").getValue().intValue(),
                metadata.expectStringMember("target").getValue(),
                metadata.expectStringMember("mode").getValue(),
                metadata.expectStringMember("instance").getValue(),
                environment.expectObjectMember("java").expectStringMember("vm_name").getValue(),
                environment.expectObjectMember("java").expectStringMember("version").getValue(),
                metadata.expectBooleanMember("background_jit_compilation_disabled").getValue()
                        ? " (-Xbatch)"
                        : " (WITHOUT -Xbatch)",
                metadata.expectBooleanMember("quick").getValue() ? " QUICK RUN, NOT COMPARABLE" : "");
        var pinning = metadata.expectObjectMember("pinning");
        if (metadata.expectBooleanMember("pinned").getValue()) {
            out.printf(Locale.ROOT,
                    "Pinned: server on %s physical cores (CPUs %s), load generator on CPUs %s%n",
                    pinning.expectStringMember("server_physical_cores").getValue(),
                    pinning.expectStringMember("server_cpus").getValue(),
                    pinning.expectStringMember("generator_cpus").getValue());
        } else {
            out.println("NOT PINNED: " + pinning.expectStringMember("unpinned_reason").getValue()
                    + ". Server and load generator share the host's CPUs; results are not comparable with pinned ones.");
        }
        metadata.getObjectMember("injected")
                .ifPresent(injected -> out.println("INJECTED HANDLER COST: " + Node.printJson(injected)));
        out.printf(Locale.ROOT,
                "smithy-java %s, commit %s%n",
                metadata.expectStringMember("sdk_version").getValue(),
                metadata.expectStringMember("commit").getValue());
        summary.getObjectMember(OPEN_LOOP).ifPresent(open -> printOpenLoop(open, metadata, out));
        summary.getObjectMember(CLOSED_LOOP).ifPresent(closed -> printClosedLoop(closed, out));
        var skipped = metadata.expectArrayMember("skipped_cases").getElements();
        if (!skipped.isEmpty()) {
            out.printf(Locale.ROOT, "Skipped cases (known failures of the target): %d%n", skipped.size());
            for (Node node : skipped) {
                out.println("  " + node.expectObjectNode().expectStringMember("case_id").getValue() + ": "
                        + node.expectObjectNode().expectStringMember("reason").getValue());
            }
        }
        out.println("Results: " + output.toAbsolutePath());
    }

    private static void printOpenLoop(ObjectNode open, ObjectNode metadata, PrintStream out) {
        var failed = open.expectArrayMember("failed_points").getElements();
        var invalid = open.expectArrayMember("invalid_points").getElements();
        out.println();
        out.printf(Locale.ROOT,
                "Open loop: %d point(s) at fixed rates: %d passed, %d failed, %d invalid%n",
                open.expectNumberMember("points").getValue().intValue(),
                open.expectNumberMember("passed").getValue().intValue(),
                failed.size(),
                invalid.size());
        for (Node id : failed) {
            out.println("  FAILED   " + id.expectStringNode().getValue()
                    + ": the server, with this connection pool, did not carry the rate");
        }
        for (Node id : invalid) {
            out.println("  INVALID  " + id.expectStringNode().getValue()
                    + ": the load generator did not do what was asked; this says nothing about the server");
        }
        metadata.getObjectMember("open_loop")
                .flatMap(node -> node.getObjectMember("generator_self_check"))
                .ifPresent(check -> out.println("Generator self-check: "
                        + (check.expectBooleanMember("passed").getValue() ? "passed" : "FAILED")));
        out.println("Each point is read by itself: on-time fractions and latency from the scheduled time are in "
                + "the results file. Points are not averaged.");
    }

    private static void printClosedLoop(ObjectNode closed, PrintStream out) {
        NumberFormat integers = NumberFormat.getIntegerInstance(Locale.US);
        out.println();
        out.printf(Locale.ROOT,
                "%-20s %12s %10s %9s %9s %9s %4s%n",
                "Group",
                "requests/s",
                "CPU us/req",
                "p50 us",
                "p99 us",
                "p99.9 us",
                "n");
        for (String section : List.of("protocols_by_concurrency", "concurrency")) {
            for (var entry : closed.expectObjectMember(section).getStringMap().entrySet()) {
                ObjectNode group = entry.getValue().expectObjectNode();
                ObjectNode latency = group.expectObjectMember("latency_micros_median");
                out.printf(Locale.ROOT,
                        "%-20s %12s %10.1f %9s %9s %9s %4d%n",
                        entry.getKey(),
                        integers.format(Math.round(number(group, "requests_per_sec"))),
                        number(group, "cpu_micros_per_request"),
                        integers.format(Math.round(number(latency, "p50"))),
                        integers.format(Math.round(number(latency, "p99"))),
                        integers.format(Math.round(number(latency, "p999"))),
                        group.expectNumberMember("benchmark_count").getValue().intValue());
            }
        }
        out.println("Closed loop: completed requests per second at each connection count (geometric means); "
                + "latencies are medians across benchmarks, for requests completed within the window. "
                + "Connection counts are not combined.");
        out.println();
        out.printf(Locale.ROOT,
                "Under-warmed benchmarks: %d%n",
                closed.expectNumberMember("under_warmed_benchmarks").getValue().intValue());
        int lateReadings = closed.expectNumberMember("late_reading_benchmarks").getValue().intValue();
        if (lateReadings > 0) {
            out.printf(Locale.ROOT,
                    "LATE READINGS: for %d benchmark(s) the server's CPU was read more than %.0f%% of the window after "
                            + "the window opened or closed, so their CPU figures do not cover the window. See "
                            + "server_reading_delay_micros.%n",
                    lateReadings,
                    LATE_READING_SHARE * 100);
        }
    }

    private static double micros(long nanos) {
        return round(nanos / 1e3, 1);
    }

    static double number(ObjectNode node, String member) {
        return node.expectNumberMember(member).getValue().doubleValue();
    }

    static double round(double value, int decimals) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return 0;
        }
        double scale = Math.pow(10, decimals);
        return Math.round(value * scale) / scale;
    }
}
