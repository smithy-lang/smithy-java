/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import java.io.IOException;
import java.lang.management.CompilationMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.text.NumberFormat;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.Logger;
import software.amazon.smithy.java.benchmarks.Environment;
import software.amazon.smithy.java.benchmarks.ProcessCpuTime;
import software.amazon.smithy.java.benchmarks.server.CaseClient.CheckedCall;
import software.amazon.smithy.java.benchmarks.server.ServerBenchmarkOptions.Window;
import software.amazon.smithy.java.benchmarks.server.loadgen.CannedResponder;
import software.amazon.smithy.java.benchmarks.server.loadgen.LatencyHistogram;
import software.amazon.smithy.java.benchmarks.server.loadgen.LoadGenerator;
import software.amazon.smithy.java.benchmarks.server.loadgen.LoadGenerator.RunResult;
import software.amazon.smithy.java.benchmarks.server.loadgen.LoadGenerator.WindowListener;
import software.amazon.smithy.java.benchmarks.server.loadgen.LoadGeneratorClient;
import software.amazon.smithy.java.benchmarks.server.loadgen.Pinning;
import software.amazon.smithy.java.benchmarks.server.loadgen.RateGenerator;
import software.amazon.smithy.java.benchmarks.server.loadgen.RateRules;
import software.amazon.smithy.java.benchmarks.server.loadgen.Wire;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.model.node.ArrayNode;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.node.ObjectNode;

/**
 * Measures complete server-side handling of one request: in an open loop, the share of requests offered at a
 * fixed rate that complete on time; in a closed loop, requests per second, latency and CPU per request.
 * The server under test runs in this JVM; the load generator runs in a child JVM. On Linux the server is pinned to
 * a fixed number of physical cores and the generator to the rest.
 */
public final class ServerBenchmark {

    private static final long SLICE_NANOS = 1_000_000_000L;
    private static final CompilationMXBean COMPILATION = ManagementFactory.getCompilationMXBean();
    private static final List<GarbageCollectorMXBean> COLLECTORS = ManagementFactory.getGarbageCollectorMXBeans();

    private ServerBenchmark() {}

    public static void main(String[] args) throws Exception {
        ServerBenchmarkOptions options;
        try {
            options = ServerBenchmarkOptions.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("error: " + e.getMessage());
            System.err.println();
            System.err.print(ServerBenchmarkOptions.usage());
            System.exit(2);
            return;
        }
        if (options.help()) {
            System.out.print(ServerBenchmarkOptions.usage());
            return;
        }

        quietLogging();
        if (options.proposeRates() != null) {
            ObjectNode result = Node.parse(Files.readString(options.proposeRates())).expectObjectNode();
            ObjectNode proposed = RateTable.propose(result, options.proposeRates().getFileName().toString());
            ServerRunReport.write(proposed, options.output());
            System.out.println("Proposed rate table for "
                    + proposed.expectObjectMember("rates").getMembers().size() + " case(s): "
                    + options.output().toAbsolutePath());
            System.out.println("Check it, give it an id, and put it at src/main/resources/software/amazon/smithy/"
                    + "java/benchmarks/server/" + RateTable.RESOURCE + " to use it.");
            return;
        }
        List<String> caseIds = options.selectCaseIds();
        if (options.list()) {
            int count = 0;
            RateTable table = RateTable.load();
            for (String id : caseIds) {
                if (options.openLoop()) {
                    for (long rate : pointRates(options, table, id)) {
                        System.out.println(ServerBenchmarkOptions.rateBenchmarkId(id, rate));
                        count++;
                    }
                }
                for (int concurrency : options.closedLoop() ? options.concurrency() : List.<Integer>of()) {
                    System.out.println(ServerBenchmarkOptions.benchmarkId(id, concurrency));
                    count++;
                }
            }
            System.out.println(count + " benchmark(s)");
            return;
        }
        if (caseIds.isEmpty()) {
            System.err.println("No benchmarks match the given --protocol / --filter.");
            System.exit(2);
            return;
        }
        Pinning.Plan plan;
        try {
            // On Linux this starts the benchmark again on the server's CPUs and does not return here.
            plan = Pinning.establish(options.serverCores(), ServerBenchmark.class, args);
        } catch (IllegalStateException e) {
            System.err.println("error: " + e.getMessage());
            System.exit(2);
            return;
        }
        System.exit(run(options, caseIds, plan));
    }

    /** The server under test, the address it listens on now, and the clients bound to that address. */
    private static final class Serving implements AutoCloseable {
        private final ServerTarget target;
        private final CurrentCase current;
        private final Wire wire;
        private final Map<ServerProtocol, CaseClient> clients = new EnumMap<>(ServerProtocol.class);
        private InetSocketAddress address;
        private int restarts;

        Serving(ServerTarget target, CurrentCase current) throws Exception {
            this(target, current, Wire.HTTP);
        }

        Serving(ServerTarget target, CurrentCase current, Wire wire) throws Exception {
            this.target = target;
            this.current = current;
            this.wire = wire;
            this.address = target.start(ServerDataPlaneService.create(current));
        }

        InetSocketAddress address() {
            return address;
        }

