/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;

/**
 * The physical cores of a Linux host and the CPUs (hardware threads) of each, read from sysfs, and how to divide
 * them between a server and a load generator without splitting a core. Uses only the JDK.
 *
 * @param cores each core's CPU numbers in ascending order; cores in ascending order of their lowest CPU
 */
public record CpuTopology(List<List<Integer>> cores) {

    public static final Path SYSFS_CPUS = Path.of("/sys/devices/system/cpu");

    /** The server's and the generator's CPUs: whole cores each, with nothing in common. */
    public record Split(List<Integer> serverCpus, List<Integer> generatorCpus) {}

    /** Reads the online CPUs and their thread siblings from a sysfs CPU directory. */
    public static CpuTopology read(Path sysfsCpus) throws IOException {
        List<Integer> online = parseList(Files.readString(sysfsCpus.resolve("online")));
        var seen = new TreeSet<Integer>();
        List<List<Integer>> cores = new ArrayList<>();
        for (int cpu : online) {
            if (seen.contains(cpu)) {
                continue;
            }
            Path siblings = sysfsCpus.resolve("cpu" + cpu).resolve("topology").resolve("thread_siblings_list");
            List<Integer> core = new ArrayList<>(parseList(Files.readString(siblings)));
            core.retainAll(online);
            if (!core.contains(cpu)) {
                throw new IOException(siblings + " does not list cpu" + cpu + " itself");
            }
            seen.addAll(core);
            cores.add(List.copyOf(core));
        }
        cores.sort(Comparator.comparing(core -> core.get(0)));
        return new CpuTopology(List.copyOf(cores));
    }

    /**
     * Gives the server the lowest-numbered {@code serverCores} cores with all their hardware threads, and the
     * generator every other core.
     *
     * @throws IllegalStateException if the host has fewer than twice as many cores as the server gets, which
     *         would leave the generator with less than the server
     */
    public Split split(int serverCores) {
        if (serverCores < 1) {
            throw new IllegalArgumentException("The server needs at least one core");
        }
        if (cores.size() < 2 * serverCores) {
            throw new IllegalStateException("This host has " + cores.size() + " physical cores. Pinning the server "
                    + "to " + serverCores + " needs at least " + 2 * serverCores + ", so that the load generator "
                    + "has as many again. Use a larger host or a smaller --server-cores.");
        }
        List<Integer> server = new ArrayList<>();
        List<Integer> generator = new ArrayList<>();
        for (int i = 0; i < cores.size(); i++) {
            (i < serverCores ? server : generator).addAll(cores.get(i));
        }
        server.sort(null);
        generator.sort(null);
        return new Split(List.copyOf(server), List.copyOf(generator));
    }

    /** Parses a kernel CPU list such as {@code 0-3,8,10-11} into ascending CPU numbers. */
    public static List<Integer> parseList(String text) {
        var cpus = new TreeSet<Integer>();
        for (String part : text.strip().split(",")) {
            if (part.isBlank()) {
                continue;
            }
            String[] range = part.strip().split("-");
            int first = Integer.parseInt(range[0]);
            int last = range.length > 1 ? Integer.parseInt(range[1]) : first;
            if (range.length > 2 || first < 0 || last < first) {
                throw new IllegalArgumentException("Not a CPU list: '" + text.strip() + "'");
            }
            for (int cpu = first; cpu <= last; cpu++) {
                cpus.add(cpu);
            }
        }
        return List.copyOf(cpus);
    }

    /** Formats ascending CPU numbers as a kernel CPU list, which is also what {@code taskset -c} takes. */
    public static String formatList(List<Integer> cpus) {
        var sb = new StringBuilder();
        int i = 0;
        while (i < cpus.size()) {
            int first = cpus.get(i);
            int last = first;
            while (i + 1 < cpus.size() && cpus.get(i + 1) == last + 1) {
                last = cpus.get(++i);
            }
            i++;
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(first);
            if (last > first) {
                sb.append('-').append(last);
            }
        }
        return sb.toString();
    }
}
