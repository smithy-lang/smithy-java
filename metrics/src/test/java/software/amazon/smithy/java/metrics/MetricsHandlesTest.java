/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A record, a child of it and a child with a group are one type: code that is given a {@link MetricsRecord} writes and
 * reads the same through each.
 */
class MetricsHandlesTest {

    private static final CountKey ITEMS = CountKey.of("Handles.Items");
    private static final CountKey PAYLOAD = CountKey.of("Handles.Payload", MetricUnit.BYTES);
    private static final TimeKey INVENTORY = TimeKey.of("Handles.Inventory");
    private static final LevelKey QUEUE = LevelKey.of("Handles.Queue");
    private static final PropertyKey TIER = PropertyKey.of("Handles.Tier");
    private static final MetricsGroup GROUP = MetricsGroup.of("Dependency", Map.of("Name", "Payments"));

    /** One of every method that writes. */
    private static void write(MetricsRecord metrics) {
        metrics.addCount("A", 2);
        metrics.addCount("B", 3, MetricUnit.BYTES);
        metrics.addCount("C", 9, MetricUnit.SECONDS, 4);
        metrics.addCount(ITEMS, 2);
        metrics.addCount(PAYLOAD, 1024, 2);
        metrics.addTime("D", Duration.ofMillis(2));
        metrics.addTimeNanos("E", 7);
        metrics.addTimeNanos("F", 30, 3);
        metrics.addTime(INVENTORY, Duration.ofNanos(40));
        metrics.addTimeNanos(INVENTORY, 7);
        metrics.addTimeNanos(INVENTORY, 30, 3);
        metrics.addLevel("G", 5);
        metrics.addLevel("H", 6, MetricUnit.PERCENT);
        metrics.addLevel("I", 12, MetricUnit.ONE, 2);
        metrics.addLevel(QUEUE, 50);
        metrics.addLevel(QUEUE, 120, 2);
        metrics.addProperty("J", "text");
        metrics.addProperty(TIER, 7);
    }

    /** Every read of entries gives the same through both. */
    private static void assertReadsTheSame(MetricsRecord one, MetricsRecord other) {
        assertThat(one.metrics()).isEqualTo(other.metrics());
        assertThat(visited(one)).isEqualTo(visited(other));
        assertThat(one.count("B")).isEqualTo(other.count("B"));
        assertThat(one.count(ITEMS)).isEqualTo(other.count(ITEMS));
        assertThat(one.time("D")).isEqualTo(other.time("D"));
        assertThat(one.time(INVENTORY)).isEqualTo(other.time(INVENTORY));
        assertThat(one.timeNanos("F")).isEqualTo(other.timeNanos("F"));
        assertThat(one.timeNanos(INVENTORY)).isEqualTo(other.timeNanos(INVENTORY));
        assertThat(one.property("J")).isEqualTo(other.property("J"));
        assertThat(one.property(TIER)).isEqualTo(other.property(TIER));
        assertThat(one.find(Metric.Level.class, "I")).isEqualTo(other.find(Metric.Level.class, "I"));
        assertThat(one.find(ITEMS)).isEqualTo(other.find(ITEMS));
        assertThat(one.find(INVENTORY)).isEqualTo(other.find(INVENTORY));
        assertThat(one.find(QUEUE)).isEqualTo(other.find(QUEUE));
        assertThat(one.find(TIER)).isEqualTo(other.find(TIER));
    }

    private static List<String> visited(MetricsRecord record) {
        var seen = new ArrayList<String>();
        record.forEach(new MetricsVisitor() {
            @Override
            public void count(String name, double sum, int samples, MetricUnit unit) {
                seen.add(name + sum + samples + unit);
            }

            @Override
            public void property(String name, String value) {
                seen.add(name + value);
            }
        });
        return seen;
    }

    @Test
    void everyWriteAndReadIsTheSameThroughARecordAChildAndAGroupsChild() {
        MetricsRecord direct = MetricsRecord.open(record -> {});
        write(direct);
        assertThat(direct.metrics()).hasSize(15);

        MetricsRecord record = MetricsRecord.open(r -> {});
        MetricsRecord child = record.newChild();
        write(child);
        assertReadsTheSame(child, direct);
        // What the child wrote is the record's.
        assertReadsTheSame(record, direct);

        MetricsRecord grouped = record.newChild(GROUP);
        assertThat(grouped.metrics()).isEmpty();
        assertThat(grouped.count("A")).isZero();
        write(grouped);
        assertReadsTheSame(grouped, direct);
        assertThat(record.metrics(GROUP)).isEqualTo(direct.metrics());
        // Apart from the record's own.
        assertReadsTheSame(record, direct);

        // The reads are the same when the children are closed, and when the record is delivered.
        child.close();
        assertReadsTheSame(child, direct);
        grouped.close();
        record.close();
        direct.close();
        assertReadsTheSame(child, direct);
        assertReadsTheSame(grouped, direct);
        assertReadsTheSame(record, direct);
    }