        CaseClient client(String caseId) {
            return clients.computeIfAbsent(ServerProtocol.forBenchmarkId(caseId),
                    protocol -> new CaseClient(protocol, address, wire));
        }

        /**
         * Replaces the server with a new one on a new port. A failed open-loop point leaves the server with a
         * backlog that the next point must not inherit. Requests carry the port, so cases are built again.
         */
        void restart() throws Exception {
            closeClients();
            address = target.start(ServerDataPlaneService.create(current));
            restarts++;
        }

        private void closeClients() {
            clients.values().forEach(CaseClient::close);
            clients.clear();
        }

        @Override
        public void close() {
            closeClients();
        }
    }

    /** A case that has passed its checked call against the server as it is now. */
    private record Checked(ServerCase benchmarkCase, CheckedCall call) {

        static Checked of(String caseId, Serving serving) {
            CaseClient client = serving.client(caseId);
            ServerCase benchmarkCase = ServerCases.build(caseId, client);
            return new Checked(benchmarkCase, checkedCall(benchmarkCase, client, serving.current));
        }
    }

    static int run(ServerBenchmarkOptions options, List<String> caseIds, Pinning.Plan plan) throws Exception {
        var integers = NumberFormat.getIntegerInstance(Locale.US);
        Instant started = Instant.now();
        List<ObjectNode> results = new ArrayList<>();
        List<ObjectNode> skipped = new ArrayList<>();
        List<String> withoutRates = new ArrayList<>();
        var current = new CurrentCase(options.injectSpinMicros() * 1_000, options.injectLockSleepMicros() * 1_000);
        RateTable table = RateTable.load();
        RateRules rules = RateRules.STANDARD;
        int total = 0;
        for (String caseId : caseIds) {
            total += (options.closedLoop() ? options.concurrency().size() : 0)
                    + (options.openLoop() ? pointRates(options, table, caseId).size() : 0);
        }

        try (ServerTarget target = ServerTarget.create(options.target(), options.wire());
                LoadGeneratorClient generator = LoadGeneratorClient.launch(
                        generatorJvmFlags(options),
                        plan.generatorCommandPrefix());
                Serving serving = new Serving(target, current, options.wire())) {
            generator.wire(options.wire());
            System.err.println("target: " + target.name() + ", " + target.description());
            System.err.println(plan.pinned()
                    ? "pinned: server on CPUs " + plan.serverCpus() + " (" + plan.serverCores()
                            + " physical cores), load generator on CPUs " + plan.generatorCpus()
                    : "NOT PINNED: " + plan.unpinnedReason());
            String instanceType = Environment.instanceType(options.instanceType());

            ObjectNode selfCheck = null;
            if (options.openLoop() && options.selfCheck()) {
                try {
                    selfCheck = selfCheck(options, caseIds, table, rules, serving, generator, plan);
                } catch (Throwable t) {
                    return failed("generator self-check", t);
                }
            }

            int index = 0;
            for (String caseId : caseIds) {
                List<Long> rates = options.openLoop() ? pointRates(options, table, caseId) : List.of();
                int points = (options.closedLoop() ? options.concurrency().size() : 0) + rates.size();
                if (options.openLoop() && rates.isEmpty()) {
                    withoutRates.add(caseId);
                }
                Checked checked;
                try {
                    checked = Checked.of(caseId, serving);
                } catch (Throwable t) {
                    String reason = target.knownFailures().get(caseId);
                    if (reason == null) {
                        return failed(caseId, t);
                    }
                    index += points;
                    System.err.printf(Locale.ROOT,
                            "[skipped] %s: known failure of %s: %s (%s)%n",
                            caseId,
                            target.name(),
                            reason,
                            t);
                    skipped.add(Node.objectNodeBuilder()
                            .withMember("case_id", caseId)
                            .withMember("reason", reason)
                            .withMember("failure", String.valueOf(t))
                            .build());
                    continue;
                }

                // Rates first is the primary benchmark, but a failed point costs a server restart, so the closed
                // loop runs first on the server it has always run on.
                if (options.closedLoop()) {
                    for (int concurrency : options.concurrency()) {
                        index++;
                        String id = ServerBenchmarkOptions.benchmarkId(caseId, concurrency);
                        System.err.printf(Locale.ROOT, "[%d/%d] %s ... ", index, total, id);
                        System.err.flush();

                        ServerRunReport.Sample sample;
                        try {
                            CheckedCall call = checked.call();
                            generator.prepare(serving.address(),
                                    concurrency,
                                    call.requestBytes(),
                                    call.response().status(),
                                    call.headRequest(),
                                    call.response().body().length);
                            sample = measure(generator,
                                    options.window(),
                                    checked.benchmarkCase(),
                                    concurrency,
                                    call);
                        } catch (Throwable t) {
                            return failed(id, t);
                        }
                        results.add(ServerRunReport.benchmark(sample, plan));
                        LatencyHistogram latency = sample.latency();
                        double utilization = sample.serverCpuUtilization(plan);
                        System.err.printf(Locale.ROOT,
                                "%s requests/s, p50 %s us, p99 %s us, p99.9 %s us, %.1f CPU us/request, server CPU "
                                        + "%.0f%%  (%s requests in %.1f s, warmup %.1f s%s, jit %d ms%s)%n",
                                integers.format(Math.round(sample.requestsPerSecond())),
                                integers.format(latency.valueAtPercentile(50) / 1_000),
                                integers.format(latency.valueAtPercentile(99) / 1_000),
                                integers.format(latency.valueAtPercentile(99.9) / 1_000),
                                sample.cpuMicrosPerRequest(),
                                utilization * 100,
                                integers.format(sample.requests()),
                                sample.windowNanos() / 1e9,
                                sample.warmupSeconds(),
                                sample.warmupHitCap() ? " (cap)" : "",
                                sample.jitMillis(),
                                sample.underWarmed() ? ", UNDER-WARMED" : "");
                    }
                }

                for (long rate : rates) {
                    index++;
                    String id = ServerBenchmarkOptions.rateBenchmarkId(caseId, rate);
                    System.err.printf(Locale.ROOT, "[%d/%d] %s ... ", index, total, id);
                    System.err.flush();

                    ServerRunReport.RateSample sample;
                    try {
                        sample = measureRate(generator,
                                options.window(),
                                checked.benchmarkCase(),
                                rate,
                                options.pool(),
                                options.generatorThreads(),
                                serving.address(),
                                checked.call(),
                                rules);
                    } catch (Throwable t) {
                        return failed(id, t);
                    }
                    results.add(ServerRunReport.rateBenchmark(sample, plan, rules));
                    System.err.println(describe(sample, rules, integers));
                    if (!sample.failures(rules).isEmpty()) {
                        // A failed point is a result. What it leaves behind in the server is not the next
                        // point's business.
                        try {
                            serving.restart();
                            checked = Checked.of(caseId, serving);
                        } catch (Throwable t) {
                            return failed(id + " (restarting the server after a failed point)", t);
                        }
                    }
                }
            }

            var environment = Environment.capture(instanceType);
            ObjectNode openLoop = null;
            if (options.openLoop()) {
                var builder = Node.objectNodeBuilder()
                        .withMember("measurement",
                                "requests offered at a fixed rate on a schedule that depends only on an epoch and "
                                        + "a sequence number; every arrival scheduled in the window is followed to "
                                        + "its outcome, also after the window closes, and all of them are the "
                                        + "denominator; latency_micros runs from an arrival's scheduled time to "
                                        + "its response fully read and service_latency_micros from the first "
                                        + "write attempt, both observed by the client; server CPU, JIT and GC are "
                                        + "counter differences of the process over the interval between the "
                                        + "window's edges, not costs of the window's arrivals")
                        .withMember("window", options.window().describeOpenLoop())
                        .withMember("connection_pool", options.pool())
                        .withMember("generator_threads", options.generatorThreads())
                        .withMember("pool_partitioning",
                                "connection i belongs to generator thread i mod " + options.generatorThreads()
                                        + "; an arrival can only use its own thread's connections, so this is "
                                        + options.generatorThreads() + " pools, not one")
                        .withMember("rate_table",
                                Node.objectNodeBuilder()
                                        .withMember("id", table.id())
                                        .withMember("sha256", table.sha256())
                                        .withMember("overridden_by_rates_option", options.rates() != null)
                                        .build())
                        .withMember("on_time_deadlines_millis",
                                ArrayNode.fromNodes(Arrays.stream(RateGenerator.ON_TIME_NANOS)
                                        .mapToObj(nanos -> (Node) Node.from(nanos / 1_000_000))
                                        .toList()))
                        .withMember("request_timeout_seconds", RateGenerator.DEFAULT_TIMEOUT_NANOS / 1e9)
                        .withMember("waiting_capacity_per_thread", RateGenerator.DEFAULT_WAITING_CAPACITY)
                        .withMember("rules", ServerRunReport.rules(rules))
                        .withMember("load_generator", LoadGeneratorClient.RATE_DESCRIPTION)
                        .withMember("server_restarts_after_failed_points", serving.restarts)
                        .withMember("cases_without_rates", Node.fromStrings(withoutRates));
                if (selfCheck != null) {
                    builder.withMember("generator_self_check", selfCheck);
                }
                openLoop = builder.build();
            }
            var metadata = ServerRunReport.metadata(
                    options,
                    target,
                    plan,
                    environment,
                    started,
                    Instant.now(),
                    hasXbatch(),
                    results.size(),
                    skipped,
                    openLoop);
            var report = ServerRunReport.report(metadata, results);
            ServerRunReport.write(report, options.output());
            ServerRunReport.printSummary(report, options.output(), System.out);
            if (!withoutRates.isEmpty()) {
                System.out.println("No rates in the rate table, so no open-loop points, for " + withoutRates.size()
                        + " case(s): " + String.join(", ", withoutRates));
            }
            return 0;
        }
    }

