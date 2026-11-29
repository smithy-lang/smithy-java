/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pins the benchmark to CPUs on Linux: the measured JVM (the server) to a fixed number of physical cores, and
 * the load generator to all the others.
 *
 * <p>A JVM sizes its thread pools, GC and compiler threads from the CPUs it may use when it starts, so the server
 * JVM has to be <em>started</em> on its CPUs. {@link #establish} therefore starts this program again under
 * {@code taskset} and exits with that process's status; in the restarted process it returns the plan, which
 * includes the {@code taskset} prefix for launching the generator. Uses only the JDK.
 */
public final class Pinning {

    /** Set in the restarted process: {@code <server cores>;<server cpu list>;<generator cpu list>}. */
    static final String ENVIRONMENT = "SERVER_BENCHMARK_PINNING";

    private Pinning() {}

    /**
     * How this process and the load generator are pinned.
     *
     * @param pinned false if the benchmark runs on whatever CPUs the scheduler gives it
     * @param serverCores physical cores the server has, or 0 if not pinned
     * @param serverCpus the server's CPUs as a kernel CPU list, or null
     * @param generatorCpus the generator's CPUs as a kernel CPU list, or null
     * @param serverCpuCount CPUs the server may use: its pinned CPUs, or all available ones
     * @param generatorCpuCount CPUs the generator may use: its pinned CPUs, or all available ones
     * @param unpinnedReason why the run is not pinned, or null
     */
    public record Plan(
            boolean pinned,
            int serverCores,
            String serverCpus,
            String generatorCpus,
            int serverCpuCount,
            int generatorCpuCount,
            String unpinnedReason) {

        /** What to put in front of the generator's command line so it starts on its own CPUs. */
        public List<String> generatorCommandPrefix() {
            return pinned ? List.of("taskset", "-c", generatorCpus) : List.of();
        }
    }

    /**
     * Returns the pinning in force for this process. On Linux, if this process is not pinned yet, it does not
     * return: it runs the program again on the server's CPUs and exits with that run's status.
     *
     * @param serverCores physical cores for the server
     * @param mainClass the program's main class, to start it again
     * @param arguments the program's arguments, to start it again
     * @throws IllegalStateException if the host is too small or cannot be pinned
     */
    public static Plan establish(int serverCores, Class<?> mainClass, String[] arguments) throws IOException {
        int available = Runtime.getRuntime().availableProcessors();
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) {
            return unpinned(available, "CPU pinning is only done on Linux; this is " + System.getProperty("os.name"));
        }
        String inherited = System.getenv(ENVIRONMENT);
        if (inherited != null) {
            Plan plan = parse(inherited);
            if (available != plan.serverCpuCount()) {
                throw new IllegalStateException("This JVM was started on CPUs " + plan.serverCpus() + " ("
                        + plan.serverCpuCount() + ") but sees " + available + " processors; pinning did not hold");
            }
            return plan;
        }
        Plan plan = plan(CpuTopology.read(CpuTopology.SYSFS_CPUS), serverCores);
        List<String> command = restartCommand(
                plan,
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                ManagementFactory.getRuntimeMXBean().getInputArguments(),
                System.getProperty("java.class.path"),
                mainClass.getName(),
                arguments);
        var builder = new ProcessBuilder(command).inheritIO();
        builder.environment().put(ENVIRONMENT, format(plan));
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new IllegalStateException("Could not start the benchmark under taskset (" + e.getMessage()
                    + "); pinning needs the taskset program from util-linux", e);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(process::destroy, "pinned-benchmark-stop"));
        try {
            System.exit(process.waitFor());
        } catch (InterruptedException e) {
            process.destroy();
            System.exit(1);
        }
        throw new AssertionError("unreachable");
    }

    /** The plan for a host with this topology. */
    static Plan plan(CpuTopology topology, int serverCores) {
        CpuTopology.Split split = topology.split(serverCores);
        return new Plan(
                true,
                serverCores,
                CpuTopology.formatList(split.serverCpus()),
                CpuTopology.formatList(split.generatorCpus()),
                split.serverCpus().size(),
                split.generatorCpus().size(),
                null);
    }

    public static Plan unpinned(int availableProcessors, String reason) {
        return new Plan(false, 0, null, null, availableProcessors, availableProcessors, reason);
    }

    /** The command that runs this program again, with the same JVM options and arguments, on the server's CPUs. */
    static List<String> restartCommand(
            Plan plan,
            String java,
            List<String> jvmArguments,
            String classPath,
            String mainClass,
            String[] arguments
    ) {
        List<String> command = new ArrayList<>(List.of("taskset", "-c", plan.serverCpus(), java));
        command.addAll(jvmArguments);
        command.addAll(List.of("-cp", classPath, mainClass));
        command.addAll(List.of(arguments));
        return command;
    }

    static String format(Plan plan) {
        return plan.serverCores() + ";" + plan.serverCpus() + ";" + plan.generatorCpus();
    }

    static Plan parse(String value) {
        String[] parts = value.split(";");
        if (parts.length != 3) {
            throw new IllegalStateException(ENVIRONMENT + " is not '<cores>;<server cpus>;<generator cpus>': " + value);
        }
        return new Plan(
                true,
                Integer.parseInt(parts[0]),
                parts[1],
                parts[2],
                CpuTopology.parseList(parts[1]).size(),
                CpuTopology.parseList(parts[2]).size(),
                null);
    }

    /** For metadata: the plan as a map, with nulls left out. */
    public static Map<String, Object> describe(Plan plan) {
        var description = new LinkedHashMap<String, Object>();
        description.put("pinned", plan.pinned());
        if (plan.pinned()) {
            description.put("server_physical_cores", plan.serverCores());
            description.put("server_cpus", plan.serverCpus());
            description.put("generator_cpus", plan.generatorCpus());
        } else {
            description.put("unpinned_reason", plan.unpinnedReason());
        }
        description.put("server_cpu_count", plan.serverCpuCount());
        description.put("generator_cpu_count", plan.generatorCpuCount());
        return description;
    }
}
