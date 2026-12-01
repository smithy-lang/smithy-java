/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.metrics.MetricsWriter;
import software.amazon.smithy.java.metrics.PropertyKey;
import software.amazon.smithy.java.metrics.TimeKey;
import software.amazon.smithy.java.metrics.acmeshaped.AcmeWriter;
import software.amazon.smithy.java.metrics.acmeshaped.SummingAcmeMetrics;

/**
 * What the guard costs by itself: one operation on the writer a factory makes (the Acme-shaped bridge over an
 * object that adds up), alone, and through the {@link GuardedWriter} the server puts in front of it. Next to
 * them, the same operation on a {@link MetricsRecord}, which is what a server with a sink writes to, and the
 * bare writer behind two atomic operations, which is what the coordination costs that Acme's own
 * {@code ClosureTolerantMetrics} puts in front of a metrics object.
 *
 * <pre>
 * ./gradlew :server:server-core:jmh -Pjmh.includes=GuardedWriterBenchmark -Pjmh.profilers=gc -Pjmh.fork=3
 * </pre>
 */
@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class GuardedWriterBenchmark {

    private static final MetricsSink NO_OP = record -> {};
    private static final int REPLACE_EVERY = 1 << 24;

    private static final CountKey ITEMS = CountKey.of("ItemsOrdered");
    private static final TimeKey INVENTORY = TimeKey.of("InventoryTime");
    private static final PropertyKey TIER = PropertyKey.of("CustomerTier");

    private final SummingAcmeMetrics.Factory acme = new SummingAcmeMetrics.Factory();
    private MetricsRecord record;
    private int writes;
    private MetricsWriter unit;
    private GuardedWriter guard;
    private Counted counted;

    /** A writer behind a count of the calls under way, kept with two atomic operations a call. */
    private static final class Counted {
        private static final AtomicIntegerFieldUpdater<Counted> STATE =
                AtomicIntegerFieldUpdater.newUpdater(Counted.class, "state");
        private final MetricsWriter unit;
        private volatile int state = 1;

        Counted(MetricsWriter unit) {
            this.unit = unit;
        }

        void addCount(CountKey key, double value) {
            if (state < 0 || STATE.getAndIncrement(this) < 0) {
                return;
            }
            try {
                unit.addCount(key, value);
            } finally {
                STATE.getAndDecrement(this);
            }
        }
    }

    @Setup
    public void setup() {
        record = MetricsRecord.open(NO_OP);
        unit = new AcmeWriter(acme.newMetrics());
        guard = GuardedWriter.adopt(new AcmeWriter(acme.newMetrics()), false);
        counted = new Counted(new AcmeWriter(acme.newMetrics()));
    }

    private MetricsRecord record() {
        if (++writes == REPLACE_EVERY) {
            writes = 0;
            record = MetricsRecord.open(NO_OP);
        }
        return record;
    }

    // ---- a count by key

    @Benchmark
    public void addCountOnARecord() {
        record().addCount(ITEMS, 3);
    }

    @Benchmark
    public void addCountOnTheUnit() {
        unit.addCount(ITEMS, 3);
    }

    @Benchmark
    public void addCountThroughTheGuard() {
        guard.addCount(ITEMS, 3);
    }

    @Benchmark
    public void addCountBehindTwoAtomicOperations() {
        counted.addCount(ITEMS, 3);
    }

    // ---- a property by key

    @Benchmark
    public void addPropertyOnARecord() {
        record().addProperty(TIER, "Gold");
    }

    @Benchmark
    public void addPropertyOnTheUnit() {
        unit.addProperty(TIER, "Gold");
    }

    @Benchmark
    public void addPropertyThroughTheGuard() {
        guard.addProperty(TIER, "Gold");
    }

    // ---- a timer

    @Benchmark
    public void timerOnARecord() {
        record().startTimer(INVENTORY).close();
    }

    @Benchmark
    public void timerOnTheUnit() {
        unit.startTimer(INVENTORY).close();
    }

    @Benchmark
    public void timerThroughTheGuard() {
        guard.startTimer(INVENTORY).close();
    }

    // ---- a child with one count

    @Benchmark
    public void childOnARecord() {
        try (var child = record().newChild()) {
            child.addCount(ITEMS, 1);
        }
    }

    @Benchmark
    public void childOnTheUnit() {
        try (var child = unit.newChild()) {
            child.addCount(ITEMS, 1);
        }
    }

    @Benchmark
    public void childThroughTheGuard() {
        try (var child = guard.newChild()) {
            child.addCount(ITEMS, 1);
        }
    }

    // ---- the server's batch: one admission, then the unit directly

    @Benchmark
    public void tenCountsOnTheUnit() {
        MetricsWriter unit = this.unit;
        for (int i = 0; i < 10; i++) {
            unit.addCount(ITEMS, i);
        }
    }

    @Benchmark
    public void tenCountsInOneAdmission() {
        GuardedWriter guard = this.guard;
        Throwable failure = null;
        int after = 0;
        synchronized (guard) {
            if (guard.begin()) {
                try {
                    MetricsWriter unit = guard.unit;
                    for (int i = 0; i < 10; i++) {
                        unit.addCount(ITEMS, i);
                    }
                } catch (Throwable t) {
                    failure = guard.fail(t);
                }
                after = guard.finish();
            }
        }
        if (failure != null || after != 0) {
            guard.after(failure, after);
        }
    }

    @Benchmark
    public void tenCountsThroughTheGuardOneByOne() {
        GuardedWriter guard = this.guard;
        for (int i = 0; i < 10; i++) {
            guard.addCount(ITEMS, i);
        }
    }
}
