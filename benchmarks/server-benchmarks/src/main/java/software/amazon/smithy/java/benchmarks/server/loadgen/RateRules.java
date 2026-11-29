/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The rules an open-loop result is judged by. They are declared tolerances and acceptance rules, not proofs: a
 * result that passes them was produced by a generator that stayed within these bounds, nothing more.
 *
 * <p>Two different judgements. {@link #generatorProblems} asks whether the generator did what it was asked: if not,
 * the result is invalid, and says nothing about the server. {@link #pointFailures} asks whether the server, with
 * this connection pool, carried the offered rate.
 *
 * @param scheduleDelayP99Nanos the generator kept its schedule if the 99th percentile of schedule delay is at
 *        most this
 * @param scheduleDelayP9999Nanos and the 99.99th percentile at most this
 * @param receiveGapP99Nanos the generator kept up with reading if the 99th percentile of the receive gap is at
 *        most this
 * @param receiveGapP9999Nanos and the 99.99th percentile at most this
 * @param minOnTimeFraction a point fails if a smaller share of its arrivals completed within
 *        {@link RateGenerator#DEADLINE_NANOS}
 * @param poolLimitedFraction a point is marked pool-limited, not failed, if a larger share of its arrivals had to
 *        wait for a connection. The wait is inside their latency, which runs from the scheduled time.
 */
public record RateRules(
        long scheduleDelayP99Nanos,
        long scheduleDelayP9999Nanos,
        long receiveGapP99Nanos,
        long receiveGapP9999Nanos,
        double minOnTimeFraction,
        double poolLimitedFraction) {

    public static final RateRules STANDARD = new RateRules(100_000, 1_000_000, 100_000, 1_000_000, 0.99, 0.01);

    /**
     * When a window is stopped early: as soon as one of the point's failures is certain. Arrivals waiting for a
     * connection never stop a window.
     */
    public RateGenerator.StopRule stopRule() {
        return new RateGenerator.StopRule(1 - minOnTimeFraction, -1, true);
    }

    /** True if more than {@link #poolLimitedFraction} of the planned arrivals had to wait for a connection. */
    public boolean poolLimited(RateGenerator.Result result) {
        return result.queuedArrivals > poolLimitedFraction * result.planned;
    }

    /**
     * Why the result is invalid, or an empty list. An invalid result must not be read as a statement about the
     * server, whatever else it shows.
     */
    public List<String> generatorProblems(RateGenerator.Result result) {
        List<String> problems = new ArrayList<>();
        if (!result.conserved()) {
            problems.add("the counts do not add up");
        }
        if (result.announcedLate) {
            problems.add("a generator thread learnt of the window after it had opened");
        }
        exceeds(problems, "schedule delay p99", result.scheduleDelay.valueAtPercentile(99), scheduleDelayP99Nanos);
        exceeds(problems,
                "schedule delay p99.99",
                result.scheduleDelay.valueAtPercentile(99.99),
                scheduleDelayP9999Nanos);
        exceeds(problems, "receive gap p99", result.receiveGap.valueAtPercentile(99), receiveGapP99Nanos);
        exceeds(problems, "receive gap p99.99", result.receiveGap.valueAtPercentile(99.99), receiveGapP9999Nanos);
        // The receive gap has a sample only where a response was read. The loop gap covers all of the time, so
        // a stall is seen whatever was or was not read after it.
        exceeds(problems, "loop gap p99 of time", result.loopGap.valueAtPercentile(99), receiveGapP99Nanos);
        exceeds(problems, "loop gap p99.99 of time", result.loopGap.valueAtPercentile(99.99), receiveGapP9999Nanos);
        return problems;
    }

    /** Why the point failed, or an empty list. Only meaningful for a result without generator problems. */
    public List<String> pointFailures(RateGenerator.Result result) {
        List<String> failures = new ArrayList<>();
        if (result.stoppedEarly) {
            failures.add("stopped early: " + result.stopReason);
        }
        int last = RateGenerator.ON_TIME_NANOS.length - 1;
        double onTime = result.stoppedEarly ? result.onTimeUpperBound() : result.onTimeFraction(last);
        if (onTime < minOnTimeFraction) {
            failures.add(String.format(Locale.ROOT,
                    "%s%.2f%% of arrivals completed within %d ms, below %.0f%%",
                    result.stoppedEarly ? "at most " : "",
                    onTime * 100,
                    RateGenerator.DEADLINE_NANOS / 1_000_000,
                    minOnTimeFraction * 100));
        }
        if (result.unsentQueueFull + result.unsentExpired > 0) {
            failures.add((result.unsentQueueFull + result.unsentExpired) + " arrivals could not be sent");
        }
        return failures;
    }

    private static void exceeds(List<String> problems, String what, long nanos, long limit) {
        if (nanos > limit) {
            problems.add(String.format(Locale.ROOT, "%s %d us exceeds %d us", what, nanos / 1_000, limit / 1_000));
        }
    }
}
