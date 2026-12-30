/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

/**
 * Compare scripted calls on {@link SimulatedEpollKernel} with live or recorded Linux results.
 * If only one kernel reuses the number of a held file, later events can refer to different sockets.
 * Stop comparing that script at the first such difference. Also stop when the timer of a bounded wait
 * expired on Linux before the wait began.
 */
@Timeout(value = 600, unit = TimeUnit.SECONDS)
class EpollKernelConformanceTest {

    private static final int SCRIPTS = Integer.getInteger("epoll.conformance.scripts", 300);
    private static final int STEPS = 60;

    private record Comparison(int compared, int divergence, boolean cut) {}

    private static Comparison compare(List<String> real, List<String> simulated) {
        for (int i = 0; i < real.size(); i++) {
            String r = real.get(i);
            String s = simulated.get(i);
            if (r.equals(s)) {
                continue;
            }
            boolean cut = r.equals(s + EpollKernelScript.REUSE)
                    || s.equals(r + EpollKernelScript.REUSE)
                    || s.equals(withoutTimer(r));
            return new Comparison(i, cut ? -1 : i, cut);
        }
        return new Comparison(real.size(), -1, false);
    }

    /**
     * The events of a bounded wait without the timer. A bounded wait arms its timer and then waits. On a
     * slow host the timer of the real kernel can expire between the two calls, and then the wait returns
     * the timer together with what was ready. The simulator always looks before its timer can expire. From
     * there on the two timers differ, so the script is not compared further.
     *
     * @return the result without its timer event, or null if it has none or nothing else
     */
    private static String withoutTimer(String result) {
        int open = result.indexOf('[');
        if (open < 0 || !result.endsWith("]")) {
            return null;
        }
        List<String> events = new ArrayList<>(List.of(result.substring(open + 1, result.length() - 1).split(", ")));
        if (!events.removeIf(event -> event.startsWith("t")) || events.isEmpty()) {
            return null;
        }
        return events.size() + " " + events;
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void theSimulatorAgainstTheRealKernel() throws Exception {
        EpollChannelTest.requireEpoll();
        Map<String, Integer> divergences = new TreeMap<>();
        List<String> examples = new ArrayList<>();
        int complete = 0;
        int cut = 0;
        int lines = 0;
        for (long seed = 1; seed <= SCRIPTS; seed++) {
            List<String> script = EpollKernelScript.generate(seed, STEPS);
            List<String> real = runOnRealKernel(script);
            List<String> fake = runOnSimulator(script);
            Comparison result = compare(real, fake);
            lines += result.compared();
            if (result.cut()) {
                cut++;
            } else if (result.divergence() < 0) {
                complete++;
            } else {
                int i = result.divergence();
                String kind = script.get(i).split(" ")[0] + ": real " + shape(real.get(i)) + ", fake "
                        + shape(fake.get(i));
                divergences.merge(kind, 1, Integer::sum);
                if (examples.size() < 12) {
                    StringBuilder history = new StringBuilder();
                    for (int j = 0; j <= i; j++) {
                        history.append("\n      ")
                                .append(j)
                                .append(": ")
                                .append(script.get(j))
                                .append("  -> real ")
                                .append(real.get(j))
                                .append(" | sim ")
                                .append(fake.get(j));
                    }
                    examples.add("seed " + seed + " line " + i + ": " + script.get(i) + history);
                }
            }
        }
        StringBuilder report = new StringBuilder();
        report.append("scripts ")
                .append(SCRIPTS)
                .append(", lines compared ")
                .append(lines)
                .append(", scripts that agree to the end ")
                .append(complete)
                .append(", scripts cut short because a number was reused on one kernel only ")
                .append(cut)
                .append('\n');
        report.append("\nfirst divergence of a script, by kind:\n");
        divergences.forEach((k, v) -> report.append(String.format("  %5d  %s%n", v, k)));
        report.append("\nexamples:\n");
        examples.forEach(e -> report.append("  ").append(e).append('\n'));
        Path out = Path.of(System.getProperty("epoll.conformance.report", "build/epoll-conformance-report.txt"));
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, report);
        if (!divergences.isEmpty()) {
            throw new AssertionError("the simulator differs from the real kernel:\n" + report);
        }
        if (cut * MAX_CUT_FRACTION > SCRIPTS) {
            throw new AssertionError("too many scripts were cut short to trust the comparison:\n" + report);
        }
    }

    /** At most one script in this many may be cut short. */
    private static final int MAX_CUT_FRACTION = 10;

    /** Group divergences across scripts with different counts and handles. */
    private static String shape(String result) {
        return result.replaceAll("[0-9]+", "N").replaceAll("[es]N", "h");
    }

    private static List<String> runOnRealKernel(List<String> script) throws IOException {
        try (EpollKernelScript.Peers peers = EpollKernelScript.loopbackPeers()) {
            return EpollKernelScript.run(script, NativeEpollKernel.INSTANCE, peers, true);
        }
    }

