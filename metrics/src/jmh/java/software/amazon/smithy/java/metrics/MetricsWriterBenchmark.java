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
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import software.amazon.smithy.java.metrics.acmeshaped.AcmeWriter;
import software.amazon.smithy.java.metrics.acmeshaped.SummingAcmeMetrics;

/**
 * What it costs a {@link MetricsRecord} to be written through {@link MetricsWriter} instead of as the final class
 * it is, as a handler now writes it: helpers that take a {@code MetricsWriter} and are not inlined into the
 * benchmark, so that each is one call site with one history, as a handler's is.
 *
 * <p>The plain benchmarks call a helper with a record, in a JVM where that helper has only ever seen records
 * ({@code seen=1}), was first also called with one other implementation ({@code seen=2}), or with two others
 * ({@code seen=3}). They show what a call site's past costs once only records come by.
 *
 * <p>The {@code sustained} benchmarks keep the mix going while they are measured: every call goes to the next of
 * three writers, which are three records ({@code seen=1}), two records and a writer of another class
 * ({@code seen=2}), or a record and writers of two other classes ({@code seen=3}). The other classes pass each
 * call on to a record of their own, so the same entries are written in all three settings. The number is the
 * cost of that mix as a whole. A difference between two settings includes what the call site costs, what the
 * passing on costs (a call, a field and a counter in the other classes) and whatever the compiler does
 * differently with each; it neither isolates nor bounds the call site's own cost.
 *
 * <pre>
 * ./gradlew :metrics:jmh -Pjmh.includes=MetricsWriterBenchmark -Pjmh.profilers=gc -Pjmh.fork=3
 * </pre>
 *
 * <p>Compare {@code seen=1} with the same operation in {@link MetricsRecordBenchmark} ({@code addCountByKey},
 * {@code timerByKey}, {@code childWithOneCount}), which calls the record directly.
 */