    static List<String> generatorJvmFlags(ServerBenchmarkOptions options) {
        List<String> flags = new ArrayList<>(options.wire() == Wire.HTTP
                ? LoadGeneratorClient.DEFAULT_JVM_FLAGS
                : LoadGeneratorClient.LARGE_HEAP_JVM_FLAGS);
        if (options.logGeneratorJvm()) {
            flags.addAll(LoadGeneratorClient.JVM_LOG_FLAGS);
        }
        flags.addAll(options.generatorJvmFlags());
        return flags;
    }

    /** The rates a case has: from the command line or the rate table. */
    static List<Long> rates(ServerBenchmarkOptions options, RateTable table, String caseId) {
        return options.rates() != null ? options.rates() : table.rates(caseId);
    }

    /** The rates of a case that this run measures: all it has, or those named by {@code --points}. */
    static List<Long> pointRates(ServerBenchmarkOptions options, RateTable table, String caseId) {
        List<Long> rates = rates(options, table, caseId);
        if (options.points() == null) {
            return rates;
        }
        return rates.stream()
                .filter(rate -> options.points().contains(ServerBenchmarkOptions.rateBenchmarkId(caseId, rate)))
                .toList();
    }

    private static String describe(ServerRunReport.RateSample sample, RateRules rules, NumberFormat integers) {
        RateGenerator.Result r = sample.result();
        List<String> problems = sample.problems(rules);
        List<String> failures = sample.failures(rules);
        var text = new StringBuilder();
        if (!problems.isEmpty()) {
            text.append("INVALID (").append(String.join("; ", problems)).append("): ");
        } else if (!failures.isEmpty()) {
            text.append("FAILED (").append(String.join("; ", failures)).append("): ");
        }
        if (rules.poolLimited(r)) {
            text.append("POOL-LIMITED: ");
        }
        if (r.stoppedEarly) {
            text.append(String.format(Locale.ROOT,
                    "stopped after %s of %s planned arrivals, %s missed 50 ms",
                    integers.format(r.scheduled),
                    integers.format(r.planned),
                    integers.format(r.misses)));
        } else {
            text.append(String.format(Locale.ROOT,
                    "on time within 1/5/10/50 ms: %.2f%% %.2f%% %.2f%% %.2f%%, p99 %s us, p99.9 %s us from "
                            + "schedule, %s of %s completed",
                    r.onTimeFraction(0) * 100,
                    r.onTimeFraction(1) * 100,
                    r.onTimeFraction(2) * 100,
                    r.onTimeFraction(3) * 100,
                    integers.format(r.latency.valueAtPercentile(99) / 1_000),
                    integers.format(r.latency.valueAtPercentile(99.9) / 1_000),
                    integers.format(r.completed),
                    integers.format(r.planned)));
        }
        text.append(String.format(Locale.ROOT,
                "  (schedule delay p99 %s us, receive gap p99 %s us, loop gap p99 of time %s us, pool in use at "
                        + "most %d summed over threads, %s waited for a connection, warmup %.1f s%s)",
                integers.format(r.scheduleDelay.valueAtPercentile(99) / 1_000),
                integers.format(r.receiveGap.valueAtPercentile(99) / 1_000),
                integers.format(r.loopGap.valueAtPercentile(99) / 1_000),
                r.maxInUse,
                integers.format(r.queuedArrivals),
                sample.warmupSeconds(),
                sample.warmupHitCap() ? " (cap)" : ""));
        return text.toString();
    }

