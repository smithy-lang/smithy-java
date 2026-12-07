/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link MetricsWriter} as an interface: what its defaults do for an implementation that writes only the methods
 * without one, and that a {@link MetricsRecord} behind it is the record it always was.
 */
class MetricsWriterTest {

    private static final CountKey ITEMS = CountKey.of("WriterTestItems");
    private static final CountKey PAYLOAD = CountKey.of("WriterTestPayload", MetricUnit.BYTES);
    private static final TimeKey INVENTORY = TimeKey.of("WriterTestInventory");
    private static final LevelKey QUEUE = LevelKey.of("WriterTestQueue", MetricUnit.PERCENT);
    private static final PropertyKey TIER = PropertyKey.of("WriterTestTier");
    private static final MetricsGroup GROUP = MetricsGroup.of("WriterTestGroup");

    /** The eight methods an implementation must write, and nothing else: each call is kept as a line. */
    static class Minimal implements MetricsWriter {
        final List<String> calls = new ArrayList<>();
        boolean enabled = true;

        @Override
        public boolean isEnabled() {
            return enabled;
        }

        @Override
        public void addCount(String name, double sum, MetricUnit unit, int samples) {
            calls.add("count " + name + " " + sum + " " + unit + " x" + samples);
        }

        @Override
        public void addTimeNanos(String name, long totalNanos, int samples) {
            calls.add("time " + name + " " + totalNanos + " x" + samples);
        }

        @Override
        public void addLevel(String name, double sum, MetricUnit unit, int samples) {
            calls.add("level " + name + " " + sum + " " + unit + " x" + samples);
        }

        @Override
        public void addProperty(String name, Object value) {
            calls.add("property " + name + " " + value);
        }

        @Override
        public MetricsWriter newChild() {
            calls.add("newChild");
            return new Minimal();
        }

        @Override
        public MetricsWriter newChild(MetricsGroup group) {
            calls.add("newChild " + group.name());
            return new Minimal();
        }

        @Override
        public MetricsWriter newUnitOfWork() {
            calls.add("newUnitOfWork");
            return new Minimal();
        }

        @Override
        public void close() {
            calls.add("close");
        }
    }

    // ---- the defaults

    @Test
    void everyShortFormReachesTheMethodThatTakesANumberOfSamples() {
        var writer = new Minimal();

        writer.addCount("A", 2);
        writer.addCount("B", 3, MetricUnit.BYTES);
        writer.addCount("C", 9, MetricUnit.SECONDS, 4);
        writer.addTime("D", Duration.ofMillis(2));
        writer.addTimeNanos("E", 7);
        writer.addTimeNanos("F", 30, 3);
        writer.addLevel("G", 5);
        writer.addLevel("H", 6, MetricUnit.PERCENT);
        writer.addLevel("I", 12, MetricUnit.ONE, 2);
        writer.addProperty("J", "text");

        assertThat(writer.calls).containsExactly(
                "count A 2.0 ONE x1",
                "count B 3.0 BYTES x1",
                "count C 9.0 SECONDS x4",
                "time D 2000000 x1",
                "time E 7 x1",
                "time F 30 x3",
                "level G 5.0 ONE x1",
                "level H 6.0 PERCENT x1",
                "level I 12.0 ONE x2",
                "property J text");
    }

    @Test
    void aKeyIsItsNameAndItsUnit() {
        var writer = new Minimal();

        writer.addCount(ITEMS, 2);
        writer.addCount(PAYLOAD, 512);
        writer.addCount(PAYLOAD, 1024, 2);
        writer.addTime(INVENTORY, Duration.ofNanos(40));
        writer.addTimeNanos(INVENTORY, 7);
        writer.addTimeNanos(INVENTORY, 30, 3);
        writer.addLevel(QUEUE, 50);
        writer.addLevel(QUEUE, 120, 2);
        writer.addProperty(TIER, "Gold");

        assertThat(writer.calls).containsExactly(
                "count WriterTestItems 2.0 ONE x1",
                "count WriterTestPayload 512.0 BYTES x1",
                "count WriterTestPayload 1024.0 BYTES x2",
                "time WriterTestInventory 40 x1",
                "time WriterTestInventory 7 x1",
                "time WriterTestInventory 30 x3",
                "level WriterTestQueue 50.0 PERCENT x1",
                "level WriterTestQueue 120.0 PERCENT x2",
                "property WriterTestTier Gold");
    }