@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class MetricsWriterBenchmark {

    private static final MetricsSink NO_OP = record -> {};
    private static final int REPLACE_EVERY = 1 << 24;

    private static final CountKey ITEMS = CountKey.of("ItemsOrdered");
    private static final TimeKey INVENTORY = TimeKey.of("InventoryTime");
    private static final PropertyKey TIER = PropertyKey.of("CustomerTier");

    /** How many implementations of {@link MetricsWriter} the helpers have been called with. */
    @Param({"1", "2", "3"})
    public int seen;

    private MetricsRecord record;
    private int writes;
    /** The three writers the sustained benchmarks go round. */
    private MetricsWriter[] round;
    private int next;

    /** A second and a third implementation, as an application's own or another server's might be. */
    private static final class Other implements MetricsWriter {
        double sum;

        @Override
        public void addCount(String name, double sum, MetricUnit unit, int samples) {
            this.sum += sum;
        }

        @Override
        public void addTimeNanos(String name, long totalNanos, int samples) {
            sum += totalNanos;
        }

        @Override
        public void addLevel(String name, double sum, MetricUnit unit, int samples) {
            this.sum += sum;
        }

        @Override
        public void addProperty(String name, Object value) {
            sum++;
        }

        @Override
        public MetricsWriter newChild() {
            return new Other();
        }

        @Override
        public MetricsWriter newChild(MetricsGroup group) {
            return new Other();
        }

        @Override
        public MetricsWriter newUnitOfWork() {
            return new Other();
        }

        @Override
        public void close() {}
    }

    /** A writer of a class of its own that does what a record does, by asking one. */
    private abstract static class Passing implements MetricsWriter {
        private MetricsRecord record = MetricsRecord.open(NO_OP);
        private int writes;

        final MetricsRecord record() {
            if (++writes == REPLACE_EVERY) {
                writes = 0;
                record = MetricsRecord.open(NO_OP);
            }
            return record;
        }

        @Override
        public void addCount(String name, double sum, MetricUnit unit, int samples) {
            record().addCount(name, sum, unit, samples);
        }

        @Override
        public void addTimeNanos(String name, long totalNanos, int samples) {
            record().addTimeNanos(name, totalNanos, samples);
        }

        @Override
        public void addLevel(String name, double sum, MetricUnit unit, int samples) {
            record().addLevel(name, sum, unit, samples);
        }

        @Override
        public void addProperty(String name, Object value) {
            record().addProperty(name, value);
        }

        @Override
        public MetricsWriter newChild() {
            return record().newChild();
        }

        @Override
        public MetricsWriter newChild(MetricsGroup group) {
            return record().newChild(group);
        }

        @Override
        public MetricsWriter newUnitOfWork() {
            return record().newUnitOfWork();
        }

        @Override
        public void close() {}
    }

    private static final class PassingOne extends Passing {
        @Override
        public void addCount(CountKey key, double value) {
            record().addCount(key, value);
        }

        @Override
        public void addProperty(PropertyKey key, Object value) {
            record().addProperty(key, value);
        }

        @Override
        public MetricsTimer startTimer(TimeKey key) {
            return record().startTimer(key);
        }
    }

    private static final class PassingTwo extends Passing {
        @Override
        public void addCount(CountKey key, double value) {
            record().addCount(key, value);
        }

        @Override
        public void addProperty(PropertyKey key, Object value) {
            record().addProperty(key, value);
        }

        @Override
        public MetricsTimer startTimer(TimeKey key) {
            return record().startTimer(key);
        }
    }

    /** A record that is replaced now and then, behind the class of a record: the first of the round. */
    private MetricsWriter nextOfTheRound() {
        int index = next;
        next = index == 2 ? 0 : index + 1;
        MetricsWriter writer = round[index];
        if (writer instanceof MetricsRecord && ++writes == REPLACE_EVERY) {
            writes = 0;
            for (int i = 0; i < round.length; i++) {
                if (round[i] instanceof MetricsRecord) {
                    round[i] = MetricsRecord.open(NO_OP);
                }
            }
            writer = round[index];
        }
        return writer;
    }

    @Setup
    public void setup() {
        round = switch (seen) {
            case 1 -> new MetricsWriter[] {
                    MetricsRecord.open(NO_OP),
                    MetricsRecord.open(NO_OP),
                    MetricsRecord.open(NO_OP)};
            case 2 -> new MetricsWriter[] {MetricsRecord.open(NO_OP), MetricsRecord.open(NO_OP), new PassingOne()};
            default -> new MetricsWriter[] {MetricsRecord.open(NO_OP), new PassingOne(), new PassingTwo()};
        };
        record = MetricsRecord.open(NO_OP);
        // Give the helpers their history before anything is measured: enough calls with each implementation
        // for the compiler to have seen them all.
        MetricsWriter[] writers = switch (seen) {
            case 1 -> new MetricsWriter[] {MetricsRecord.open(NO_OP)};
            case 2 -> new MetricsWriter[] {MetricsRecord.open(NO_OP), new Other()};
            default -> new MetricsWriter[] {
                    MetricsRecord.open(NO_OP),
                    new Other(),
                    new AcmeWriter(new SummingAcmeMetrics.Factory().newMetrics())};
        };
        for (int i = 0; i < 300_000; i++) {
            MetricsWriter writer = writers[i % writers.length];
            write(writer);
            property(writer);
            timer(writer);
            child(writer);
        }
    }

    private MetricsRecord record() {
        if (++writes == REPLACE_EVERY) {
            writes = 0;
            record = MetricsRecord.open(NO_OP);
        }
        return record;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static void write(MetricsWriter metrics) {
        metrics.addCount(ITEMS, 3);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static void property(MetricsWriter metrics) {
        metrics.addProperty(TIER, "Gold");
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static void timer(MetricsWriter metrics) {
        try (var timer = metrics.startTimer(INVENTORY)) {
            // Nothing is timed: this measures the timer.
        }
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static void child(MetricsWriter metrics) {
        try (var child = metrics.newChild()) {
            child.addCount(ITEMS, 1);
        }
    }

    @Benchmark
    public void addCountByKey() {
        write(record());
    }

    @Benchmark
    public void addPropertyByKey() {
        property(record());
    }

    @Benchmark
    public void timerByKey() {
        timer(record());
    }

    @Benchmark
    public void childWithOneCount() {
        child(record());
    }

    // ---- the mix kept up while it is measured; these have helpers of their own, with their own history

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static void writeSustained(MetricsWriter metrics) {
        metrics.addCount(ITEMS, 3);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static void propertySustained(MetricsWriter metrics) {
        metrics.addProperty(TIER, "Gold");
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static void timerSustained(MetricsWriter metrics) {
        try (var timer = metrics.startTimer(INVENTORY)) {
            // Nothing is timed: this measures the timer.
        }
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static void childSustained(MetricsWriter metrics) {
        try (var child = metrics.newChild()) {
            child.addCount(ITEMS, 1);
        }
    }

    @Benchmark
    public void sustainedAddCountByKey() {
        writeSustained(nextOfTheRound());
    }

    @Benchmark
    public void sustainedAddPropertyByKey() {
        propertySustained(nextOfTheRound());
    }

    @Benchmark
    public void sustainedTimerByKey() {
        timerSustained(nextOfTheRound());
    }

    @Benchmark
    public void sustainedChildWithOneCount() {
        childSustained(nextOfTheRound());
    }
}