    /**
     * A simulated epoll wait ignores thread interrupts.
     * A separate daemon thread lets the test time out on a lost event.
     */
    private static List<String> runOnSimulator(List<String> script) throws Exception {
        CompletableFuture<List<String>> results = new CompletableFuture<>();
        Thread runner = new Thread(() -> {
            SimulatedEpollKernel kernel = new SimulatedEpollKernel();
            try (EpollKernelScript.Peers peers = EpollKernelScript.simulatedPeers(kernel)) {
                results.complete(EpollKernelScript.run(script, kernel, peers, false));
            } catch (Throwable t) {
                results.completeExceptionally(t);
            }
        }, "simulated-script");
        runner.setDaemon(true);
        runner.start();
        try {
            return results.get(60, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new AssertionError("the simulator did not finish the script:\n  " + String.join("\n  ", script));
        } catch (ExecutionException e) {
            throw new AssertionError("the script failed on the simulator", e.getCause());
        }
    }

    // ---------------------------------------------------------------------
    // Descriptor reuse
    // ---------------------------------------------------------------------

    // With no lower descriptor free when s1 closes, s2 takes its number.
    private static final List<String> REUSED_NUMBER = List.of(
            "pnew p0 4",
            "sock s1",
            "settle",
            "finish s1",
            "add p0 s1 IN|RDHUP",
            "hold s1",
            "reopen s1 s2",
            "settle",
            "finish s2",
            "psend s1 5",
            "settle",
            "poll p0",
            "unhold s1",
            "settle",
            "poll p0");

    // The epoll entry still watches s1. The reported descriptor number belongs to s2.
    private static final List<String> REUSED_NUMBER_RESULTS = List.of(
            "ok",
            "connect=false",
            "ok",
            "true",
            "ok",
            "ok",
            "connect=false" + EpollKernelScript.REUSE,
            "ok",
            "true",
            "ok",
            "ok",
            "1 [s2:IN]",
            "ok",
            "ok",
            "0 []");

    @Test
    void aHeldSocketReportsUnderItsOldNumberOnTheSimulator() throws Exception {
        assertEquals(REUSED_NUMBER_RESULTS, runOnSimulator(REUSED_NUMBER));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aHeldSocketReportsUnderItsOldNumberOnTheRealKernel() throws Exception {
        EpollChannelTest.requireEpoll();
        assertEquals(REUSED_NUMBER_RESULTS, runOnRealKernel(REUSED_NUMBER));
    }

    // ---------------------------------------------------------------------
    // The recording
    // ---------------------------------------------------------------------

    private static final int RECORDED = 60;
    private static final String RECORDING = "epoll-conformance-linux.txt";

    /**
     * To refresh the recording, run this test on Linux with {@code -Depoll.conformance.record=true}.
     * Copy {@code build/epoll-conformance-linux.txt} over the test resource.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    @EnabledIfSystemProperty(named = "epoll.conformance.record", matches = "true")
    void recordTheRealKernel() throws Exception {
        EpollChannelTest.requireEpoll();
        StringBuilder out = new StringBuilder();
        out.append("# ")
                .append(System.getProperty("os.name"))
                .append(' ')
                .append(System.getProperty("os.version"))
                .append(' ')
                .append(System.getProperty("os.arch"))
                .append('\n');
        for (long seed = 1; seed <= RECORDED; seed++) {
            List<String> script = EpollKernelScript.generate(seed, STEPS);
            List<String> real = runOnRealKernel(script);
            out.append("seed ").append(seed).append('\n');
            for (int i = 0; i < script.size(); i++) {
                out.append(script.get(i)).append(" -> ").append(real.get(i)).append('\n');
            }
        }
        Path file = Path.of("build", RECORDING);
        Files.createDirectories(file.toAbsolutePath().getParent());
        Files.writeString(file, out);
    }

    @Test
    void theSimulatorAgainstRecordedResults() throws Exception {
        List<String> lines;
        try (var in = EpollKernelConformanceTest.class.getResourceAsStream(RECORDING)) {
            if (in == null) {
                throw new AssertionError("the recording " + RECORDING + " is missing");
            }
            lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
        }
        int scripts = 0;
        int cut = 0;
        int i = 1; // the first line names the kernel of the recording
        while (i < lines.size()) {
            long seed = Long.parseLong(lines.get(i++).substring("seed ".length()));
            if (seed != scripts + 1) {
                throw new AssertionError("the recording holds seed " + seed + " where seed " + (scripts + 1)
                        + " belongs");
            }
            List<String> script = new ArrayList<>();
            List<String> real = new ArrayList<>();
            while (i < lines.size() && !lines.get(i).startsWith("seed ")) {
                String[] parts = lines.get(i++).split(" -> ", 2);
                script.add(parts[0]);
                real.add(parts[1]);
            }
            if (!script.equals(EpollKernelScript.generate(seed, STEPS))) {
                throw new AssertionError("the recording was made with another script generator (seed " + seed
                        + "); record it again on Linux");
            }
            List<String> simulated = runOnSimulator(script);
            Comparison result = compare(real, simulated);
            if (result.divergence() >= 0) {
                int line = result.divergence();
                throw new AssertionError(
                        "seed " + seed + ", line " + line + ": " + script.get(line) + "\n  real kernel: "
                                + real.get(line) + "\n  simulator:   " + simulated.get(line) + "\n  ("
                                + lines.get(0) + ")");
            }
            if (result.cut()) {
                cut++;
            }
            scripts++;
        }
        assertEquals(RECORDED, scripts, "scripts in the recording");
        if (cut * MAX_CUT_FRACTION > RECORDED) {
            throw new AssertionError(cut + " of " + RECORDED + " recorded scripts were cut short");
        }
    }
}
