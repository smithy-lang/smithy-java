/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.CompilerControl;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * A call site of an application that is given a record, a child of one, or now the one and now the other. The
 * helpers are not inlined, so each has a history of its own, as a shared method of an application has.
 *
 * <pre>
 * ./gradlew :metrics:jmh -Pjmh.includes=MetricsCallSiteBenchmark -Pjmh.profilers=gc -Pjmh.fork=2
 * </pre>
 */
@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
@OperationsPerInvocation(2)
public class MetricsCallSiteBenchmark {

    private static final MetricsSink NO_OP = record -> {};
    /** Well before the samples of an entry no longer fit an int. */
    private static final int REPLACE_EVERY = 1 << 24;

    private static final CountKey ITEMS = CountKey.of("ItemsOrdered");
    private static final TimeKey INVENTORY = TimeKey.of("InventoryTime");
    private static final PropertyKey TIER = PropertyKey.of("CustomerTier");

    @Param({"record", "child", "both"})
    public String given;

    private MetricsRecord firstOwner;
    private MetricsRecord secondOwner;
    private MetricsRecord first;
    private MetricsRecord second;
    private int writes;

    @Setup
    public void setup() {
        firstOwner = MetricsRecord.open(NO_OP);
        secondOwner = MetricsRecord.open(NO_OP);
        first = given.equals("child") ? firstOwner.newChild() : firstOwner;
        second = given.equals("record") ? secondOwner : secondOwner.newChild();
    }

    @TearDown
    public void close() {
        first.close();
        second.close();
        firstOwner.close();
        secondOwner.close();
    }

    private void replace() {
        if (++writes == REPLACE_EVERY) {
            writes = 0;
            close();
            setup();
        }
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static void keys(MetricsRecord metrics) {
        metrics.addCount(ITEMS, 3);
        metrics.addTimeNanos(INVENTORY, 1500);
        metrics.addProperty(TIER, "Gold");
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static void names(MetricsRecord metrics) {
        metrics.addCount("ItemsOrdered", 3);
        metrics.addTimeNanos("InventoryTime", 1500);
        metrics.addProperty("CustomerTier", "Gold");
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static void timer(MetricsRecord metrics) {
        try (var timer = metrics.startTimer(INVENTORY)) {
            // Nothing is timed: this measures the timer.
        }
    }

    @Benchmark
    public void threeWritesByKey() {
        replace();
        keys(first);
        keys(second);
    }

    @Benchmark
    public void threeWritesByName() {
        replace();
        names(first);
        names(second);
    }

    @Benchmark
    public void timerByKey() {
        replace();
        timer(first);
        timer(second);
    }
}
