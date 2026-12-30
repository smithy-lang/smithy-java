/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;

/**
 * A request as libraries write one that know a record only through an adapter: 78 calls of 45 names, all by name.
 *
 * <pre>
 * ./gradlew :metrics:jmh -Pjmh.includes=MetricsLibraryBenchmark -Pjmh.profilers=gc -Pjmh.fork=3
 * </pre>
 */
@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class MetricsLibraryBenchmark {

    private static final MetricsSink NO_OP = record -> {};
    /** Its records are of two kinds, large and small. */
    private static final MetricsSink MIXED = record -> {};
    private static final String[] PROPERTIES = names("Property", 9);
    private static final String[] STAGES = names("StageFault", 4);
    private static final String[] COUNTS = names("Count", 21);
    private static final String[] TIMES = names("StepTime", 11);
    private static final MetricsLayout LAYOUT = layout();

    private int request;

    private static String[] names(String what, int number) {
        var names = new String[number];
        for (int i = 0; i < number; i++) {
            names[i] = what + "OfPart" + i;
        }
        return names;
    }

    private static MetricsLayout layout() {
        var keys = new ArrayList<MetricKey>();
        for (String name : PROPERTIES) {
            keys.add(PropertyKey.of(name));
        }
        for (String name : STAGES) {
            keys.add(CountKey.of(name));
        }
        for (int i = 0; i < COUNTS.length; i++) {
            keys.add(CountKey.of(COUNTS[i], i == 2 ? MetricUnit.BYTES : MetricUnit.ONE));
        }
        for (String name : TIMES) {
            keys.add(TimeKey.of(name));
        }
        return MetricsLayout.of(keys.toArray(MetricKey[]::new));
    }

    private void write(MetricsRecord record) {
        record.addProperty(PROPERTIES[0], "shop.example.com");
        record.addProperty(PROPERTIES[1], "OrderServer");
        for (int i = 0; i < 6; i++) {
            count(record, i);
        }
        for (int i = 2; i < 6; i++) {
            record.addProperty(PROPERTIES[i], "127.0.0.1");
        }
        for (int stage = 0; stage < 9; stage++) {
            for (String name : STAGES) {
                record.addCount(name, 0);
            }
        }
        for (int i = 6; i < COUNTS.length - 1; i++) {
            count(record, i);
        }
        record.addProperty(PROPERTIES[6], "CreateOrder");
        record.addProperty(PROPERTIES[7], "OrderService");
        record.addTime(TIMES[0], 0.31 + (request & 7) * 0.01, MetricUnit.MILLISECONDS);
        record.addTime(TIMES[0], 0.38, MetricUnit.MILLISECONDS);
        for (int i = 1; i < TIMES.length; i++) {
            record.addTime(TIMES[i], 0.05 * i + (request & 15) * 0.001, MetricUnit.MILLISECONDS);
        }
        record.addProperty(PROPERTIES[8], "0123456789abcdef0123456789abcdef");
        count(record, COUNTS.length - 1);
        request++;
    }

    private static void count(MetricsRecord record, int i) {
        if (i == 2) {
            record.addCount(COUNTS[i], 32, MetricUnit.BYTES);
        } else {
            record.addCount(COUNTS[i], i & 1);
        }
    }

    @Benchmark
    public MetricsRecord byName() {
        var record = MetricsRecord.open(NO_OP);
        write(record);
        record.close();
        return record;
    }

    /** The same calls on a record that has a place for every name. */
    @Benchmark
    public MetricsRecord byNameInLayout() {
        var record = LAYOUT.open(NO_OP);
        write(record);
        LAYOUT.close(record);
        return record;
    }

    /** One such record and one of five names, to the same sink. */
    @Benchmark
    public MetricsRecord largeAndSmall() {
        var record = MetricsRecord.open(MIXED);
        write(record);
        record.close();
        record = MetricsRecord.open(MIXED);
        for (int i = 0; i < 5; i++) {
            record.addCount(COUNTS[i], 1);
        }
        record.close();
        return record;
    }

    /** How many names the small record has. */
    @State(Scope.Thread)
    public static class Small {
        @Param({"5", "15"})
        public int names;
    }

    /** The same if both begin with the same name, so that nothing tells them apart. */
    @Benchmark
    public MetricsRecord largeAndSmallAlike(Small small) {
        var record = MetricsRecord.open(MIXED);
        write(record);
        record.close();
        record = MetricsRecord.open(MIXED);
        record.addProperty(PROPERTIES[0], "shop.example.com");
        for (int i = 1; i < small.names; i++) {
            record.addCount(COUNTS[i], 1);
        }
        record.close();
        return record;
    }
}