    /** The server's clock and JIT time at an edge the generator marks, and how late the reading was. */
    static final class EdgeClock implements RateGenerator.EdgeListener {
        long nanos;
        long jitMillis;
        long delayMicros;

        @Override
        public void edge(long edgeEpochMicros) {
            nanos = System.nanoTime();
            jitMillis = ServerBenchmark.jitMillis();
            // Taken after the reading, so it bounds when the counter was read.
            delayMicros = LoadGenerator.epochMicros() - edgeEpochMicros;
        }
    }

    /**
     * True if the slice between two edges shows the JIT compiler at rest and the server keeping up: both edges
     * were read on time, compilation took less than {@link Window#QUIET_JIT_SHARE} of the slice, and no more than
     * {@link Window#OVERLOADED_SLICE_SHARE} of its arrivals were late or lost with none left waiting.
     */
    static boolean quietSlice(EdgeClock from, EdgeClock to, boolean overloaded) {
        double limitMicros = SLICE_NANOS / 1e3 * ServerRunReport.LATE_READING_SHARE;
        if (Math.abs(from.delayMicros) > limitMicros || Math.abs(to.delayMicros) > limitMicros) {
            return false;
        }
        return !overloaded && (to.jitMillis - from.jitMillis) * 1e6 / SLICE_NANOS < Window.QUIET_JIT_SHARE;
    }

    /** True if, between two edges, too many arrivals were late or lost, or arrivals are waiting at the second. */
    static boolean overloaded(RateGenerator.Progress from, RateGenerator.Progress to) {
        long arrivals = to.arrivals - from.arrivals;
        long bad = (to.late - from.late) + (to.lost - from.lost);
        return to.waitingNow > 0 || bad > Window.OVERLOADED_SLICE_SHARE * arrivals;
    }

