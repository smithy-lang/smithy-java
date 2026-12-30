/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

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
 * opened, every name written once ({@link #once}) or three times ({@link #threeTimes}), closed.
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

    private String[] written;

    @Setup
    public void setup() {
        written = new String[names];
        for (int i = 0; i < names; i++) {
            written[i] = "Dependency" + i + (i % 3 == 0 ? "Calls" : i % 3 == 1 ? "Time" : "QueueDepth");
        }
    }

    private void write(MetricsRecord record) {
        String[] written = this.written;
        for (int i = 0; i < written.length; i++) {
            if (i % 3 == 1) {
                record.addTimeNanos(written[i], 1500);
            } else {
                record.addCount(written[i], 1);
            }
        }
    }

    @Benchmark
    public MetricsRecord once() {
        var record = MetricsRecord.open(NO_OP);
        write(record);
        record.close();
        return record;
    }

    @Benchmark
    public MetricsRecord threeTimes() {
        var record = MetricsRecord.open(NO_OP);
        write(record);
        write(record);
        write(record);
        record.close();
        return record;
    }
}
