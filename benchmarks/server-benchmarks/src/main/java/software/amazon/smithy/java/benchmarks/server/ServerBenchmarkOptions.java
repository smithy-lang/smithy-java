/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import software.amazon.smithy.java.benchmarks.server.loadgen.Wire;

final class ServerBenchmarkOptions {

    static final String MODE_HTTP = "http";
    /** One connection for serial baseline latency, and the 256-connection operating point. */
    static final List<Integer> DEFAULT_CONCURRENCY = List.of(1, 256);
    /** Physical cores the server is pinned to on Linux. Deliberately not small. */
    static final int DEFAULT_SERVER_CORES = 16;

    /** The open loop's connection pool. Part of the workload, like 256 connections in the closed loop. */
    static final int DEFAULT_POOL = 2_048;
    /** Generator threads in the open loop. Each owns an equal share of the pool. */
    static final int DEFAULT_GENERATOR_THREADS = 16;

    private static final DateTimeFormatter OUTPUT_TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private String mode = MODE_HTTP;
    private String target = EngineTarget.SMITHY_HTTP;
    private Set<ServerProtocol> protocols = EnumSet.allOf(ServerProtocol.class);
    private List<Integer> concurrency = DEFAULT_CONCURRENCY;
    private final List<String> filters = new ArrayList<>();
    private Path output;
    private String instanceType;
    private String notes;
    private boolean quick;
    private int serverCores = DEFAULT_SERVER_CORES;
    private long injectSpinMicros;
    private long injectLockSleepMicros;
    private boolean list;
    private boolean help;
    private boolean openLoop = true;
    private boolean closedLoop = true;
    private List<Long> rates;
    private int pool = DEFAULT_POOL;
    private int generatorThreads = DEFAULT_GENERATOR_THREADS;
    private boolean selfCheck;
    private Path proposeRates;
    private boolean logGeneratorJvm;
    private final List<String> generatorJvmFlags = new ArrayList<>();
    private List<String> points;

    private ServerBenchmarkOptions() {}