    /**
     * One open-loop point. Offers the rate and warms up under it; stops, drains and collects garbage; offers the
     * rate again on a new schedule until nothing waits for a connection; then follows every arrival scheduled in
     * the window to its outcome.
     */
    static ServerRunReport.RateSample measureRate(
            LoadGeneratorClient generator,
            Window window,
            ServerCase benchmarkCase,
            long rate,
            int pool,
            int threads,
            InetSocketAddress address,
            CheckedCall checked,
            RateRules rules
    ) throws IOException {
        generator.ratePrepare(address,
                pool,
                threads,
                checked.requestBytes(),
                checked.response().status(),
                checked.headRequest(),
                checked.response().body().length);
        generator.rateBegin(rate);
        // Warmup slices are the intervals between evenly spaced edges on the running load. An edge does not
        // wait for anything, so the slices have no gaps in which compilation could go unseen.
        var from = new EdgeClock();
        RateGenerator.Progress before = generator.rateEdge(0, from);
        int slices = 0;
        int quiet = 0;
        int overloadedSlices = 0;
        boolean hitCap = false;
        double warmupSeconds;
        while (true) {
            var to = new EdgeClock();
            RateGenerator.Progress after = generator.rateEdge(SLICE_NANOS, to);
            boolean overloaded = overloaded(before, after);
            overloadedSlices += overloaded ? 1 : 0;
            quiet = quietSlice(from, to, overloaded) ? quiet + 1 : 0;
            // The edges are exactly a second apart, whenever this process came to read its clock at them.
            long elapsed = ++slices * SLICE_NANOS;
            from = to;
            before = after;
            if (elapsed >= window.warmupMinSeconds() * SLICE_NANOS && quiet >= window.quietSlices()) {
                warmupSeconds = elapsed / 1e9;
                break;
            }
            if (elapsed >= window.warmupMaxSeconds() * SLICE_NANOS) {
                hitCap = true;
                warmupSeconds = elapsed / 1e9;
                break;
            }
        }
        // A full collection under load would start the window with a backlog, so the load stops for it. The
        // generator collects too, so that none of its own collections falls into the window.
        generator.rateEnd();
        System.gc();
        generator.collectGarbage();
        generator.rateBegin(rate);
        // One second is the least, not evidence of anything: go on while arrivals wait for connections.
        var settleFrom = new EdgeClock();
        before = generator.rateEdge(0, settleFrom);
        double settleSeconds = 0;
        boolean settleHitCap = false;
        for (int second = 1;; second++) {
            RateGenerator.Progress after = generator.rateEdge(SLICE_NANOS, new EdgeClock());
            settleSeconds = second;
            // Nothing waiting at the edge, and few enough had to wait during the second. Some always do: a server
            // pause of a millisecond fills a thread's connections at these rates.
            boolean settled = after.waitingNow == 0
                    && after.queued - before.queued <= Window.OVERLOADED_SLICE_SHARE
                            * (after.arrivals - before.arrivals);
            before = after;
            if (second >= window.settleMinSeconds() && settled) {
                break;
            }
            if (second >= window.settleMaxSeconds()) {
                settleHitCap = true;
                break;
            }
        }

        var clock = new WindowClock();
        RateGenerator.Result result =
                generator.rateWindow(window.measureSeconds() * SLICE_NANOS, clock, rules.stopRule());
        if (!result.stoppedEarly) {
            generator.rateEnd();
        }
        boolean readings = clock.complete();
        return new ServerRunReport.RateSample(
                benchmarkCase,
                rate,
                checked.requestBytes().length,
                checked.response().body().length,
                checked.response().status(),
                result,
                readings,
                readings ? clock.observedNanos() : 0,
                readings ? clock.cpuNanos() : 0,
                readings ? clock.openDelayMicros() : 0,
                readings ? clock.closeDelayMicros() : 0,
                readings ? clock.jitMillis() : 0,
                readings ? clock.gcCount() : 0,
                readings ? clock.gcMillis() : 0,
                readings ? clock.cpuReadBracketMicros() : 0,
                warmupSeconds,
                hitCap,
                overloadedSlices,
                settleSeconds,
                settleHitCap);
    }

    /** How far above a case's highest rate the generator must keep its schedule against a server doing no work. */
    static final double SELF_CHECK_MARGIN = 1.5;