    @Test
    void whatIsNotAnEntryIsTheRecordsThroughAChild() throws Exception {
        MetricsRecord request = MetricsRecord.open(r -> {});
        MetricsRecord unit = request.newUnitOfWork();
        MetricsRecord child = unit.newChild(GROUP);
        child.addCount("A", 1);
        unit.addCount("B", 1);

        assertThat(child.root()).isSameAs(request);
        assertThat(child.parent()).isSameAs(request);
        assertThat(child.startTime()).isEqualTo(unit.startTime());
        assertThat(child.startNanos()).isEqualTo(unit.startNanos());
        assertThat(child.groups()).containsExactly(GROUP);
        assertThat(child.metrics(MetricsGroup.DEFAULT)).isEqualTo(unit.metrics());
        assertThat(child.metrics(GROUP)).isEqualTo(child.metrics());
        assertThat(child.isEnabled()).isTrue();
        assertThat(child.isOpen()).isTrue();
        // A unit of work that is started from a child belongs to the record.
        MetricsRecord own = child.newUnitOfWork();
        assertThat(own.parent()).isSameAs(unit);
        own.close();

        // The monitor is asked for as it is on the record: a visitor never runs under it.
        synchronized (unit) {
            assertThatThrownBy(() -> child.forEach(new MetricsVisitor() {})).isInstanceOf(IllegalStateException.class);
        }

        // A child has an end of its own, and nobody has a key to it.
        child.close(new Object());
        assertThat(child.isOpen()).isTrue();
        child.close();
        assertThat(child.isOpen()).isFalse();
        assertThat(unit.isOpen()).isTrue();
        unit.close();
        assertThat(child.duration()).isEqualTo(unit.duration());
        assertThat(child.isComplete()).isTrue();
        assertThat(child.unclosedChildren()).isZero();
        assertThat(child.unclosedChildSites()).isEmpty();
        request.close();
    }

    @Test
    void aChildSaysSoAndSaysWhatItReads() {
        MetricsRecord record = MetricsRecord.open(r -> {});
        MetricsRecord child = record.newChild(GROUP);
        child.addCount("A", 1);
        assertThat(child).hasToString("MetricsRecord[child, open, A=1.0]");
        assertThat(record).hasToString("MetricsRecord[open]");
        child.close();
        assertThat(child).hasToString("MetricsRecord[child, closed, A=1.0]");
        record.close();
    }

    @Test
    void theSinkIsGivenTheRecordAndNotTheChildThatClosedLast() {
        var delivered = new ArrayList<MetricsRecord>();
        MetricsRecord record = MetricsRecord.open(delivered::add);
        MetricsRecord child = record.newChild(GROUP);
        record.close();
        child.close();
        assertThat(delivered).hasSize(1);
        assertThat(delivered.get(0)).isSameAs(record);
    }

    @Test
    void aTimerOfAChildAddsNothingOnceTheChildIsClosed() {
        MetricsRecord record = MetricsRecord.open(r -> {});
        MetricsRecord child = record.newChild();
        child.startTimer(INVENTORY).close();
        child.startTimer("Named").close();
        MetricsTimer late = child.startTimer("Late");
        child.close();
        late.close();
        assertThat(record.find(INVENTORY).samples()).isEqualTo(1);
        assertThat(record.find(Metric.Time.class, "Named").samples()).isEqualTo(1);
        assertThat(record.time("Late")).isNull();
        assertThat(child.startTimer("Late")).isSameAs(MetricsRecord.disabled().startTimer("Late"));
        record.close();
    }

    /** A short form that called another from the shared class would be one call site for the whole JVM. */
    @Test
    void everyMethodThatWritesIsTheImplementationsOwn() {
        for (Method method : MetricsRecord.class.getDeclaredMethods()) {
            if (Modifier.isPublic(method.getModifiers()) && !Modifier.isStatic(method.getModifiers())) {
                assertThat(Modifier.isAbstract(method.getModifiers())).as(method.toString()).isTrue();
            }
        }
    }

    @Test
    void theDisabledRecordLooksAtNothing() {
        MetricsRecord disabled = MetricsRecord.disabled();
        assertThat(disabled.isEnabled()).isFalse();
        assertThat(disabled.newChild()).isSameAs(disabled);
        assertThat(disabled.newChild(GROUP)).isSameAs(disabled);
        assertThat(disabled.newUnitOfWork()).isSameAs(disabled);
        disabled.addCount((CountKey) null, 1);
        disabled.addTime((String) null, null);
        disabled.addProperty((PropertyKey) null, null);
        disabled.close();
    }

    @Test
    void theDisabledRecordAllocatesNothing() {
        var threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        MetricsRecord disabled = MetricsRecord.disabled();
        long id = Thread.currentThread().threadId();
        long allocated = Long.MAX_VALUE;
        // The first rounds may allocate while the code is compiled; one clean round proves the point.
        for (int attempt = 0; attempt < 20 && allocated != 0; attempt++) {
            long before = threads.getThreadAllocatedBytes(id);
            for (int i = 0; i < 10_000; i++) {
                disabled.addCount("A", i);
                disabled.addCount(ITEMS, i);
                disabled.addCount(PAYLOAD, i, 2);
                disabled.addTimeNanos("E", i);
                disabled.addTimeNanos(INVENTORY, i);
                disabled.addLevel("G", i);
                disabled.addLevel(QUEUE, i);
                disabled.addProperty("J", "text");
                disabled.addProperty(TIER, "text");
                disabled.startTimer("Named").close();
                disabled.startTimer(INVENTORY).close();
                disabled.newChild().close();
                disabled.newChild(GROUP).close();
                disabled.newUnitOfWork().close();
                disabled.isEnabled();
                disabled.close();
            }
            allocated = threads.getThreadAllocatedBytes(id) - before;
        }
        assertThat(allocated).isZero();
    }
}
