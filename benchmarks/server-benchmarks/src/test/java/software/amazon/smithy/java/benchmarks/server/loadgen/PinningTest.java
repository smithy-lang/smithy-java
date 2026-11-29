/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PinningTest {

    /** Writes a sysfs CPU directory: {@code siblings[cpu]} is that CPU's thread_siblings_list. */
    private static Path sysfs(Path root, String online, String... siblings) throws IOException {
        Files.writeString(root.resolve("online"), online + "\n");
        for (int cpu = 0; cpu < siblings.length; cpu++) {
            Path topology = Files.createDirectories(root.resolve("cpu" + cpu).resolve("topology"));
            Files.writeString(topology.resolve("thread_siblings_list"), siblings[cpu] + "\n");
        }
        return root;
    }

    @Test
    void readsCoresWithTheirHyperthreadsFromSysfs(@TempDir Path root) throws IOException {
        // Four cores, two threads each, siblings numbered n and n+4 as on Intel hosts.
        CpuTopology topology =
                CpuTopology.read(sysfs(root, "0-7", "0,4", "1,5", "2,6", "3,7", "0,4", "1,5", "2,6", "3,7"));

        assertThat(topology.cores()).containsExactly(List.of(0, 4), List.of(1, 5), List.of(2, 6), List.of(3, 7));
    }

    @Test
    void readsAdjacentSiblingNumberingAndHostsWithoutSmt(@TempDir Path adjacent, @TempDir Path single)
            throws IOException {
        assertThat(CpuTopology.read(sysfs(adjacent, "0-3", "0-1", "0-1", "2-3", "2-3")).cores())
                .containsExactly(List.of(0, 1), List.of(2, 3));
        assertThat(CpuTopology.read(sysfs(single, "0-3", "0", "1", "2", "3")).cores())
                .containsExactly(List.of(0), List.of(1), List.of(2), List.of(3));
    }

    @Test
    void offlineCpusAreLeftOut(@TempDir Path root) throws IOException {
        // CPU 5 is offline: core 1 has one usable thread.
        CpuTopology topology =
                CpuTopology.read(sysfs(root, "0-4,6-7", "0,4", "1,5", "2,6", "3,7", "0,4", "1,5", "2,6", "3,7"));

        assertThat(topology.cores()).containsExactly(List.of(0, 4), List.of(1), List.of(2, 6), List.of(3, 7));
    }

    @Test
    void theServerGetsTheLowestCoresWholeAndTheGeneratorTheRest(@TempDir Path root) throws IOException {
        CpuTopology topology =
                CpuTopology.read(sysfs(root, "0-7", "0,4", "1,5", "2,6", "3,7", "0,4", "1,5", "2,6", "3,7"));

        CpuTopology.Split split = topology.split(2);

        assertThat(split.serverCpus()).containsExactly(0, 1, 4, 5);
        assertThat(split.generatorCpus()).containsExactly(2, 3, 6, 7);
        assertThat(split.serverCpus()).doesNotContainAnyElementsOf(split.generatorCpus());
    }

    @Test
    void refusesAHostWithFewerThanTwiceTheServersCores(@TempDir Path root) throws IOException {
        CpuTopology topology =
                CpuTopology.read(sysfs(root, "0-7", "0,4", "1,5", "2,6", "3,7", "0,4", "1,5", "2,6", "3,7"));

        assertThat(topology.split(2).generatorCpus()).hasSize(4);
        assertThatThrownBy(() -> topology.split(3))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("4 physical cores")
                .hasMessageContaining("at least 6");
        assertThatIllegalArgumentException().isThrownBy(() -> topology.split(0));
    }

    @Test
    void sixteenCoresOnTheTwoMetalShapes() {
        // m7i.metal-24xl: 48 cores, 96 CPUs, siblings n and n+48. m7g.metal: 64 cores, no SMT.
        List<List<Integer>> smt = new ArrayList<>();
        List<List<Integer>> graviton = new ArrayList<>();
        for (int core = 0; core < 48; core++) {
            smt.add(List.of(core, core + 48));
        }
        for (int core = 0; core < 64; core++) {
            graviton.add(List.of(core));
        }

        Pinning.Plan x86 = Pinning.plan(new CpuTopology(smt), 16);
        Pinning.Plan arm = Pinning.plan(new CpuTopology(graviton), 16);

        assertThat(x86.serverCpus()).isEqualTo("0-15,48-63");
        assertThat(x86.generatorCpus()).isEqualTo("16-47,64-95");
        assertThat(x86.serverCpuCount()).isEqualTo(32);
        assertThat(x86.generatorCpuCount()).isEqualTo(64);
        assertThat(arm.serverCpus()).isEqualTo("0-15");
        assertThat(arm.generatorCpus()).isEqualTo("16-63");
        assertThat(arm.serverCpuCount()).isEqualTo(16);
        assertThat(x86.generatorCommandPrefix()).containsExactly("taskset", "-c", "16-47,64-95");
    }

    @Test
    void cpuListsRoundTrip() {
        assertThat(CpuTopology.parseList("0-3,8,10-11\n")).containsExactly(0, 1, 2, 3, 8, 10, 11);
        assertThat(CpuTopology.formatList(List.of(0, 1, 2, 3, 8, 10, 11))).isEqualTo("0-3,8,10-11");
        assertThat(CpuTopology.formatList(List.of(5))).isEqualTo("5");
        assertThat(CpuTopology.formatList(List.of())).isEmpty();
        assertThatIllegalArgumentException().isThrownBy(() -> CpuTopology.parseList("3-1"));
        assertThatIllegalArgumentException().isThrownBy(() -> CpuTopology.parseList("a"));
    }

    @Test
    void theRestartRunsTheSameProgramUnderTasksetOnTheServersCpus() {
        Pinning.Plan plan = new Pinning.Plan(true, 2, "0-1,4-5", "2-3,6-7", 4, 4, null);

        List<String> command = Pinning.restartCommand(plan,
                "/jdk/bin/java",
                List.of("-Xbatch", "-Dx=a b"),
                "bench.jar",
                "pkg.Main",
                new String[] {"--filter", "a,b", "--quick"});

        assertThat(command).containsExactly("taskset",
                "-c",
                "0-1,4-5",
                "/jdk/bin/java",
                "-Xbatch",
                "-Dx=a b",
                "-cp",
                "bench.jar",
                "pkg.Main",
                "--filter",
                "a,b",
                "--quick");
    }

    @Test
    void thePlanSurvivesTheEnvironmentOfTheRestartedProcess() {
        Pinning.Plan plan = new Pinning.Plan(true, 16, "0-15,48-63", "16-47,64-95", 32, 64, null);

        assertThat(Pinning.parse(Pinning.format(plan))).isEqualTo(plan);
        assertThatThrownBy(() -> Pinning.parse("nonsense")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void anUnpinnedPlanSaysWhyAndPrefixesNothing() {
        Pinning.Plan plan = Pinning.unpinned(14, "CPU pinning is only done on Linux; this is Mac OS X");

        assertThat(plan.pinned()).isFalse();
        assertThat(plan.generatorCommandPrefix()).isEmpty();
        assertThat(plan.serverCpuCount()).isEqualTo(14);
        assertThat(Pinning.describe(plan)).containsEntry("pinned", false)
                .containsEntry("unpinned_reason", "CPU pinning is only done on Linux; this is Mac OS X")
                .doesNotContainKey("server_cpus");
        assertThat(Pinning.describe(new Pinning.Plan(true, 16, "0-15", "16-63", 16, 48, null)))
                .containsEntry("server_cpus", "0-15")
                .containsEntry("generator_cpus", "16-63")
                .containsEntry("server_physical_cores", 16);
    }
}