    /**
     * Runs the generator against a server that does no work, with the real request and a canned response of the
     * real size, for the selected case with the smallest response and the one with the largest, at
     * {@link #SELF_CHECK_MARGIN} times each case's highest rate. Same pool, threads, pinning and window as the
     * benchmark. It passes if nothing was unsent, no arrival found the pool exhausted, the counts add up and the
     * generator stayed within its tolerances. It also reports the latency observed with the canned responder.
     */
    static ObjectNode selfCheck(
            ServerBenchmarkOptions options,
            List<String> caseIds,
            RateTable table,
            RateRules rules,
            Serving serving,
            LoadGeneratorClient generator,
            Pinning.Plan plan
    ) throws Exception {
        Checked smallest = null;
        Checked largest = null;
        for (String caseId : caseIds) {
            if (rates(options, table, caseId).isEmpty()) {
                continue;
            }
            Checked checked;
            try {
                checked = Checked.of(caseId, serving);
            } catch (RuntimeException e) {
                // The case's own turn decides whether that is a known failure.
                continue;
            }
            int size = checked.call().response().body().length;
            if (smallest == null || size < smallest.call().response().body().length) {
                smallest = checked;
            }
            if (largest == null || size > largest.call().response().body().length) {
                largest = checked;
            }
        }
        List<Checked> chosen = new ArrayList<>();
        if (smallest != null) {
            chosen.add(smallest);
            if (largest != smallest) {
                chosen.add(largest);
            }
        }
        List<Node> checks = new ArrayList<>();
        boolean passed = !chosen.isEmpty();
        int responderThreads = Math.min(Runtime.getRuntime().availableProcessors(), 32);
        try (var responder = new CannedResponder(responderThreads)) {
            for (Checked checked : chosen) {
                String caseId = checked.benchmarkCase().id();
                CheckedCall call = checked.call();
                List<Long> rates = rates(options, table, caseId);
                long rate = Math.round(SELF_CHECK_MARGIN * Collections.max(rates));
                System.err.printf(Locale.ROOT, "[self-check] %s at %d requests/s ... ", caseId, rate);
                System.err.flush();
                responder.answer(call.requestBytes().length, CannedResponder.responseBytes(call.response()));
                generator.ratePrepare(responder.address(),
                        options.pool(),
                        options.generatorThreads(),
                        call.requestBytes(),
                        call.response().status(),
                        call.headRequest(),
                        call.response().body().length);
                generator.rateBegin(rate);
                generator.rateEdge(0, new EdgeClock());
                for (int second = 0; second < options.window().warmupMinSeconds(); second++) {
                    generator.rateEdge(SLICE_NANOS, new EdgeClock());
                }
                // As for a point: stop, let both JVMs collect, start again on a new schedule and settle.
                generator.rateEnd();
                System.gc();
                generator.collectGarbage();
                generator.rateBegin(rate);
                generator.rateEdge(0, new EdgeClock());
                for (int second = 0; second < options.window().settleMinSeconds(); second++) {
                    generator.rateEdge(SLICE_NANOS, new EdgeClock());
                }
                RateGenerator.Result r = generator.rateWindow(options.window().measureSeconds() * SLICE_NANOS,
                        WindowListener.NONE,
                        RateGenerator.StopRule.NEVER);
                generator.rateEnd();

                List<String> problems = new ArrayList<>(rules.generatorProblems(r));
                if (r.unsent() > 0) {
                    problems.add(r.unsent() + " arrivals could not be sent");
                }
                if (r.exhaustedArrivals > 0) {
                    problems.add(r.exhaustedArrivals + " arrivals found the connection pool exhausted");
                }
                if (r.completed != r.planned) {
                    problems.add((r.planned - r.completed) + " arrivals did not complete");
                }
                passed &= problems.isEmpty();
                System.err.println((problems.isEmpty() ? "passed" : "FAILED: " + String.join("; ", problems))
                        + String.format(Locale.ROOT,
                                "  (schedule delay p99 %d us, receive gap p99 %d us, loop gap p99 of time %d us, "
                                        + "canned-response latency p50 %d us p99 %d us)",
                                r.scheduleDelay.valueAtPercentile(99) / 1_000,
                                r.receiveGap.valueAtPercentile(99) / 1_000,
                                r.loopGap.valueAtPercentile(99) / 1_000,
                                r.serviceLatency.valueAtPercentile(50) / 1_000,
                                r.serviceLatency.valueAtPercentile(99) / 1_000));
                var check = Node.objectNodeBuilder()
                        .withMember("case_id", caseId)
                        .withMember("request_bytes", call.requestBytes().length)
                        .withMember("response_bytes", call.response().body().length)
                        .withMember("offered_rps", rate)
                        .withMember("passed", problems.isEmpty())
                        .withMember("problems", Node.fromStrings(problems))
                        .withMember("planned", r.planned)
                        .withMember("completed", r.completed)
                        .withMember("queued_arrivals", r.queuedArrivals)
                        .withMember("max_in_use_sum_of_thread_maxima", r.maxInUse)
                        .withMember("schedule_delay_micros", ServerRunReport.tail(r.scheduleDelay))
                        .withMember("receive_gap_micros", ServerRunReport.tail(r.receiveGap))
                        .withMember("loop_gap_micros", ServerRunReport.tail(r.loopGap))
                        .withMember("generator_gc_count", r.gcCount)
                        .withMember("generator_gc_millis", r.gcMillis)
                        .withMember("stall_count", r.stallCount)
                        .withMember("stalls", ServerRunReport.stalls(r))
                        .withMember("generator_threads", ServerRunReport.threads(r))
                        // What this generator observed with the canned responder, whose own socket and
                        // scheduling costs are in it. It is a baseline to know about, not a lower bound on what
                        // can be observed, and not to be subtracted from anything.
                        .withMember("canned_response_latency_micros", ServerRunReport.percentiles(r.serviceLatency))
                        .withMember("latency_from_schedule_micros", ServerRunReport.percentiles(r.latency));
                if (r.cpuNanos >= 0) {
                    check.withMember("generator_cpu_utilization",
                            ServerRunReport.round((double) r.cpuNanos / r.windowNanos / plan.generatorCpuCount(), 4));
                }
                checks.add(check.build());
            }
        }
        if (!passed) {
            System.err.println("GENERATOR SELF-CHECK FAILED: the load generator cannot be trusted at these rates "
                    + "on this host with " + options.generatorThreads() + " threads.");
        }
        return Node.objectNodeBuilder()
                .withMember("passed", passed)
                .withMember("margin", SELF_CHECK_MARGIN)
                .withMember("covers",
                        "the selected cases with the smallest and the largest response, each at the margin times "
                                + "its highest rate, real request and canned response of the real size, same pool, "
                                + "threads and pinning; not other response sizes, framing or batching, not "
                                + "whether the responder had headroom, and not interference from a real server "
                                + "sharing the host")
                .withMember("responder", "CannedResponder, " + responderThreads + " threads in the harness JVM")
                .withMember("checks", ArrayNode.fromNodes(checks))
                .build();
    }