    static ServerBenchmarkOptions parse(String[] args) {
        var options = new ServerBenchmarkOptions();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--mode" -> {
                    // Fails for a mode that does not exist.
                    options.mode = Wire.of(value(args, ++i, arg)).mode();
                }
                case "--target" -> options.target = value(args, ++i, arg);
                case "--protocol" -> {
                    options.protocols = EnumSet.noneOf(ServerProtocol.class);
                    for (String name : value(args, ++i, arg).split(",")) {
                        if (!name.isBlank()) {
                            options.protocols.add(ServerProtocol.parse(name.strip()));
                        }
                    }
                }
                case "--concurrency" -> {
                    List<Integer> levels = new ArrayList<>();
                    for (String level : value(args, ++i, arg).split(",")) {
                        int connections = (int) positive(level.strip(), arg);
                        if (!levels.contains(connections)) {
                            levels.add(connections);
                        }
                    }
                    options.concurrency = List.copyOf(levels);
                }
                case "--filter" -> {
                    for (String filter : value(args, ++i, arg).split(",")) {
                        if (!filter.isBlank()) {
                            options.filters.add(filter.strip().toLowerCase(Locale.ROOT));
                        }
                    }
                }
                case "--output" -> options.output = Path.of(value(args, ++i, arg));
                case "--instance-type" -> options.instanceType = value(args, ++i, arg);
                case "--notes" -> options.notes = value(args, ++i, arg);
                case "--quick" -> options.quick = true;
                case "--server-cores" -> options.serverCores = (int) positive(value(args, ++i, arg), arg);
                case "--inject-spin-micros" -> options.injectSpinMicros = positive(value(args, ++i, arg), arg);
                case "--inject-lock-sleep-micros" ->
                    options.injectLockSleepMicros = positive(value(args, ++i, arg), arg);
                case "--load" -> {
                    String load = value(args, ++i, arg).toLowerCase(Locale.ROOT);
                    switch (load) {
                        case "open" -> options.closedLoop = false;
                        case "closed" -> options.openLoop = false;
                        case "both" -> {
                        }
                        default -> throw new IllegalArgumentException("--load needs open, closed or both, got '"
                                + load + "'");
                    }
                }
                case "--rates" -> {
                    List<Long> rates = new ArrayList<>();
                    for (String rate : value(args, ++i, arg).split(",")) {
                        long perSecond = positive(rate.strip(), arg);
                        if (!rates.contains(perSecond)) {
                            rates.add(perSecond);
                        }
                    }
                    options.rates = List.copyOf(rates);
                }
                case "--pool" -> options.pool = (int) positive(value(args, ++i, arg), arg);
                case "--generator-threads" -> options.generatorThreads = (int) positive(value(args, ++i, arg), arg);
                case "--self-check" -> options.selfCheck = true;
                case "--log-generator-jvm" -> options.logGeneratorJvm = true;
                case "--generator-jvm-flag" -> options.generatorJvmFlags.add(value(args, ++i, arg));
                case "--points" -> {
                    List<String> points = new ArrayList<>();
                    for (String point : value(args, ++i, arg).split(",")) {
                        if (!point.strip().matches(".+@r[1-9][0-9]*")) {
                            throw new IllegalArgumentException("--points needs ids like <case>@r<rate>, got '"
                                    + point.strip() + "'");
                        }
                        points.add(point.strip());
                    }
                    options.points = List.copyOf(points);
                }
                case "--propose-rates" -> options.proposeRates = Path.of(value(args, ++i, arg));
                case "--list" -> options.list = true;
                case "--help", "-h" -> options.help = true;
                default -> throw new IllegalArgumentException("Unknown argument '" + arg + "'");
            }
        }
        if (options.concurrency.isEmpty()) {
            throw new IllegalArgumentException("--concurrency needs at least one level");
        }
        if (options.selfCheck && options.wire() != Wire.HTTP) {
            throw new IllegalArgumentException(
                    "--self-check runs against a responder that only speaks HTTP/1.1 in plaintext; use --mode http");
        }
        if (options.wire().http2() && EngineTarget.NETTY.equals(options.target)) {
            throw new IllegalArgumentException("The netty target has no HTTP/2; use --mode http or https with it");
        }
        if (options.pool < options.generatorThreads) {
            throw new IllegalArgumentException("--pool must be at least --generator-threads");
        }
        if (options.output == null) {
            options.output = Path.of(options.proposeRates != null
                    ? "rate-table-proposed.json"
                    : "server-benchmark-"
                            + LocalDateTime.now(ZoneOffset.UTC).format(OUTPUT_TIMESTAMP) + ".json");
        }
        return options;
    }

    String mode() {
        return mode;
    }

    /** What the load generator and the server speak. */
    Wire wire() {
        return Wire.of(mode);
    }

    String target() {
        return target;
    }

    List<Integer> concurrency() {
        return concurrency;
    }

    Path output() {
        return output;
    }

    String instanceType() {
        return instanceType;
    }

    String notes() {
        return notes;
    }

    Set<ServerProtocol> protocols() {
        return protocols;
    }

    List<String> filters() {
        return List.copyOf(filters);
    }

    int serverCores() {
        return serverCores;
    }

    boolean quick() {
        return quick;
    }

    long injectSpinMicros() {
        return injectSpinMicros;
    }

    long injectLockSleepMicros() {
        return injectLockSleepMicros;
    }

    boolean list() {
        return list;
    }

    boolean help() {
        return help;
    }

    boolean openLoop() {
        return openLoop;
    }

    boolean closedLoop() {
        return closedLoop;
    }

    /** Rates given on the command line, which replace the rate table for every case, or null. */
    List<Long> rates() {
        return rates;
    }

    int pool() {
        return pool;
    }

    int generatorThreads() {
        return generatorThreads;
    }

    boolean selfCheck() {
        return selfCheck;
    }

    /** Flags added to the generator JVM's own, after them, for experiments. They are recorded in the results. */
    List<String> generatorJvmFlags() {
        return generatorJvmFlags;
    }

    /** True if the generator JVM logs its safepoints and collections to the run's output. */
    boolean logGeneratorJvm() {
        return logGeneratorJvm;
    }

    /** The open-loop points to run and no others, as benchmark ids, or null for all. */
    List<String> points() {
        return points;
    }

    /** A closed-loop result file to propose a rate table from, or null. */
    Path proposeRates() {
        return proposeRates;
    }

    List<String> selectCaseIds() {
        List<String> selected = new ArrayList<>();
        for (String id : ServerCases.canonicalIds()) {
            if (!protocols.contains(ServerProtocol.forBenchmarkId(id))) {
                continue;
            }
            if (!filters.isEmpty() && !matchesFilter(id)) {
                continue;
            }
            if (points != null && points.stream().noneMatch(point -> point.startsWith(id + "@r"))) {
                continue;
            }
            selected.add(id);
        }
        return selected;
    }

    private boolean matchesFilter(String id) {
        String lower = id.toLowerCase(Locale.ROOT);
        for (String filter : filters) {
            if (lower.contains(filter)) {
                return true;
            }
        }
        return false;
    }

    static String benchmarkId(String caseId, int concurrency) {
        return caseId + "@c" + concurrency;
    }

    static String rateBenchmarkId(String caseId, long requestsPerSecond) {
        return caseId + "@r" + requestsPerSecond;
    }

    /**
     * How long to warm up and to measure.
     *
     * @param warmupMinSeconds warm up for at least this long
     * @param warmupMaxSeconds stop warming up after this long even if the JIT compiler is still busy
     * @param quietSlices consecutive one-second slices in which JIT compilation must stay below
     *        {@link #QUIET_JIT_SHARE} of wall time before warmup ends
     * @param measureSeconds the fixed wall-clock measurement window
     * @param settleMinSeconds open loop: after the collection, offer the rate for at least this long before the
     *        window
     * @param settleMaxSeconds open loop: and for at most this long while arrivals are still waiting for
     *        connections
     */
    record Window(
            int warmupMinSeconds,
            int warmupMaxSeconds,
            int quietSlices,
            int measureSeconds,
            int settleMinSeconds,
            int settleMaxSeconds) {

        static final double QUIET_JIT_SHARE = 0.02;
        /** Open loop: a warmup slice with a larger share of its arrivals late or lost does not count as quiet. */
        static final double OVERLOADED_SLICE_SHARE = 0.01;
        static final Window STANDARD = new Window(20, 60, 5, 10, 1, 10);
        /** For smoke tests and for verifying the harness. Not comparable with standard runs. */
        static final Window QUICK = new Window(2, 6, 2, 2, 1, 3);

        String describeOpenLoop() {
            return "offer the rate; warm up in contiguous one-second slices for at least " + warmupMinSeconds
                    + " s, then until " + quietSlices + " consecutive slices each have JIT compilation below "
                    + Math.round(QUIET_JIT_SHARE * 100) + "% of wall time and at most "
                    + Math.round(OVERLOADED_SLICE_SHARE * 100) + "% of arrivals late or lost, at most "
                    + warmupMaxSeconds + " s; stop the load and let it drain; System.gc() in the server and in the "
                    + "generator; offer the rate again on "
                    + "a new schedule for " + settleMinSeconds + " to " + settleMaxSeconds + " s until, at the end "
                    + "of a second, no arrival is waiting for a connection and at most "
                    + Math.round(OVERLOADED_SLICE_SHARE * 100)
                    + "% had to wait during it; then follow every arrival scheduled in a " + measureSeconds
                    + " s window to its outcome";
        }

        String describe() {
            return "warm up in one-second slices for at least " + warmupMinSeconds + " s, then until JIT compilation "
                    + "stays below " + Math.round(QUIET_JIT_SHARE * 100) + "% of wall time for " + quietSlices
                    + " consecutive slices, at most " + warmupMaxSeconds + " s; System.gc(); then a fixed "
                    + measureSeconds + " s wall-clock window";
        }
    }

    Window window() {
        return quick ? Window.QUICK : Window.STANDARD;
    }

    private static long positive(String text, String flag) {
        try {
            long value = Long.parseLong(text);
            if (value > 0) {
                return value;
            }
        } catch (NumberFormatException e) {}
        throw new IllegalArgumentException(flag + " needs a positive integer, got '" + text + "'");
    }

    private static String value(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException(flag + " requires a value");
        }
        return args[index];
    }

    static String usage() {
        return """
                smithy-java server benchmark

                Usage:
                  java -Xbatch -jar smithy-java-server-benchmark.jar [options]

                Complete server-side handling of each case. The server under test runs in this JVM; a load
                generator in a child JVM replays the case's request over loopback connections. On Linux the
                server is pinned to a fixed number of physical cores and the generator to all the others.

                Open loop (primary): requests are offered at fixed rates from a rate table, whatever the
                server does, and each is timed from when it was scheduled. Reports the share of arrivals
                completed within 1, 5, 10 and 50 ms.
                Closed loop (secondary): completed requests per second at fixed connection counts, with
                latency and CPU per request.

                  --mode MODE                    http (default), https, h2c (HTTP/2 in plaintext) or h2
                                                 (HTTP/2 over TLS). One request in flight per connection in
                                                 every mode
                  --target NAME                  smithy-http (default), netty
                  --protocol NAMES               Comma-separated: %s (default: all)
                  --load MODEL                   open, closed or both (default: both)
                  --rates RATES                  Open loop: comma-separated requests per second for every case,
                                                 instead of the rate table. For experiments
                  --pool N                       Open loop: connections in the pool (default: %d)
                  --generator-threads N          Open loop: generator threads sharing the pool (default: %d)
                  --self-check                   Open loop: first run the generator against a server that does
                                                 no work, with the smallest and the largest response of the
                                                 selected cases at 1.5 times their highest rate
                  --points IDS                   Open loop: run only these points, as ids <case>@r<rate>, each a
                                                 rate the case has
                  --generator-jvm-flag FLAG      Add a flag to the generator JVM's, for experiments; repeatable
                  --log-generator-jvm            Add the generator JVM's safepoints and collections, with
                                                 wall-clock times, to the run's output
                  --propose-rates FILE           Write a rate table proposed from a closed-loop result file to
                                                 --output and exit: 50%% and 80%% of each case's requests per
                                                 second at 256 connections, to two significant figures
                  --concurrency LEVELS           Closed loop: comma-separated connection counts (default: 1,256)
                  --server-cores N               Physical cores for the server on Linux (default: %d); the host
                                                 needs at least twice as many
                  --filter SUBSTRINGS            Case-insensitive substrings matched against case ids
                  --list                         Print the selected benchmark ids and exit
                  --output PATH                  Results file (default server-benchmark-<timestamp>.json)
                  --instance-type TYPE           Record this instance type instead of querying IMDSv2
                  --notes TEXT                   Free-form annotation recorded in metadata
                  --quick                        Short warmup and window for smoke tests; results are marked
                                                 and not comparable with standard runs
                  --inject-spin-micros N         Verification: busy-spin N microseconds in every handler call
                  --inject-lock-sleep-micros N   Verification: sleep N microseconds under one global lock in
                                                 every handler call
                  --help                         Show this message

                Compare two runs with scripts/compare-server-throughput.py.
                """
                .formatted(ServerProtocol.names(), DEFAULT_POOL, DEFAULT_GENERATOR_THREADS, DEFAULT_SERVER_CORES);
    }
}
