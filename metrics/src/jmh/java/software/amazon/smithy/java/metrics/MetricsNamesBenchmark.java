/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.util.Arrays;
import java.util.Collections;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

/**
 * What it costs to write by name to a record that holds few or many names. Each operation is the life of a record:
 * opened, every name written once ({@link #once}) or three times ({@link #threeTimes}), closed. A caller mostly has
 * the same names in the same order; {@link #onceOtherStrings} and {@link #onceOtherOrder} are for one that has not.
 *
 * <pre>
 * ./gradlew :metrics:jmh -Pjmh.includes=MetricsNamesBenchmark -Pjmh.profilers=gc -Pjmh.fork=2
 * </pre>
 */
@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class MetricsNamesBenchmark {

    private static final MetricsSink NO_OP = record -> {};

    @Param({"5", "15", "45", "150"})
    public int names;

    private static final int VARIANTS = 64;

    private String[] written;
    /** The same names, each time other objects. */
    private String[][] otherStrings;
    /** The same objects, each time in another order. */
    private String[][] otherOrders;
    private int next;

    @Setup
    public void setup() {
        written = new String[names];
        for (int i = 0; i < names; i++) {
            written[i] = "Dependency" + i + (i % 3 == 0 ? "Calls" : i % 3 == 1 ? "Time" : "QueueDepth");
        }
        otherStrings = new String[VARIANTS][];
        otherOrders = new String[VARIANTS][];
        var random = new Random(1);
        for (int v = 0; v < VARIANTS; v++) {
            otherStrings[v] = new String[names];
            for (int i = 0; i < names; i++) {
                otherStrings[v][i] = new String(written[i].toCharArray());
            }
            var order = Arrays.asList(written.clone());
            Collections.shuffle(order, random);
            otherOrders[v] = order.toArray(String[]::new);
        }
    }

    private static void write(MetricsRecord record, String[] written) {
        for (int i = 0; i < written.length; i++) {
            if (i % 3 == 1) {
                record.addTimeNanos(written[i], 1500);
            } else {
                record.addCount(written[i], 1);
            }
        }
    }

    private static MetricsRecord record(String[] written) {
        var record = MetricsRecord.open(NO_OP);
        write(record, written);
        record.close();
        return record;
    }

    @Benchmark
    public MetricsRecord once() {
        return record(written);
    }

    @Benchmark
    public MetricsRecord onceOtherStrings() {
        return record(otherStrings[next++ & VARIANTS - 1]);
    }

    /** The kinds of the names change with the order too. */
    @Benchmark
    public MetricsRecord onceOtherOrder() {
        return record(otherOrders[next++ & VARIANTS - 1]);
    }

    /** Each time with strings that are equal to those the record has and not the same. */
    @Benchmark
    public MetricsRecord threeTimesOtherStrings() {
        var record = MetricsRecord.open(NO_OP);
        write(record, otherStrings[next++ & VARIANTS - 1]);
        write(record, otherStrings[next++ & VARIANTS - 1]);
        write(record, otherStrings[next++ & VARIANTS - 1]);
        record.close();
        return record;
    }

    @Benchmark
    public MetricsRecord threeTimes() {
        var record = MetricsRecord.open(NO_OP);
        write(record, written);
        write(record, written);
        write(record, written);
        record.close();
        return record;
    }
}