    /**
     * Warms up, then measures one fixed wall-clock window. The generator is already prepared for the case and
     * level. Warmup runs in one-second slices so compiler activity can be watched: throughput can look stable
     * before the optimizing compiler has installed its code.
     */
    static ServerRunReport.Sample measure(
            LoadGeneratorClient generator,
            Window window,
            ServerCase benchmarkCase,
            int concurrency,
            CheckedCall checked
    ) throws IOException {
        long warmupStart = System.nanoTime();
        long minNanos = window.warmupMinSeconds() * SLICE_NANOS;
        long maxNanos = window.warmupMaxSeconds() * SLICE_NANOS;
        int quiet = 0;
        boolean hitCap = false;
        while (true) {
            // JIT time is read at the slice's own edges, so every slice is the same length and compilation
            // while the generator drains and replies belongs to no slice.
            var slice = new WindowClock();
            generator.runFor(SLICE_NANOS, slice);
            quiet = quietSlice(slice, SLICE_NANOS) ? quiet + 1 : 0;
            long elapsed = System.nanoTime() - warmupStart;
            if (elapsed >= minNanos && quiet >= window.quietSlices()) {
                break;
            }
            if (elapsed >= maxNanos) {
                hitCap = true;
                break;
            }
        }
        double warmupSeconds = (System.nanoTime() - warmupStart) / 1e9;
        System.gc();

        // Server CPU, then JIT and GC, are read when the generator says its window opens and again when it says
        // the window's time is up, before it gathers results and replies.
        var clock = new WindowClock();
        RunResult result = generator.runFor(window.measureSeconds() * SLICE_NANOS, clock);
        if (result.completed() == 0) {
            throw new IOException("No request completed in the measurement window");
        }
        return new ServerRunReport.Sample(
                benchmarkCase,
                concurrency,
                checked.requestBytes().length,
                checked.response().body().length,
                checked.response().status(),
                result.completed(),
                result.wallNanos(),
                result.latency(),
                clock.observedNanos(),
                clock.cpuNanos(),
                result.cpuNanos(),
                clock.openDelayMicros(),
                clock.closeDelayMicros(),
                clock.jitMillis(),
                clock.gcCount(),
                clock.gcMillis(),
                warmupSeconds,
                hitCap);
    }

    /**
     * True if a warmup slice shows the JIT compiler at rest: compilation took less than
     * {@link Window#QUIET_JIT_SHARE} of the slice, and the counters were read close enough to the slice's edges
     * for that to describe the slice. A slice read late at either edge is not evidence of anything.
     */
    static boolean quietSlice(WindowClock slice, long sliceNanos) throws IOException {
        if (slice.lateReading(sliceNanos)) {
            return false;
        }
        return slice.jitMillis() * 1e6 / sliceNanos < Window.QUIET_JIT_SHARE;
    }

    /**
     * This process's CPU time, JIT time, GC activity and clock at the moments the generator's window opens and
     * closes, and how long after each of those moments the reading was taken.
     *
     * <p>The generator timestamps each edge on the system wall clock, which both processes on the host share, so
     * the delay of a reading is this process's wall-clock time when it reads minus the edge's.
     */
    static final class WindowClock implements WindowListener {
        private boolean opened;
        private boolean closed;
        private long openedNanos;
        private long closedNanos;
        private long cpuAtOpen;
        private long cpuAtClose;
        private long jitAtOpen;
        private long jitAtClose;
        private long gcCountAtOpen;
        private long gcCountAtClose;
        private long gcMillisAtOpen;
        private long gcMillisAtClose;
        private long openDelayMicros;
        private long closeDelayMicros;
        private long cpuBracketNanos;

        // CPU time is read first, between two readings of the clock, and its interval runs between the middles
        // of those brackets. JIT and GC follow. The delay is taken last, so it bounds all of them: every counter
        // was read no later than that long after the edge, and a pause anywhere in the reading shows in it.
        @Override
        public void opened(long edgeEpochMicros) {
            long before = System.nanoTime();
            cpuAtOpen = ProcessCpuTime.now();
            long after = System.nanoTime();
            cpuBracketNanos = Math.max(cpuBracketNanos, after - before);
            openedNanos = before + (after - before) / 2;
            jitAtOpen = ServerBenchmark.jitMillis();
            gcCountAtOpen = ServerBenchmark.gcCount();
            gcMillisAtOpen = ServerBenchmark.gcMillis();
            openDelayMicros = LoadGenerator.epochMicros() - edgeEpochMicros;
            opened = true;
        }