    @Test
    void aTimerAddsItsTimeOnceByNameAndByKey() {
        var writer = new Minimal();

        var byName = writer.startTimer("Named");
        var byKey = writer.startTimer(INVENTORY);
        assertThat(writer.calls).isEmpty();
        byName.close();
        byName.close();
        byKey.close();
        byKey.close();

        assertThat(writer.calls).hasSize(2);
        assertThat(writer.calls.get(0)).startsWith("time Named ").endsWith(" x1");
        assertThat(writer.calls.get(1)).startsWith("time WriterTestInventory ").endsWith(" x1");
    }

    @Test
    void aWriterThatIsNotEnabledStartsNoTimer() {
        var writer = new Minimal();
        writer.enabled = false;

        assertThat(writer.startTimer("Named")).isSameAs(MetricsTimer.none());
        assertThat(writer.startTimer(INVENTORY)).isSameAs(MetricsTimer.none());
        MetricsTimer.none().close();
        assertThat(writer.calls).isEmpty();
    }

    @Test
    void theTimerHelpersCheckWhatTheyAreGiven() {
        var writer = new Minimal();
        assertThatThrownBy(() -> MetricsTimer.start(null, "Named")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> MetricsTimer.start(writer, (String) null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> MetricsTimer.start(writer, (TimeKey) null)).isInstanceOf(NullPointerException.class);
    }

    /**
     * What the interface's documentation says of the defaults: they read a key or a duration before the
     * implementation is asked. So an implementation that inherits them cannot promise to look at nothing once
     * it has ended; one that must, overrides them, as {@link MetricsRecord} does and as a server's guard does
     * for the writers of a factory.
     */
    @Test
    void theDefaultsLookAtAKeyOrADurationBeforeTheImplementationIsAsked() {
        var writer = new Minimal();
        writer.enabled = false;

        assertThatThrownBy(() -> writer.addCount((CountKey) null, 1)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> writer.addLevel((LevelKey) null, 1)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> writer.addTimeNanos((TimeKey) null, 1)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> writer.addTime("Named", null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> writer.addProperty((PropertyKey) null, "x"))
                .isInstanceOf(NullPointerException.class);
        assertThat(writer.calls).isEmpty();
    }

    @Test
    void unwrapGivesTheWriterItselfUnlessItSaysOtherwise() {
        var writer = new Minimal();
        assertThat(writer.unwrap(Minimal.class)).isSameAs(writer);
        assertThat(writer.unwrap(MetricsWriter.class)).isSameAs(writer);
        assertThat(writer.unwrap(MetricsRecord.class)).isNull();
        assertThat(writer.unwrap(String.class)).isNull();
    }

    // ---- a record behind the interface

    @Test
    void aRecordWrittenThroughTheInterfaceHoldsWhatItHoldsWrittenDirectly() {
        var delivered = new ArrayList<MetricsRecord>();
        MetricsRecord direct = MetricsRecord.open(delivered::add);
        MetricsRecord behind = MetricsRecord.open(delivered::add);
        MetricsWriter writer = behind;

        direct.addCount("A", 2);
        writer.addCount("A", 2);
        direct.addCount("B", 3, MetricUnit.BYTES);
        writer.addCount("B", 3, MetricUnit.BYTES);
        direct.addCount("C", 9, MetricUnit.SECONDS, 4);
        writer.addCount("C", 9, MetricUnit.SECONDS, 4);
        direct.addCount(ITEMS, 2);
        writer.addCount(ITEMS, 2);
        direct.addCount(PAYLOAD, 1024, 2);
        writer.addCount(PAYLOAD, 1024, 2);
        direct.addTime("D", Duration.ofMillis(2));
        writer.addTime("D", Duration.ofMillis(2));
        direct.addTimeNanos("E", 7);
        writer.addTimeNanos("E", 7);
        direct.addTimeNanos("F", 30, 3);
        writer.addTimeNanos("F", 30, 3);
        direct.addTime(INVENTORY, Duration.ofNanos(40));
        writer.addTime(INVENTORY, Duration.ofNanos(40));
        direct.addTimeNanos(INVENTORY, 7);
        writer.addTimeNanos(INVENTORY, 7);
        direct.addTimeNanos(INVENTORY, 30, 3);
        writer.addTimeNanos(INVENTORY, 30, 3);
        direct.addLevel("G", 5);
        writer.addLevel("G", 5);
        direct.addLevel("H", 6, MetricUnit.PERCENT);
        writer.addLevel("H", 6, MetricUnit.PERCENT);
        direct.addLevel("I", 12, MetricUnit.ONE, 2);
        writer.addLevel("I", 12, MetricUnit.ONE, 2);
        direct.addLevel(QUEUE, 50);
        writer.addLevel(QUEUE, 50);
        direct.addLevel(QUEUE, 120, 2);
        writer.addLevel(QUEUE, 120, 2);
        direct.addProperty("J", "text");
        writer.addProperty("J", "text");
        direct.addProperty(TIER, 7);
        writer.addProperty(TIER, 7);

        assertThat(behind.metrics()).isEqualTo(direct.metrics()).hasSize(15);
        assertThat(writer.isEnabled()).isTrue();

        writer.close();
        assertThat(delivered).containsExactly(behind);
    }

    @Test
    void aRecordsTimerAndChildThroughTheInterfaceAreTheRecordsOwn() {
        var delivered = new ArrayList<MetricsRecord>();
        MetricsWriter writer = MetricsRecord.open(delivered::add);

        MetricsTimer timer = writer.startTimer(INVENTORY);
        assertThat(timer).isInstanceOf(MetricsRecord.Timer.class);
        timer.close();
        try (var named = writer.startTimer("Named")) {
            assertThat(named).isInstanceOf(MetricsRecord.Timer.class);
        }

        MetricsWriter unit = writer.newUnitOfWork();
        assertThat(unit).isInstanceOf(MetricsRecord.class);
        unit.addCount(ITEMS, 1);
        unit.close();
        assertThat(delivered).hasSize(1);
        assertThat(delivered.get(0).parent()).isSameAs(writer);

        // A child is the same record behind another writer.
        try (MetricsWriter child = writer.newChild()) {
            assertThat(child).isNotInstanceOf(MetricsRecord.class);
            assertThat(child.unwrap(MetricsRecord.class)).isSameAs(writer);
            child.addCount(ITEMS, 1);
        }
        assertThat(delivered).hasSize(1);
        assertThat(((MetricsRecord) writer).count(ITEMS)).isEqualTo(1);

        MetricsRecord record = writer.unwrap(MetricsRecord.class);
        assertThat(record).isSameAs(writer);
        assertThat(record.find(INVENTORY).samples()).isEqualTo(1);
        assertThat(record.find(Metric.Time.class, "Named").samples()).isEqualTo(1);
        assertThat(writer.unwrap(String.class)).isNull();
    }

    @Test
    void theDisabledWriterIsTheDisabledRecord() {
        MetricsWriter disabled = MetricsWriter.disabled();
        assertThat(disabled).isSameAs(MetricsRecord.disabled());
        assertThat(disabled.isEnabled()).isFalse();
        assertThat(disabled.newChild()).isSameAs(disabled);
        assertThat(disabled.newChild(MetricsGroup.of("Group"))).isSameAs(disabled);
        assertThat(disabled.newUnitOfWork()).isSameAs(disabled);
        assertThat(disabled.unwrap(MetricsRecord.class)).isSameAs(MetricsRecord.disabled());
        // It looks at nothing.
        disabled.addCount((CountKey) null, 1);
        disabled.addTime((String) null, null);
        disabled.addProperty((PropertyKey) null, null);
        disabled.close();
    }

    @Test
    void theDisabledWriterAllocatesNothingThroughTheInterface() {
        var threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        MetricsWriter writer = MetricsWriter.disabled();
        long id = Thread.currentThread().threadId();
        long allocated = Long.MAX_VALUE;
        // The first rounds may allocate while the code is compiled; one clean round proves the point.
        for (int attempt = 0; attempt < 20 && allocated != 0; attempt++) {
            long before = threads.getThreadAllocatedBytes(id);
            for (int i = 0; i < 10_000; i++) {
                writer.addCount("A", i);
                writer.addCount(ITEMS, i);
                writer.addCount(PAYLOAD, i, 2);
                writer.addTimeNanos("E", i);
                writer.addTimeNanos(INVENTORY, i);
                writer.addLevel("G", i);
                writer.addLevel(QUEUE, i);
                writer.addProperty("J", "text");
                writer.addProperty(TIER, "text");
                writer.startTimer("Named").close();
                writer.startTimer(INVENTORY).close();
                writer.newChild().close();
                writer.newChild(GROUP).close();
                writer.newUnitOfWork().close();
                writer.isEnabled();
                writer.close();
            }
            allocated = threads.getThreadAllocatedBytes(id) - before;
        }
        assertThat(allocated).isZero();
    }
}
