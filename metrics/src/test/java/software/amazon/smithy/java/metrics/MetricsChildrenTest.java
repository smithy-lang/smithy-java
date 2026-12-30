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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Children of a record: what they write, when the record is delivered, and what happens to one left open. */
class MetricsChildrenTest {

    private static final CountKey ITEMS = CountKey.of("ChildrenTestItems");
    private static final TimeKey CALL = TimeKey.of("ChildrenTestCall");
    private static final LevelKey DEPTH = LevelKey.of("ChildrenTestDepth");
    private static final PropertyKey TIER = PropertyKey.of("ChildrenTestTier");
    private static final MetricsGroup PAYMENTS = MetricsGroup.of("Dependency", Map.of("Name", "Payments"));
    private static final MetricsGroup INVENTORY = MetricsGroup.of("Dependency", Map.of("Name", "Inventory"));

    private final List<MetricsRecord> delivered = new CopyOnWriteArrayList<>();
    private final List<Thread> deliveredOn = new CopyOnWriteArrayList<>();
    private final MetricsSink sink = record -> {
        delivered.add(record);
        deliveredOn.add(Thread.currentThread());
    };

    @AfterEach
    void restore() {
        MetricsRecord.starter = MetricsRecord::startDelivery;
        MetricsRecord.timer(null);
        LeakDetector.rate(LeakDetector.DEFAULT_RATE);
    }

    private static MetricsLayout grace(Duration grace) {
        return MetricsLayout.of().childGrace(grace);
    }