        @Override
        public void closed(long edgeEpochMicros) {
            long before = System.nanoTime();
            cpuAtClose = ProcessCpuTime.now();
            long after = System.nanoTime();
            cpuBracketNanos = Math.max(cpuBracketNanos, after - before);
            closedNanos = before + (after - before) / 2;
            jitAtClose = ServerBenchmark.jitMillis();
            gcCountAtClose = ServerBenchmark.gcCount();
            gcMillisAtClose = ServerBenchmark.gcMillis();
            closeDelayMicros = LoadGenerator.epochMicros() - edgeEpochMicros;
            closed = true;
        }

        /**
         * The wider of the two clock brackets the CPU time was read in. The CPU interval is uncertain by at most
         * this much.
         */
        long cpuReadBracketMicros() {
            return cpuBracketNanos / 1_000;
        }

        /** True if both edges were read. A window that was stopped early never reaches its closing edge. */
        boolean complete() {
            return opened && closed;
        }

        private void requireComplete() throws IOException {
            if (!opened || !closed) {
                throw new IOException("The load generator did not report when its window opened and closed");
            }
        }

        long cpuNanos() throws IOException {
            requireComplete();
            return cpuAtClose - cpuAtOpen;
        }

        long observedNanos() throws IOException {
            requireComplete();
            return closedNanos - openedNanos;
        }

        long jitMillis() throws IOException {
            requireComplete();
            return jitAtClose - jitAtOpen;
        }

        long gcCount() throws IOException {
            requireComplete();
            return gcCountAtClose - gcCountAtOpen;
        }

        long gcMillis() throws IOException {
            requireComplete();
            return gcMillisAtClose - gcMillisAtOpen;
        }

        /** True if either reading was taken more than 1% of the window after its edge. */
        boolean lateReading(long windowNanos) {
            double limitMicros = windowNanos / 1e3 * ServerRunReport.LATE_READING_SHARE;
            return Math.abs(openDelayMicros) > limitMicros || Math.abs(closeDelayMicros) > limitMicros;
        }

        /** How long after the window opened this process read its counters. */
        long openDelayMicros() {
            return openDelayMicros;
        }

        /** How long after the window closed this process read its counters. */
        long closeDelayMicros() {
            return closeDelayMicros;
        }
    }

    private static long jitMillis() {
        return COMPILATION != null && COMPILATION.isCompilationTimeMonitoringSupported()
                ? COMPILATION.getTotalCompilationTime()
                : 0;
    }

    private static long gcCount() {
        long count = 0;
        for (var collector : COLLECTORS) {
            count += Math.max(0, collector.getCollectionCount());
        }
        return count;
    }

    private static long gcMillis() {
        long millis = 0;
        for (var collector : COLLECTORS) {
            millis += Math.max(0, collector.getCollectionTime());
        }
        return millis;
    }

    static CheckedCall checkedCall(ServerCase benchmarkCase, CaseClient client, CurrentCase current) {
        current.output(benchmarkCase.output());
        current.recording(true);
        CheckedCall checked;
        SerializableStruct received;
        try {
            checked = client.call(benchmarkCase.operationName(), benchmarkCase.input());
            received = current.lastInput();
        } finally {
            current.recording(false);
        }
        String inputDifference = ServerCases.firstDifference(benchmarkCase.input(), received);
        if (inputDifference != null) {
            throw new IllegalStateException(benchmarkCase.id() + ": the input the server deserialized differs from "
                    + "the input the client sent, at member " + inputDifference);
        }
        String outputDifference = ServerCases.firstDifference(benchmarkCase.output(), checked.output());
        if (outputDifference != null) {
            throw new IllegalStateException(benchmarkCase.id() + ": the output the client deserialized differs "
                    + "from the output the handler returned, at member " + outputDifference);
        }
        requireResponseSize(benchmarkCase.id(),
                benchmarkCase.fixtureBodyBytes(),
                checked.response().body().length,
                checked.headRequest());
        return checked;
    }

    /** Checks response size independently of the decoder. Only a large shortfall fails because encodings differ. */
    static void requireResponseSize(String id, int fixtureBytes, int responseBytes, boolean headRequest) {
        if (!headRequest && fixtureBytes > 0 && responseBytes < fixtureBytes / 2) {
            throw new IllegalStateException(id + ": the server's response body is " + responseBytes
                    + " bytes but the fixture it should carry is " + fixtureBytes + " bytes");
        }
    }

    private static int failed(String id, Throwable t) {
        System.err.println("FAILED");
        System.err.println("Benchmark " + id + " threw. A benchmark that throws fails the run.");
        t.printStackTrace(System.err);
        return 1;
    }

    static boolean hasXbatch() {
        return ManagementFactory.getRuntimeMXBean().getInputArguments().contains("-Xbatch");
    }

    private static void quietLogging() {
        if (!"true".equals(System.getProperty("smithy.bench.debug"))) {
            LogManager.getLogManager().reset();
            Logger.getLogger("").setLevel(Level.WARNING);
        }
    }
}