    private void awaitDelivered(int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (delivered.size() < count && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertThat(delivered).hasSize(count);
    }

    // ---- what a child writes

    @Test
    void whatAChildWritesAddsToTheRecordsEntries() {
        var record = MetricsRecord.open(sink);
        record.addCount(ITEMS, 2);
        record.addTimeNanos(CALL, 100);
        record.addLevel(DEPTH, 4);
        record.addProperty(TIER, "owner");
        record.addCount("ByName", 1);

        MetricsWriter child = record.newChild();
        child.addCount(ITEMS, 3);
        child.addCount(ITEMS, 10, 4);
        child.addTimeNanos(CALL, 50);
        child.addTime(CALL, Duration.ofNanos(25));
        child.addTimeNanos(CALL, 30, 2);
        child.addLevel(DEPTH, 6);
        child.addLevel(DEPTH, 20, 2);
        child.addProperty(TIER, "child");
        child.addCount("ByName", 1);
        child.addCount("ByName", 1, MetricUnit.ONE);
        child.addCount("ByName", 2, MetricUnit.ONE, 2);
        child.addTimeNanos("TimeByName", 7);
        child.addTime("TimeByName", Duration.ofNanos(3));
        child.addTimeNanos("TimeByName", 10, 2);
        child.addLevel("LevelByName", 1);
        child.addLevel("LevelByName", 2, MetricUnit.ONE);
        child.addLevel("LevelByName", 3, MetricUnit.ONE, 3);
        child.addProperty("PropertyByName", 7);
        try (var timer = child.startTimer("Timer")) {
            assertThat(timer).isNotNull();
        }
        try (var timer = child.startTimer(CALL)) {
            assertThat(timer).isNotNull();
        }
        // The child's entries are the record's, before either is closed.
        assertThat(record.count(ITEMS)).isEqualTo(15);
        child.close();
        record.close();

        assertThat(delivered).containsExactly(record);
        assertThat(record.find(ITEMS)).isEqualTo(new Metric.Count(ITEMS.name(), 15, 6, MetricUnit.ONE));
        assertThat(record.find(CALL).samples()).isEqualTo(6);
        assertThat(record.timeNanos(CALL)).isGreaterThanOrEqualTo(205);
        assertThat(record.find(DEPTH)).isEqualTo(new Metric.Level(DEPTH.name(), 30, 4, MetricUnit.ONE));
        assertThat(record.property(TIER)).isEqualTo("child");
        assertThat(record.find(Metric.Count.class, "ByName"))
                .isEqualTo(new Metric.Count("ByName", 5, 5, MetricUnit.ONE));
        assertThat(record.find(Metric.Time.class, "TimeByName"))
                .isEqualTo(new Metric.Time("TimeByName", Duration.ofNanos(20), 4));
        assertThat(record.find(Metric.Level.class, "LevelByName"))
                .isEqualTo(new Metric.Level("LevelByName", 6, 5, MetricUnit.ONE));
        assertThat(record.property("PropertyByName")).isEqualTo("7");
        assertThat(record.find(Metric.Time.class, "Timer").samples()).isEqualTo(1);
        assertThat(record.groups()).isEmpty();
        assertThat(record.isComplete()).isTrue();
    }

    @Test
    void aChildWritesIntoTheSlotsOfALayout() {
        var layout = MetricsLayout.of(ITEMS, TIER);
        var record = layout.open(sink);
        try (MetricsWriter child = record.newChild()) {
            child.addCount(ITEMS, 4);
            child.addProperty(TIER.name(), "by name");
        }
        layout.close(record);
        assertThat(record.count(ITEMS)).isEqualTo(4);
        assertThat(record.property(TIER)).isEqualTo("by name");
    }

    @Test
    void aChildIsNotARecordAndUnwrapsToItsRecord() {
        var record = MetricsRecord.open(sink);
        MetricsWriter child = record.newChild();
        MetricsWriter grouped = record.newChild(PAYMENTS);
        assertThat(child).isNotInstanceOf(MetricsRecord.class);
        assertThat(child.isEnabled()).isTrue();
        assertThat(child.unwrap(MetricsRecord.class)).isSameAs(record);
        assertThat(grouped.unwrap(MetricsRecord.class)).isSameAs(record);
        assertThat(child.unwrap(MetricsWriter.class)).isSameAs(record);
        assertThat(child.unwrap(String.class)).isNull();
        assertThat(child.toString()).contains("open");
        child.close();
        assertThat(child.toString()).contains("closed");
        grouped.close();
        record.close();
    }

    // ---- groups

    @Test
    void aGroupsEntriesAreKeptApartAndEveryChildOfTheGroupWritesToThem() {
        var record = MetricsRecord.open(sink);
        record.addCount(ITEMS, 1);
        MetricsWriter first = record.newChild(PAYMENTS);
        MetricsWriter second = record.newChild(MetricsGroup.of("Dependency", Map.of("Name", "Payments")));
        MetricsWriter other = record.newChild(INVENTORY);
        first.addCount(ITEMS, 2);
        second.addCount(ITEMS, 3);
        first.addProperty(TIER, "first");
        second.addProperty(TIER, "second");
        first.addTimeNanos(CALL, 10);
        second.addLevel("Depth", 8, MetricUnit.ONE, 2);
        other.addCount(ITEMS, 100);
        first.close();
        // Opened again after the first of its children has closed: the same entries.
        try (MetricsWriter again = record.newChild(PAYMENTS)) {
            again.addCount(ITEMS, 5);
        }
        second.close();
        other.close();
        // A group that is opened and never written to is there, and empty.
        record.newChild(MetricsGroup.of("Unused")).close();
        record.close();

        assertThat(record.count(ITEMS)).isEqualTo(1);
        assertThat(record.property(TIER)).isNull();
        assertThat(record.metrics()).containsExactly(new Metric.Count(ITEMS.name(), 1, 1, MetricUnit.ONE));
        assertThat(record.groups()).containsExactly(PAYMENTS, INVENTORY, MetricsGroup.of("Unused"));
        assertThat(record.metrics(PAYMENTS)).containsExactly(
                new Metric.Count(ITEMS.name(), 10, 3, MetricUnit.ONE),
                new Metric.Property(TIER.name(), "second"),
                new Metric.Time(CALL.name(), Duration.ofNanos(10), 1),
                new Metric.Level("Depth", 8, 2, MetricUnit.ONE));
        assertThat(record.metrics(INVENTORY)).containsExactly(new Metric.Count(ITEMS.name(), 100, 1, MetricUnit.ONE));
        assertThat(record.metrics(MetricsGroup.of("Unused"))).isEmpty();
        assertThat(record.metrics(MetricsGroup.of("Absent"))).isEmpty();
        assertThat(record.metrics(MetricsGroup.DEFAULT)).isEqualTo(record.metrics());

        var visited = new ArrayList<String>();
        var visitor = new MetricsVisitor() {
            @Override
            public void count(String name, double sum, int samples, MetricUnit unit) {
                visited.add(name + "=" + sum);
            }
        };
        record.forEach(PAYMENTS, visitor);
        record.forEach(MetricsGroup.of("Absent"), visitor);
        record.forEach(MetricsGroup.DEFAULT, visitor);
        assertThat(visited).containsExactly(ITEMS.name() + "=10.0", ITEMS.name() + "=1.0");
    }

    @Test
    void groupsAreReadWhileTheRecordIsOpen() {
        var record = MetricsRecord.open(sink);
        assertThat(record.groups()).isEmpty();
        MetricsWriter child = record.newChild(PAYMENTS);
        child.addCount(ITEMS, 2);
        List<MetricsGroup> before = record.groups();
        assertThat(before).containsExactly(PAYMENTS);
        assertThat(record.metrics(PAYMENTS)).hasSize(1);
        record.newChild(INVENTORY).close();
        // The list that was read does not change.
        assertThat(before).containsExactly(PAYMENTS);
        assertThat(record.groups()).containsExactly(PAYMENTS, INVENTORY);
        assertThatThrownBy(() -> before.add(INVENTORY)).isInstanceOf(UnsupportedOperationException.class);
        child.close();
        record.close();
    }

    @Test
    void theDefaultGroupIsTheRecordItselfAndAChildOfAChildIsInTheDefaultGroup() {
        var record = MetricsRecord.open(sink);
        try (MetricsWriter child = record.newChild(MetricsGroup.DEFAULT)) {
            child.addCount(ITEMS, 1);
        }
        try (MetricsWriter grouped = record.newChild(PAYMENTS);
                MetricsWriter nested = grouped.newChild();
                MetricsWriter nestedGrouped = nested.newChild(PAYMENTS)) {
            nested.addCount(ITEMS, 1);
            nestedGrouped.addCount(ITEMS, 7);
        }
        record.close();
        assertThat(record.count(ITEMS)).isEqualTo(2);
        assertThat(record.groups()).containsExactly(PAYMENTS);
        assertThat(record.metrics(PAYMENTS)).containsExactly(new Metric.Count(ITEMS.name(), 7, 1, MetricUnit.ONE));
    }

    @Test
    void aGroupIsItsNameAndItsAttributes() {
        assertThat(MetricsGroup.of("")).isSameAs(MetricsGroup.DEFAULT);
        assertThat(MetricsGroup.of("", Map.of())).isSameAs(MetricsGroup.DEFAULT);
        assertThat(MetricsGroup.DEFAULT.isDefault()).isTrue();
        assertThat(MetricsGroup.DEFAULT.name()).isEmpty();
        var group = MetricsGroup.of("G", Map.of("b", "2", "a", "1"));
        assertThat(group.isDefault()).isFalse();
        assertThat(group.name()).isEqualTo("G");
        assertThat(group.attributes()).containsExactly(Map.entry("a", "1"), Map.entry("b", "2"));
        assertThatThrownBy(() -> group.attributes().put("c", "3")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(group).isEqualTo(MetricsGroup.of("G", Map.of("a", "1", "b", "2")))
                .hasSameHashCodeAs(MetricsGroup.of("G", Map.of("a", "1", "b", "2")))
                .isNotEqualTo(MetricsGroup.of("G"))
                .isNotEqualTo(MetricsGroup.of("G", Map.of("a", "1")))
                .isNotEqualTo(MetricsGroup.of("H", Map.of("a", "1", "b", "2")))
                .isNotEqualTo("G");
        assertThat(MetricsGroup.of("G")).isEqualTo(MetricsGroup.of("G", Map.of()));
        assertThat(group.toString()).contains("G").contains("a=1");
        assertThat(MetricsGroup.of("G").toString()).isEqualTo("MetricsGroup[G]");
        // An empty name with attributes is a group of its own.
        assertThat(MetricsGroup.of("", Map.of("a", "1")).isDefault()).isFalse();

        assertThatThrownBy(() -> MetricsGroup.of(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> MetricsGroup.of("G", null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> MetricsGroup.of("G", Map.of("", "1"))).isInstanceOf(IllegalArgumentException.class);
        var nullValue = new HashMap<String, String>();
        nullValue.put("a", null);
        assertThatThrownBy(() -> MetricsGroup.of("G", nullValue)).isInstanceOf(NullPointerException.class);
        var nullName = new HashMap<String, String>();
        nullName.put(null, "1");
        assertThatThrownBy(() -> MetricsGroup.of("G", nullName)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> MetricsRecord.open(sink).newChild(null)).isInstanceOf(NullPointerException.class);
        var record = MetricsRecord.open(sink);
        MetricsWriter open = record.newChild();
        assertThatThrownBy(() -> open.newChild(null)).isInstanceOf(NullPointerException.class);
        // A writer that has ended looks at none of its arguments, a group included.
        MetricsWriter closed = record.newChild();
        closed.close();
        assertThat(closed.newChild(null)).isSameAs(MetricsWriter.disabled());
        record.close();
        assertThat(record.newChild(null)).isSameAs(MetricsWriter.disabled());
        open.close();
        assertThat(open.newChild(null)).isSameAs(MetricsWriter.disabled());
        assertThat(record.newChild(null)).isSameAs(MetricsWriter.disabled());
        assertThat(MetricsWriter.disabled().newChild(null)).isSameAs(MetricsWriter.disabled());
    }

    // ---- when the record is delivered

    @Test
    void theRecordIsDeliveredWhenTheOwnerAndEveryChildHaveClosedWhoeverIsLast() throws Exception {
        // The owner last.
        var first = MetricsRecord.open(sink);
        MetricsWriter child = first.newChild();
        child.close();
        assertThat(delivered).isEmpty();
        first.close();
        assertThat(delivered).containsExactly(first);

        // A child last, on its own thread.
        var second = MetricsRecord.open(sink);
        MetricsWriter one = second.newChild();
        MetricsWriter two = second.newChild(PAYMENTS);
        second.close();
        assertThat(second.isOpen()).isFalse();
        one.addCount(ITEMS, 1);
        one.close();
        assertThat(delivered).containsExactly(first);
        two.addCount(ITEMS, 2);
        var closer = new Thread(two::close, "closer");
        closer.start();
        closer.join();
        assertThat(delivered).containsExactly(first, second);
        assertThat(deliveredOn.get(1)).isSameAs(closer);
        assertThat(second.count(ITEMS)).isEqualTo(1);
        assertThat(second.metrics(PAYMENTS)).hasSize(1);
        assertThat(second.isComplete()).isTrue();
        assertThat(second.unclosedChildren()).isZero();
        assertThat(MetricsRecord.waiting()).isZero();
    }

    @Test
    void aChildMadeFromAChildAfterTheOwnerClosedKeepsTheRecordToo() {
        var record = MetricsRecord.open(sink);
        MetricsWriter child = record.newChild();
        record.close();
        MetricsWriter nested = child.newChild();
        assertThat(nested).isNotSameAs(MetricsWriter.disabled());
        child.close();
        assertThat(delivered).isEmpty();
        nested.addCount(ITEMS, 1);
        nested.close();
        assertThat(delivered).containsExactly(record);
        assertThat(record.count(ITEMS)).isEqualTo(1);
    }

    @Test
    void closingTwiceDoesNothingTheSecondTime() {
        var record = MetricsRecord.open(sink);
        MetricsWriter one = record.newChild();
        MetricsWriter two = record.newChild();
        one.close();
        one.close();
        record.close();
        record.close();
        // The second close of the first child did not count for the second child.
        assertThat(delivered).isEmpty();
        two.close();
        two.close();
        assertThat(delivered).containsExactly(record);
        assertThat(MetricsRecord.waiting()).isZero();
    }

    @Test
    void aWriterThatHasEndedDropsWritesAndMakesNoChildren() {
        var record = MetricsRecord.open(sink);
        MetricsWriter child = record.newChild();
        MetricsWriter open = record.newChild(PAYMENTS);
        child.addCount(ITEMS, 1);
        child.close();
        child.addCount(ITEMS, 100);
        child.addCount("Late", 1);
        child.addTimeNanos(CALL, 1);
        child.addLevel(DEPTH, 1);
        child.addProperty(TIER, "late");
        child.addProperty("Late", new Object() {
            @Override
            public String toString() {
                throw new AssertionError("a value written to a closed child is not looked at");
            }
        });
        assertThat(child.startTimer(CALL)).isSameAs(MetricsTimer.none());
        assertThat(child.startTimer("Late")).isSameAs(MetricsTimer.none());
        assertThat(child.newChild()).isSameAs(MetricsWriter.disabled());
        assertThat(child.newChild(PAYMENTS)).isSameAs(MetricsWriter.disabled());

        // A timer that outlives its child adds nothing.
        MetricsTimer timer = open.startTimer("Outlives");
        record.close();
        // The owner's writer has ended, though the record waits for a child.
        record.addCount(ITEMS, 100);
        record.addProperty(TIER, "late");
        assertThat(record.startTimer(CALL).getClass()).isEqualTo(record.startTimer("x").getClass());
        assertThat(record.newChild()).isSameAs(MetricsWriter.disabled());
        assertThat(record.newChild(PAYMENTS)).isSameAs(MetricsWriter.disabled());
        assertThat(record.isOpen()).isFalse();
        assertThat(record.toString()).contains("ended");
        open.close();
        timer.close();

        assertThat(delivered).containsExactly(record);
        assertThat(record.metrics()).containsExactly(new Metric.Count(ITEMS.name(), 1, 1, MetricUnit.ONE));
        assertThat(record.metrics(PAYMENTS)).isEmpty();
        // Delivered: nothing makes a child of it.
        assertThat(open.newChild()).isSameAs(MetricsWriter.disabled());
        assertThat(record.newChild()).isSameAs(MetricsWriter.disabled());
    }

    @Test
    void aUnitOfWorkOfItsOwnDoesNotHoldTheRecordAndIsNotHeldByIt() {
        var record = MetricsRecord.open(sink);
        MetricsWriter child = record.newChild();
        MetricsRecord early = record.newUnitOfWork();
        MetricsRecord fromChild = (MetricsRecord) child.newUnitOfWork();
        early.addCount(ITEMS, 1);
        child.close();
        record.close();
        assertThat(delivered).containsExactly(record);
        MetricsRecord late = record.newUnitOfWork();
        MetricsRecord lateFromChild = (MetricsRecord) child.newUnitOfWork();
        late.close();
        early.close();
        fromChild.close();
        lateFromChild.close();
        assertThat(delivered).containsExactly(record, late, early, fromChild, lateFromChild);
        assertThat(delivered.subList(1, 5)).allSatisfy(unit -> {
            assertThat(unit.parent()).isSameAs(record);
            assertThat(unit.root()).isSameAs(record);
        });
        assertThat(record.count(ITEMS)).isZero();
        assertThat(early.count(ITEMS)).isEqualTo(1);
    }

    @Test
    void theDisabledRecordHasNoChildrenAndNoGroups() {
        MetricsRecord disabled = MetricsRecord.disabled();
        assertThat(disabled.newChild()).isSameAs(disabled);
        assertThat(disabled.newChild(PAYMENTS)).isSameAs(disabled);
        assertThat(disabled.newUnitOfWork()).isSameAs(disabled);
        assertThat(disabled.groups()).isEmpty();
        assertThat(disabled.metrics(PAYMENTS)).isEmpty();
        disabled.forEach(PAYMENTS, new MetricsVisitor() {});
        assertThat(disabled.isComplete()).isTrue();
        assertThat(disabled.unclosedChildren()).isZero();
        assertThat(disabled.unclosedChildSites()).isEmpty();
    }

    // ---- exactly once

    @Test
    void racingClosesDeliverTheRecordExactlyOnce() throws Exception {
        int threads = 6;
        var pool = Executors.newFixedThreadPool(threads);
        try {
            for (int round = 0; round < 3_000; round++) {
                var count = new AtomicInteger();
                var record = MetricsRecord.open(r -> count.incrementAndGet());
                var closes = new ArrayList<Runnable>();
                closes.add(record::close);
                for (int i = 1; i < threads; i++) {
                    MetricsWriter child = i % 2 == 0 ? record.newChild() : record.newChild(PAYMENTS);
                    closes.add(() -> {
                        child.addCount(ITEMS, 1);
                        child.close();
                    });
                }
                var barrier = new CyclicBarrier(threads);
                var done = new CountDownLatch(threads);
                for (Runnable close : closes) {
                    pool.execute(() -> {
                        try {
                            barrier.await();
                            close.run();
                        } catch (Exception e) {
                            throw new AssertionError(e);
                        } finally {
                            done.countDown();
                        }
                    });
                }
                assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(count).hasValue(1);
                assertThat(record.isComplete()).isTrue();
                assertThat(record.count(ITEMS) + sum(record.metrics(PAYMENTS))).isEqualTo(threads - 1);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(MetricsRecord.waiting()).isZero();
    }

    private static double sum(List<Metric> metrics) {
        double sum = 0;
        for (Metric metric : metrics) {
            sum += ((Metric.Count) metric).sum();
        }
        return sum;
    }

    @Test
    void theLastCloseRacingTheDeadlineDeliversTheRecordExactlyOnce() throws Exception {
        var layout = grace(Duration.ofMillis(1));
        int complete = 0;
        var deliveries = new AtomicInteger();
        for (int round = 0; round < 2_000; round++) {
            var count = new AtomicInteger();
            var done = new CountDownLatch(1);
            var record = layout.open(r -> {
                deliveries.incrementAndGet();
                count.incrementAndGet();
                done.countDown();
            });
            MetricsWriter child = record.newChild();
            layout.close(record);
            // From well before the deadline to well after it.
            long until = System.nanoTime() + (round % 200) * 15_000;
            while (System.nanoTime() < until) {
                Thread.onSpinWait();
            }
            child.close();
            assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
            // A second delivery would come at once, from the other of the two.
            Thread.yield();
            assertThat(count).hasValue(1);
            assertThat(record.unclosedChildren()).isBetween(0, 1);
            complete += record.isComplete() ? 1 : 0;
        }
        // Both outcomes happen: the race is real.
        assertThat(complete).isBetween(1, 1_999);
        // Every close and every deadline has long finished by now: one delivery for each record, no more.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (MetricsRecord.waiting() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        Thread.sleep(100);
        assertThat(deliveries).hasValue(2_000);
    }

    @Test
    void aDeadlineFreezesTheRecordUnderChildrenThatAreStillWriting() throws Exception {
        var layout = grace(Duration.ofMillis(2));
        for (int round = 0; round < 50; round++) {
            var atDelivery = new AtomicReference<Double>();
            var delivered = new CountDownLatch(1);
            var calls = new AtomicInteger();
            var record = layout.open(r -> {
                calls.incrementAndGet();
                atDelivery.set(r.count(ITEMS) + sum(r.metrics(PAYMENTS)));
                delivered.countDown();
            });
            MetricsWriter plain = record.newChild();
            MetricsWriter grouped = record.newChild(PAYMENTS);
            var writers = new ArrayList<Thread>();
            var written = new CountDownLatch(2);
            var stop = new AtomicBoolean();
            var failures = new CopyOnWriteArrayList<Throwable>();
            boolean wasDelivered;
            try {
                for (MetricsWriter writer : List.of(plain, grouped)) {
                    // Each writes until the record has been delivered, and then some.
                    var thread = new Thread(() -> {
                        try {
                            writer.addCount(ITEMS, 1);
                            written.countDown();
                            while (!stop.get()) {
                                writer.addCount(ITEMS, 1);
                            }
                            for (int i = 0; i < 1_000; i++) {
                                writer.addCount(ITEMS, 1);
                            }
                        } catch (Throwable t) {
                            failures.add(t);
                        }
                    });
                    writers.add(thread);
                    thread.start();
                }
                // Both are writing before the grace period starts.
                assertThat(written.await(10, TimeUnit.SECONDS)).isTrue();
                layout.close(record);
                wasDelivered = delivered.await(10, TimeUnit.SECONDS);
            } finally {
                // Whatever happened, no writer is left spinning.
                stop.set(true);
                for (Thread writer : writers) {
                    writer.join(TimeUnit.SECONDS.toMillis(10));
                }
            }
            assertThat(writers).noneMatch(Thread::isAlive);
            assertThat(failures).isEmpty();
            assertThat(wasDelivered).isTrue();

            // The timer froze it while both children were writing: what the sink saw is all there is.
            assertThat(record.isComplete()).isFalse();
            assertThat(record.unclosedChildren()).isEqualTo(2);
            assertThat(record.count(ITEMS) + sum(record.metrics(PAYMENTS))).isEqualTo(atDelivery.get());
            assertThat(atDelivery.get()).isGreaterThan(0);
            plain.close();
            grouped.close();
            assertThat(record.unclosedChildren()).isEqualTo(2);
            assertThat(calls).hasValue(1);
        }
    }

    /** A timer that runs nothing by itself: the test runs the deadline when it chooses to. */
    private static final class HeldTimer extends ScheduledThreadPoolExecutor {
        final List<Runnable> deadlines = new CopyOnWriteArrayList<>();

        HeldTimer() {
            super(1);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            deadlines.add(command);
            // Far away: cancelling it is all that ever happens to it.
            return super.schedule(() -> {}, 1, TimeUnit.DAYS);
        }
    }

    @Test
    void aCloseAndADeadlineInEitherOrderOrAtOnceDeliverOnce() throws Exception {
        var timer = new HeldTimer();
        MetricsRecord.timer(timer);
        // The delivery is made by the thread that runs the deadline, so that it is over when that returns.
        MetricsRecord.starter = Runnable::run;
        try {
            for (int round = 0; round < 3_000; round++) {
                var count = new AtomicInteger();
                var record = MetricsRecord.open(r -> count.incrementAndGet());
                MetricsWriter child = round % 2 == 0 ? record.newChild() : record.newChild(PAYMENTS);
                child.addCount(ITEMS, 1);
                record.close();
                Runnable deadline = timer.deadlines.get(round);
                switch (round % 3) {
                    case 0 -> {
                        // The deadline, and then the close.
                        deadline.run();
                        assertThat(count).hasValue(1);
                        assertThat(record.isComplete()).isFalse();
                        child.close();
                    }
                    case 1 -> {
                        // The close, and then a deadline that was already on its way.
                        child.close();
                        assertThat(count).hasValue(1);
                        assertThat(record.isComplete()).isTrue();
                        deadline.run();
                    }
                    default -> {
                        // Both at once, and both finished before anything is counted.
                        var barrier = new CyclicBarrier(2);
                        var expiry = new Thread(() -> {
                            try {
                                barrier.await();
                            } catch (Exception e) {
                                throw new AssertionError(e);
                            }
                            deadline.run();
                        });
                        expiry.start();
                        barrier.await();
                        child.close();
                        expiry.join();
                    }
                }
                assertThat(count).hasValue(1);
                assertThat(record.unclosedChildren()).isBetween(0, 1);
                assertThat(record.count(ITEMS) + sum(record.metrics(PAYMENTS))).isEqualTo(1);
            }
        } finally {
            timer.shutdownNow();
        }
    }

    @Test
    void nothingLandsAfterDelivery() throws Exception {
        for (int round = 0; round < 200; round++) {
            var snapshot = new AtomicReference<Double>();
            var record = MetricsRecord.open(r -> snapshot.set(r.count(ITEMS) + sum(r.metrics(PAYMENTS))));
            MetricsWriter plain = record.newChild();
            MetricsWriter grouped = record.newChild(PAYMENTS);
            MetricsWriter last = record.newChild();
            var started = new CountDownLatch(2);
            var writers = new ArrayList<Thread>();
            for (MetricsWriter writer : List.of(plain, grouped)) {
                var thread = new Thread(() -> {
                    started.countDown();
                    for (int i = 0; i < 20_000; i++) {
                        writer.addCount(ITEMS, 1);
                    }
                });
                writers.add(thread);
                thread.start();
            }
            started.await();
            record.close();
            last.close();
            assertThat(snapshot.get()).isNull();
            // The last children are closed while they are written to from other threads.
            plain.close();
            grouped.close();
            double atDelivery = snapshot.get();
            for (Thread writer : writers) {
                writer.join();
            }
            assertThat(record.count(ITEMS) + sum(record.metrics(PAYMENTS))).isEqualTo(atDelivery);
        }
    }

    // ---- a child that is not closed

    @Test
    void aChildLeftOpenDoesNotKeepTheRecordPastItsGracePeriod() throws Exception {
        LeakDetector.rate(0);
        var layout = grace(Duration.ofMillis(20));
        var record = layout.open(sink);
        MetricsWriter left = record.newChild();
        MetricsWriter alsoLeft = record.newChild(PAYMENTS);
        MetricsWriter closed = record.newChild();
        left.addCount(ITEMS, 1);
        alsoLeft.addCount(ITEMS, 2);
        closed.close();
        long before = System.nanoTime();
        layout.close(record);
        assertThat(delivered).isEmpty();
        assertThat(record.isComplete()).isTrue();
        awaitDelivered(1);

        assertThat(System.nanoTime() - before).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(20));
        assertThat(record.isComplete()).isFalse();
        assertThat(record.unclosedChildren()).isEqualTo(2);
        assertThat(record.unclosedChildSites()).isEmpty();
        assertThat(record.count(ITEMS)).isEqualTo(1);
        assertThat(record.metrics(PAYMENTS)).hasSize(1);
        // On a thread of its own, not the timer's and not ours.
        assertThat(deliveredOn.get(0).isVirtual()).isTrue();
        assertThat(record.duration()).isGreaterThanOrEqualTo(Duration.ofMillis(20));

        // What comes later changes nothing and delivers nothing.
        left.addCount(ITEMS, 100);
        alsoLeft.addCount(ITEMS, 100);
        left.close();
        alsoLeft.close();
        left.close();
        assertThat(delivered).hasSize(1);
        assertThat(record.count(ITEMS)).isEqualTo(1);
        assertThat(record.unclosedChildren()).isEqualTo(2);
        assertThat(sum(record.metrics(PAYMENTS))).isEqualTo(2);
    }

    @Test
    void aChildThatClosesInTimeCancelsTheDeadline() {
        var layout = grace(Duration.ofSeconds(30));
        var record = layout.open(sink);
        MetricsWriter child = record.newChild();
        layout.close(record);
        // Closing the owner again sets no second deadline.
        layout.close(record);
        record.close(layout);
        assertThat(MetricsRecord.waiting()).isEqualTo(1);
        child.close();
        assertThat(MetricsRecord.waiting()).isZero();
        assertThat(delivered).containsExactly(record);
        assertThat(record.isComplete()).isTrue();
    }

    @Test
    void withNoGracePeriodTheRecordDoesNotWait() {
        var layout = grace(Duration.ZERO);
        var record = layout.open(sink);
        MetricsWriter child = record.newChild();
        child.addCount(ITEMS, 1);
        layout.close(record);
        assertThat(delivered).containsExactly(record);
        assertThat(deliveredOn.get(0)).isSameAs(Thread.currentThread());
        assertThat(record.isComplete()).isFalse();
        assertThat(record.unclosedChildren()).isEqualTo(1);
        child.addCount(ITEMS, 1);
        child.close();
        assertThat(delivered).hasSize(1);
        assertThat(record.count(ITEMS)).isEqualTo(1);
        assertThat(MetricsRecord.waiting()).isZero();

        // With every child closed there is nothing to wait for, and the record is complete.
        var complete = layout.open(sink);
        complete.newChild().close();
        layout.close(complete);
        assertThat(complete.isComplete()).isTrue();
    }

    @Test
    void aGracePeriodIsCheckedWhereItIsSet() {
        assertThatThrownBy(() -> grace(Duration.ofNanos(-1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> grace(null)).isInstanceOf(NullPointerException.class);
        assertThat(MetricsLayout.graceNanos(Duration.ofSeconds(Long.MAX_VALUE))).isEqualTo(Long.MAX_VALUE);
        assertThat(MetricsLayout.graceNanos(Duration.ofMillis(3))).isEqualTo(3_000_000);
        assertThat(MetricsLayout.of().childGraceNanos).isEqualTo(5_000_000_000L);

        // The longest there is: the record waits, and a child's close still delivers it.
        var layout = grace(Duration.ofSeconds(Long.MAX_VALUE));
        var record = layout.open(sink);
        MetricsWriter child = record.newChild();
        layout.close(record);
        assertThat(delivered).isEmpty();
        child.close();
        assertThat(delivered).containsExactly(record);
        assertThat(MetricsRecord.waiting()).isZero();

        // A unit of work started from a record has the grace period of that record's layout.
        var none = grace(Duration.ZERO);
        var parent = none.open(sink);
        MetricsRecord unit = parent.newUnitOfWork();
        MetricsWriter left = unit.newChild();
        unit.close();
        assertThat(delivered).contains(unit);
        assertThat(unit.isComplete()).isFalse();
        left.close();
        none.close(parent);
    }

    @Test
    void ifNoDeadlineCanBeSetTheRecordIsDeliveredAtOnce() {
        LeakDetector.rate(LeakDetector.ALL);
        var broken = new ScheduledThreadPoolExecutor(1);
        broken.shutdownNow();
        MetricsRecord.timer(broken);
        var record = MetricsRecord.open(sink);
        MetricsWriter child = record.newChild();
        record.close();
        assertThat(delivered).containsExactly(record);
        assertThat(record.isComplete()).isFalse();
        assertThat(record.unclosedChildren()).isEqualTo(1);
        // The child closes before anybody reads the record: what was noted at delivery stands.
        child.close();
        assertThat(record.unclosedChildren()).isEqualTo(1);
        assertThat(record.unclosedChildSites()).hasSize(1);
    }

    @Test
    void tracingSaysWhereAChildThatWasLeftOpenWasMade() throws Exception {
        LeakDetector.rate(LeakDetector.ALL);
        var layout = grace(Duration.ZERO);
        var record = layout.open(sink);
        MetricsWriter left = record.newChild();
        record.newChild().close();
        layout.close(record);
        left.close();

        assertThat(record.unclosedChildren()).isEqualTo(1);
        assertThat(record.unclosedChildSites()).hasSize(1);
        assertThat(record.unclosedChildSites().get(0).getStackTrace())
                .anySatisfy(frame -> assertThat(frame.getMethodName())
                        .isEqualTo("tracingSaysWhereAChildThatWasLeftOpenWasMade"));

        // And by the deadline.
        var timed = grace(Duration.ofMillis(5));
        var second = timed.open(sink);
        MetricsWriter held = second.newChild();
        timed.close(second);
        awaitDelivered(2);
        assertThat(second.unclosedChildSites()).hasSize(1);
        held.close();

        // A record that is complete has none.
        var third = MetricsRecord.open(sink);
        third.newChild().close();
        third.close();
        assertThat(third.unclosedChildSites()).isEmpty();
    }

    @Test
    void aSinkThatBlocksAfterADeadlineHoldsBackNoOtherRecord() throws Exception {
        var layout = grace(Duration.ofMillis(5));
        var release = new CountDownLatch(1);
        var blocked = new CountDownLatch(1);
        var slow = layout.open(record -> {
            blocked.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });
        slow.newChild();
        layout.close(slow);
        assertThat(blocked.await(10, TimeUnit.SECONDS)).isTrue();
        try {
            // A burst of other records expires behind it, and every one of them is delivered.
            for (int i = 0; i < 200; i++) {
                var record = layout.open(sink);
                record.newChild();
                layout.close(record);
            }
            awaitDelivered(200);
            assertThat(delivered).allSatisfy(record -> assertThat(record.isComplete()).isFalse());
        } finally {
            release.countDown();
        }
    }

    @Test
    void writesThatStartBetweenTheDeadlineAndTheSinkAreDropped() throws Exception {
        var handedOver = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        MetricsRecord.starter = delivery -> Thread.ofVirtual().start(() -> {
            handedOver.countDown();
            try {
                go.await();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            delivery.run();
        });
        var layout = grace(Duration.ofMillis(5));
        var record = layout.open(sink);
        MetricsWriter plain = record.newChild();
        MetricsWriter grouped = record.newChild(PAYMENTS);
        plain.addCount(ITEMS, 1);
        grouped.addCount(ITEMS, 1);
        layout.close(record);
        assertThat(handedOver.await(10, TimeUnit.SECONDS)).isTrue();

        // The deadline has passed and the sink has not been called yet.
        assertThat(delivered).isEmpty();
        plain.addCount(ITEMS, 100);
        grouped.addCount(ITEMS, 100);
        grouped.addProperty(TIER, "late");
        assertThat(record.newChild()).isSameAs(MetricsWriter.disabled());
        assertThat(plain.newChild(INVENTORY)).isSameAs(MetricsWriter.disabled());
        go.countDown();
        awaitDelivered(1);
        assertThat(record.count(ITEMS)).isEqualTo(1);
        assertThat(record.metrics(PAYMENTS)).containsExactly(new Metric.Count(ITEMS.name(), 1, 1, MetricUnit.ONE));
        assertThat(record.groups()).containsExactly(PAYMENTS);
    }

    @Test
    void ifTheDeliveryCannotBeHandedOverItIsMadeOnTheTimersThread() throws Exception {
        var attempts = new AtomicInteger();
        Consumer<Runnable> failing = delivery -> {
            attempts.incrementAndGet();
            throw new OutOfMemoryError("no thread");
        };
        MetricsRecord.starter = failing;
        var layout = grace(Duration.ofMillis(5));
        var record = layout.open(sink);
        record.newChild();
        layout.close(record);
        awaitDelivered(1);
        assertThat(attempts).hasValue(1);
        assertThat(deliveredOn.get(0).getName()).isEqualTo("smithy-java-metrics");
        assertThat(record.isComplete()).isFalse();

        // A sink that throws there is called once, and the timer goes on.
        var calls = new AtomicInteger();
        var throwing = layout.open(r -> {
            calls.incrementAndGet();
            throw new IllegalStateException("sink");
        });
        throwing.newChild();
        var uncaught = new AtomicReference<Throwable>();
        var timerThread = deliveredOn.get(0);
        var handler = timerThread.getUncaughtExceptionHandler();
        timerThread.setUncaughtExceptionHandler((thread, failure) -> uncaught.set(failure));
        try {
            layout.close(throwing);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (uncaught.get() == null && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
        } finally {
            timerThread.setUncaughtExceptionHandler(handler);
        }
        assertThat(uncaught.get()).hasMessage("sink");
        assertThat(calls).hasValue(1);
        var after = layout.open(sink);
        after.newChild();
        layout.close(after);
        awaitDelivered(2);
    }

    // ---- monitors

    @Test
    void neitherARecordNorAChildIsClosedWithTheRecordsMonitorHeld() {
        var record = MetricsRecord.open(sink);
        MetricsWriter child = record.newChild();
        synchronized (record) {
            assertThatThrownBy(child::close).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(record::close).isInstanceOf(IllegalStateException.class);
            // Writing through a child is allowed, as it is through the record.
            child.addCount(ITEMS, 1);
        }
        // Nothing was changed by the refusals.
        assertThat(record.isOpen()).isTrue();
        child.addCount(ITEMS, 1);
        record.close();
        assertThat(delivered).isEmpty();
        synchronized (record) {
            assertThatThrownBy(child::close).isInstanceOf(IllegalStateException.class);
        }
        child.close();
        assertThat(delivered).containsExactly(record);
        assertThat(record.count(ITEMS)).isEqualTo(2);
        // A child that has been closed is not asked: its close does nothing, whatever is held.
        synchronized (record) {
            child.close();
        }
    }

    @Test
    void noApplicationCodeRunsUnderTheRecordsMonitorThroughAGroup() {
        var record = MetricsRecord.open(sink);
        MetricsWriter grouped = record.newChild(PAYMENTS);
        MetricsWriter plain = record.newChild();
        var value = new Object() {
            @Override
            public String toString() {
                assertThat(Thread.holdsLock(record)).isFalse();
                return "text";
            }
        };
        grouped.addCount(ITEMS, 1);
        var visitor = new MetricsVisitor() {
            @Override
            public void count(String name, double sum, int samples, MetricUnit unit) {
                assertThat(Thread.holdsLock(record)).isFalse();
            }
        };
        synchronized (record) {
            assertThatThrownBy(() -> grouped.addProperty(TIER, value)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> grouped.addProperty("Name", value)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> plain.addProperty(TIER, value)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> record.forEach(PAYMENTS, visitor)).isInstanceOf(IllegalStateException.class);
            // Text and numbers run no code of the application's.
            grouped.addProperty(TIER, "plain");
            grouped.addProperty("Number", 3);
            assertThat(record.metrics(PAYMENTS)).hasSize(3);
        }
        grouped.addProperty(TIER, value);
        record.forEach(PAYMENTS, visitor);
        record.close();
        // Ended, with children open: the same.
        synchronized (record) {
            assertThatThrownBy(() -> grouped.addProperty("Name", value)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> record.forEach(PAYMENTS, visitor)).isInstanceOf(IllegalStateException.class);
        }
        grouped.close();
        plain.close();
        assertThat(delivered).containsExactly(record);
        assertThat(record.metrics(PAYMENTS)).contains(new Metric.Property(TIER.name(), "text"));
        // Delivered: a sink's walk is not checked, as for the record's own entries.
        synchronized (record) {
            record.forEach(PAYMENTS, new MetricsVisitor() {});
        }
    }

    @Test
    void holdingTheRecordWhileWritingToAGroupDoesNotStopOtherThreadsFromMakingAndClosingChildren() throws Exception {
        var record = MetricsRecord.open(sink);
        MetricsWriter grouped = record.newChild(PAYMENTS);
        var inside = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holder = new Thread(() -> {
            synchronized (record) {
                inside.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                grouped.addCount(ITEMS, 1);
                record.newChild(INVENTORY).addCount(ITEMS, 1);
            }
        });
        holder.start();
        inside.await();
        // Another thread writes to the group while the record's monitor is held elsewhere: it does not need it.
        var writer = new Thread(() -> grouped.addCount(ITEMS, 1));
        writer.start();
        writer.join(TimeUnit.SECONDS.toMillis(10));
        assertThat(writer.isAlive()).isFalse();
        // Making a child needs the record's monitor, and gets it when it is free.
        var maker = new Thread(() -> record.newChild(PAYMENTS).close());
        maker.start();
        release.countDown();
        holder.join(TimeUnit.SECONDS.toMillis(10));
        maker.join(TimeUnit.SECONDS.toMillis(10));
        assertThat(holder.isAlive()).isFalse();
        assertThat(maker.isAlive()).isFalse();
        assertThat(sum(record.metrics(PAYMENTS))).isEqualTo(2);
    }

    // ---- what a record with no child costs

    @Test
    void aRecordWithNoChildAllocatesNothingForChildren() {
        var threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long id = Thread.currentThread().threadId();
        MetricsSink nothing = record -> {};
        long best = Long.MAX_VALUE;
        for (int attempt = 0; attempt < 30; attempt++) {
            long before = threads.getThreadAllocatedBytes(id);
            for (int i = 0; i < 10_000; i++) {
                MetricsRecord.open(nothing).close();
            }
            best = Math.min(best, (threads.getThreadAllocatedBytes(id) - before) / 10_000);
        }
        // The record itself, as before there were children: 12 bytes of header, 13 references, 3 longs, an int
        // and a byte, rounded up.
        assertThat(best).isEqualTo(96);
    }
}
