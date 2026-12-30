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
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Keys and layouts: that a key and its name are one entry wherever the entry lives, and that a record opened by a
 * layout behaves like any other record.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MetricKeysTest {

    private static final CountKey ITEMS = CountKey.of("KeysTest.Items");
    private static final CountKey PAYLOAD = CountKey.of("KeysTest.Payload", MetricUnit.BYTES);
    private static final TimeKey WAIT = TimeKey.of("KeysTest.Wait");
    private static final LevelKey DEPTH = LevelKey.of("KeysTest.Depth");
    private static final PropertyKey TIER = PropertyKey.of("KeysTest.Tier");
    private static final PropertyKey SHARD = PropertyKey.of("KeysTest.Shard");
    // "Aa" and "BB" have the same hash code.
    private static final CountKey AA = CountKey.of("KeysTest.Aa");
    private static final CountKey BB = CountKey.of("KeysTest.BB");
    /** In no layout. */
    private static final CountKey EXTRA = CountKey.of("KeysTest.Extra");
    private static final PropertyKey NOTE = PropertyKey.of("KeysTest.Note");

    private static final MetricsLayout LAYOUT =
            MetricsLayout.of(TIER, ITEMS, WAIT, PAYLOAD, DEPTH, SHARD, AA, BB);

    private final List<MetricsRecord> delivered = new CopyOnWriteArrayList<>();
    private final MetricsSink sink = delivered::add;

    /** The same checks on a record with the layout and on one without: the entries live in different places. */
    private List<MetricsRecord> both() {
        return List.of(LAYOUT.open(sink), MetricsRecord.open(sink));
    }

    private static String name(String name) {
        // A different object from the key's name, as a name computed at run time would be.
        return new String(name.toCharArray());
    }

    // ---- keys

    @Test
    void thereIsOneKeyForAKindAndAName() {
        assertThat(CountKey.of("KeysTest.Items")).isSameAs(ITEMS);
        assertThat(CountKey.of(name("KeysTest.Items"), MetricUnit.ONE)).isSameAs(ITEMS);
        assertThat(TimeKey.of("KeysTest.Wait")).isSameAs(WAIT);
        assertThat(LevelKey.of("KeysTest.Depth")).isSameAs(DEPTH);
        assertThat(PropertyKey.of("KeysTest.Tier")).isSameAs(TIER);
        assertThat(ITEMS.name()).isEqualTo("KeysTest.Items");
        assertThat(ITEMS.unit()).isEqualTo(MetricUnit.ONE);
        assertThat(PAYLOAD.unit()).isEqualTo(MetricUnit.BYTES);
        assertThat(ITEMS).hasToString("CountKey[KeysTest.Items]");
    }

    @Test
    void aSecondUnitForTheSameKeyIsRefusedWhenTheKeyIsMade() {
        assertThatThrownBy(() -> CountKey.of("KeysTest.Payload"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("KeysTest.Payload")
                .hasMessageContaining("BYTES");
        assertThatThrownBy(() -> LevelKey.of("KeysTest.Depth", MetricUnit.PERCENT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CountKey.of(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> CountKey.of("KeysTest.NoUnit", null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void theSameNameInAnotherKindIsAnotherKeyAndAnotherEntry() {
        var count = CountKey.of("KeysTest.Same");
        var time = TimeKey.of("KeysTest.Same");
        var level = LevelKey.of("KeysTest.Same", MetricUnit.PERCENT);
        var property = PropertyKey.of("KeysTest.Same");
        for (var record : List.of(MetricsLayout.of(count, time, level, property).open(sink),
                MetricsRecord.open(sink))) {
            record.addCount(count, 1);
            record.addTimeNanos(time, 2);
            record.addLevel(level, 3);
            record.addProperty(property, "four");
            record.addCount("KeysTest.Same", 10);
            record.addProperty("KeysTest.Same", "five");

            assertThat(record.metrics()).containsExactly(
                    new Metric.Count("KeysTest.Same", 11, 2, MetricUnit.ONE),
                    new Metric.Time("KeysTest.Same", Duration.ofNanos(2), 1, MetricUnit.NANOSECONDS),
                    new Metric.Level("KeysTest.Same", 3, 1, MetricUnit.PERCENT),
                    new Metric.Property("KeysTest.Same", "five"));
        }
    }

    // ---- a key and its name are one entry

    @Test
    void writesByKeyAndByNameMeetWhicheverComesFirst() {
        for (var record : both()) {
            // Key first.
            record.addCount(ITEMS, 2);
            record.addCount(name("KeysTest.Items"), 3);
            record.addTimeNanos(WAIT, 10);
            record.addTime(name("KeysTest.Wait"), Duration.ofNanos(5));
            // Name first.
            record.addCount(name("KeysTest.Payload"), 100, MetricUnit.BYTES);
            record.addCount(PAYLOAD, 20, 2);
            record.addLevel(name("KeysTest.Depth"), 4);
            record.addLevel(DEPTH, 6);
            record.addLevel(DEPTH, 20, 4);
            record.addProperty(name("KeysTest.Tier"), "silver");
            record.addProperty(TIER, "gold");
            record.addProperty(SHARD, 7);
            record.addProperty(name("KeysTest.Shard"), 8);
            record.addCount(EXTRA, 1);
            record.addCount(name("KeysTest.Extra"), 1);
            record.addProperty(name("KeysTest.Note"), "a");
            record.addProperty(NOTE, "b");

            assertThat(record.metrics()).containsExactlyInAnyOrder(
                    new Metric.Count("KeysTest.Items", 5, 2, MetricUnit.ONE),
                    new Metric.Time("KeysTest.Wait", Duration.ofNanos(15), 2, MetricUnit.NANOSECONDS),
                    new Metric.Count("KeysTest.Payload", 120, 3, MetricUnit.BYTES),
                    new Metric.Level("KeysTest.Depth", 30, 6, MetricUnit.ONE),
                    new Metric.Property("KeysTest.Tier", "gold"),
                    new Metric.Property("KeysTest.Shard", "8"),
                    new Metric.Count("KeysTest.Extra", 2, 2, MetricUnit.ONE),
                    new Metric.Property("KeysTest.Note", "b"));

            // And every way of reading finds the one entry.
            assertThat(record.count(ITEMS)).isEqualTo(5);
            assertThat(record.count(name("KeysTest.Items"))).isEqualTo(5);
            assertThat(record.time(WAIT)).isEqualTo(Duration.ofNanos(15));
            assertThat(record.time(name("KeysTest.Wait"))).isEqualTo(Duration.ofNanos(15));
            assertThat(record.timeNanos(WAIT)).isEqualTo(15);
            assertThat(record.timeNanos(name("KeysTest.Wait"))).isEqualTo(15);
            assertThat(record.property(TIER)).isEqualTo("gold");
            assertThat(record.property(name("KeysTest.Tier"))).isEqualTo("gold");
            assertThat(record.find(ITEMS)).isEqualTo(record.find(Metric.Count.class, "KeysTest.Items"));
            assertThat(record.find(WAIT)).isEqualTo(record.find(Metric.Time.class, "KeysTest.Wait"));
            assertThat(record.find(DEPTH)).isEqualTo(new Metric.Level("KeysTest.Depth", 30, 6, MetricUnit.ONE));
            assertThat(record.find(TIER)).isEqualTo(new Metric.Property("KeysTest.Tier", "gold"));
            assertThat(record.find(EXTRA)).isEqualTo(record.find(Metric.Count.class, "KeysTest.Extra"));
            assertThat(record.find(Metric.Level.class, "KeysTest.Items")).isNull();
        }
    }

    @Test
    void anEntryMadeByNameIsReadByKeyWithoutEverBeingWrittenByKey() {
        for (var record : both()) {
            record.addCount(name("KeysTest.Extra"), 4);
            record.addCount(name("KeysTest.Items"), 3);
            record.addTimeNanos(name("KeysTest.Wait"), 9);
            record.addProperty(name("KeysTest.Note"), 12);
            record.addProperty(name("KeysTest.Tier"), "gold");
            int entries = record.metrics().size();

            for (int round = 0; round < 2; round++) {
                assertThat(record.count(EXTRA)).isEqualTo(4);
                assertThat(record.count(ITEMS)).isEqualTo(3);
                assertThat(record.timeNanos(WAIT)).isEqualTo(9);
                assertThat(record.time(WAIT)).isEqualTo(Duration.ofNanos(9));
                assertThat(record.property(NOTE)).isEqualTo("12");
                assertThat(record.property(TIER)).isEqualTo("gold");
                assertThat(record.find(EXTRA)).isEqualTo(new Metric.Count("KeysTest.Extra", 4, 1, MetricUnit.ONE));
                assertThat(record.find(NOTE)).isEqualTo(new Metric.Property("KeysTest.Note", "12"));
                // The same after the record is closed, where reads do not lock.
                closeEither(record);
            }
            // Reading made no entry.
            assertThat(record.metrics()).hasSize(entries);
        }
    }

    @Test
    void whatIsAbsentIsAbsentByKeyAndByName() {
        for (var record : both()) {
            for (int round = 0; round < 2; round++) {
                assertThat(record.count(ITEMS)).isZero();
                assertThat(record.count(EXTRA)).isZero();
                assertThat(record.time(WAIT)).isNull();
                assertThat(record.timeNanos(WAIT)).isZero();
                assertThat(record.timeNanos("KeysTest.Wait")).isZero();
                assertThat(record.property(TIER)).isNull();
                assertThat(record.property(NOTE)).isNull();
                assertThat(record.find(ITEMS)).isNull();
                assertThat(record.find(WAIT)).isNull();
                assertThat(record.find(DEPTH)).isNull();
                assertThat(record.find(TIER)).isNull();
                assertThat(record.find(EXTRA)).isNull();
                assertThat(record.find(Metric.Count.class, "KeysTest.Items")).isNull();
                assertThat(record.metrics()).isEmpty();
                closeEither(record);
            }
        }
    }

    @Test
    void namesWithTheSameHashAreDifferentEntries() {
        assertThat("KeysTest.Aa".hashCode()).isEqualTo("KeysTest.BB".hashCode());
        var cc = CountKey.of("KeysTest.Cc");
        var dd = CountKey.of("KeysTest.DD");
        for (var record : both()) {
            record.addCount(AA, 1);
            record.addCount(name("KeysTest.BB"), 2);
            record.addCount(name("KeysTest.Aa"), 10);
            record.addCount(BB, 20);
            // The same outside the layout, name first and key first.
            record.addCount(name("KeysTest.Cc"), 1);
            record.addCount(dd, 2);
            record.addCount(cc, 10);
            record.addCount(name("KeysTest.DD"), 20);

            assertThat(record.count(AA)).isEqualTo(11);
            assertThat(record.count("KeysTest.BB")).isEqualTo(22);
            assertThat(record.count("KeysTest.Cc")).isEqualTo(11);
            assertThat(record.count(dd)).isEqualTo(22);
            assertThat(record.metrics()).hasSize(4);
        }
    }

    @Test
    void aCompatibleUnitIsConvertedAndAnIncompatibleOneIsRefusedAndChangesNothing() {
        for (var record : both()) {
            record.addCount(PAYLOAD, 10);
            record.addCount("KeysTest.Payload", 1, MetricUnit.KILOBYTES);
            assertThatThrownBy(() -> record.addCount("KeysTest.Payload", 1, MetricUnit.SECONDS))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("KeysTest.Payload")
                    .hasMessageContaining("BYTES")
                    .hasMessageContaining("SECONDS");
            assertThatThrownBy(() -> record.addCount("KeysTest.Payload", 1))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(record.find(PAYLOAD)).isEqualTo(new Metric.Count("KeysTest.Payload", 1010, 2, MetricUnit.BYTES));

            // An entry made by name in one unit, then written by a key that has another.
            var percent = LevelKey.of("KeysTest.Load", MetricUnit.PERCENT);
            record.addLevel("KeysTest.Load", 50, MetricUnit.ONE);
            record.addLevel(percent, 100);
            assertThat(record.find(Metric.Level.class, "KeysTest.Load"))
                    .isEqualTo(new Metric.Level("KeysTest.Load", 51, 2, MetricUnit.ONE));
        }
    }

    @Test
    void aNameOfTheLayoutInAnotherUnitIsRefusedBeforeTheEntryExists() {
        var record = LAYOUT.open(sink);
        assertThatThrownBy(() -> record.addCount("KeysTest.Payload", 1, MetricUnit.ONE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(record.metrics()).isEmpty();
        record.addCount("KeysTest.Payload", 1, MetricUnit.BYTES);
        assertThat(record.count(PAYLOAD)).isEqualTo(1);
    }

    @Test
    void anAdditionAnEntryCannotHoldIsRefusedAndChangesNothing() {
        for (var record : both()) {
            record.addCount(ITEMS, 5, Integer.MAX_VALUE - 1);
            record.addCount(ITEMS, 1);
            assertThatThrownBy(() -> record.addCount(ITEMS, 1)).isInstanceOf(ArithmeticException.class);
            assertThatThrownBy(() -> record.addCount("KeysTest.Items", 1)).isInstanceOf(ArithmeticException.class);
            assertThat(record.find(ITEMS))
                    .isEqualTo(new Metric.Count("KeysTest.Items", 6, Integer.MAX_VALUE, MetricUnit.ONE));

            record.addTimeNanos(WAIT, Long.MAX_VALUE - 1);
            assertThatThrownBy(() -> record.addTimeNanos(WAIT, 2)).isInstanceOf(ArithmeticException.class);
            assertThatThrownBy(() -> record.addTimeNanos("KeysTest.Wait", 2)).isInstanceOf(ArithmeticException.class);
            assertThat(record.find(WAIT))
                    .isEqualTo(new Metric.Time("KeysTest.Wait",
                            Duration.ofNanos(Long.MAX_VALUE - 1),
                            1,
                            MetricUnit.NANOSECONDS));

            assertThatThrownBy(() -> record.addCount(ITEMS, 1, 0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> record.addLevel(DEPTH, 1, -1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> record.addTimeNanos(WAIT, 1, 0)).isInstanceOf(IllegalArgumentException.class);
            assertThat(record.find(DEPTH)).isNull();
        }
    }

    @Test
    void anEntryOfTheLayoutCountsItsSamplesPastWhatItsSlotHolds() {
        var record = LAYOUT.open(sink);
        for (int i = 1; i <= 600; i++) {
            if (i % 2 == 0) {
                record.addCount(ITEMS, 1);
            } else {
                record.addCount("KeysTest.Items", 1);
            }
            if (i == 253 || i == 254 || i == 255 || i == 256 || i == 257 || i == 600) {
                assertThat(record.find(ITEMS)).isEqualTo(new Metric.Count("KeysTest.Items", i, i, MetricUnit.ONE));
            }
        }
        // Another entry is not affected by that one having outgrown its slot.
        record.addLevel(DEPTH, 3);
        record.addTimeNanos(WAIT, 7, 254);
        record.addTimeNanos(WAIT, 1);
        record.addTimeNanos(WAIT, 1, 1000);
        LAYOUT.close(record);

        var seen = new ArrayList<String>();
        record.forEach(new MetricsVisitor() {
            @Override
            public void count(String name, double sum, int samples, MetricUnit unit) {
                seen.add(name + "=" + sum + "/" + samples);
            }

            @Override
            public void time(String name, long totalNanos, int samples, MetricUnit firstUnit) {
                seen.add(name + "=" + totalNanos + "/" + samples);
            }

            @Override
            public void level(String name, double sum, int samples, MetricUnit unit) {
                seen.add(name + "=" + sum + "/" + samples);
            }
        });
        assertThat(seen)
                .containsExactly("KeysTest.Items=600.0/600", "KeysTest.Wait=9/1255", "KeysTest.Depth=3.0/1");
        assertThat(record.metrics()).containsExactly(
                new Metric.Count("KeysTest.Items", 600, 600, MetricUnit.ONE),
                new Metric.Time("KeysTest.Wait", Duration.ofNanos(9), 1255, MetricUnit.NANOSECONDS),
                new Metric.Level("KeysTest.Depth", 3, 1, MetricUnit.ONE));
    }

    @Test
    void aTimerAddsToItsKeysEntry() {
        for (var record : both()) {
            try (var timer = record.startTimer(WAIT)) {
                record.addTimeNanos("KeysTest.Wait", 1_000_000_000L);
            }
            var entry = record.find(WAIT);
            assertThat(entry.samples()).isEqualTo(2);
            assertThat(entry.total()).isGreaterThanOrEqualTo(Duration.ofSeconds(1));
            assertThatThrownBy(() -> record.startTimer((TimeKey) null)).isInstanceOf(NullPointerException.class);
        }
    }

    @Test
    void aPropertyByKeyFollowsTheRulesOfAPropertyByName() {
        for (var record : both()) {
            record.addProperty(TIER, null);
            assertThat(record.property(TIER)).isNull();
            record.addProperty(SHARD, 12345L);
            record.addProperty(TIER, MetricUnit.BYTES);
            record.addProperty(NOTE, 1.5);
            synchronized (record) {
                // Text and numbers may be batched; a value that has to be converted may not.
                record.addProperty(TIER, "gold");
                record.addProperty(NOTE, 2.5);
                assertThatThrownBy(() -> record.addProperty(TIER, MetricUnit.ONE))
                        .isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> record.addProperty(NOTE, MetricUnit.ONE))
                        .isInstanceOf(IllegalStateException.class);
            }
            assertThat(record.property(SHARD)).isEqualTo("12345");
            assertThat(record.property(TIER)).isEqualTo("gold");
            assertThat(record.property(NOTE)).isEqualTo("2.5");
        }
    }

    // ---- layouts

    @Test
    void aLayoutsEntriesAreVisitedFirstInItsOrderAndTheOthersInTheOrderTheyWereWritten() {
        var record = LAYOUT.open(sink);
        record.addCount("Second", 1);
        record.addCount(BB, 1);
        record.addProperty(NOTE, "n");
        record.addTimeNanos(WAIT, 1);
        record.addCount(EXTRA, 1);
        record.addProperty("KeysTest.Tier", "gold");
        record.addCount("Last", 1);
        record.addCount(ITEMS, 1);

        var expected = List.of(
                "KeysTest.Tier",
                "KeysTest.Items",
                "KeysTest.Wait",
                "KeysTest.BB",
                "Second",
                "KeysTest.Note",
                "KeysTest.Extra",
                "Last");
        for (int round = 0; round < 2; round++) {
            assertThat(record.metrics()).extracting(Metric::name).isEqualTo(expected);
            var visited = new ArrayList<String>();
            record.forEach(new MetricsVisitor() {
                @Override
                public void count(String name, double sum, int samples, MetricUnit unit) {
                    visited.add(name);
                }

                @Override
                public void time(String name, long totalNanos, int samples, MetricUnit firstUnit) {
                    visited.add(name);
                }

                @Override
                public void property(String name, String value) {
                    visited.add(name);
                }
            });
            assertThat(visited).isEqualTo(expected);
            assertThat(record.toString()).contains("KeysTest.Tier=gold", "KeysTest.Wait=1ns", "Last=1.0");
            LAYOUT.close(record);
        }
    }

    @Test
    void onlyTheLayoutClosesItsRecord() {
        var record = LAYOUT.open(sink);
        record.addCount(ITEMS, 1);
        record.close();
        try (record) {
            record.addCount(ITEMS, 1);
        }
        record.close(new Object());
        MetricsLayout.of(ITEMS).close(record);
        MetricsLayout.EMPTY.close(record);
        assertThat(record.isOpen()).isTrue();
        assertThat(delivered).isEmpty();

        LAYOUT.close(record);
        LAYOUT.close(record);
        assertThat(record.isOpen()).isFalse();
        assertThat(delivered).containsExactly(record);
        record.addCount(ITEMS, 1);
        record.addCount("KeysTest.Items", 1);
        record.addProperty(TIER, "late");
        assertThat(record.count(ITEMS)).isEqualTo(2);
        assertThat(record.property(TIER)).isNull();

        // A record that no layout opened is not closed by one, and the layout object is a key like any other.
        var plain = MetricsRecord.open(sink);
        LAYOUT.close(plain);
        assertThat(plain.isOpen()).isTrue();
        var lent = MetricsRecord.open(sink, LAYOUT);
        LAYOUT.close(lent);
        assertThat(lent.isOpen()).isFalse();
        assertThatThrownBy(() -> LAYOUT.open(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void exactlyOneCloseOfALayoutsRecordDelivers() throws Exception {
        var pool = Executors.newFixedThreadPool(8);
        try {
            for (int round = 0; round < 200; round++) {
                var record = LAYOUT.open(sink);
                var start = new CountDownLatch(1);
                var done = new CountDownLatch(8);
                for (int t = 0; t < 8; t++) {
                    pool.execute(() -> {
                        try {
                            start.await();
                            LAYOUT.close(record);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            done.countDown();
                        }
                    });
                }
                start.countDown();
                assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(delivered).hasSize(200).doesNotHaveDuplicates();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aLayoutHasEachKeyOnce() {
        assertThatThrownBy(() -> MetricsLayout.of(ITEMS, WAIT, ITEMS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("KeysTest.Items");
        assertThatThrownBy(() -> MetricsLayout.of(ITEMS, null)).isInstanceOf(NullPointerException.class);
        // A layout with nothing in it opens a record like any other, that only it can close.
        var empty = MetricsLayout.of();
        var record = empty.open(sink);
        record.addCount(ITEMS, 1);
        record.addProperty("P", "v");
        record.close();
        assertThat(record.isOpen()).isTrue();
        empty.close(record);
        assertThat(record.metrics()).hasSize(2);
    }

    @Test
    void aKeyMadeAfterTheLayoutIsAnEntryLikeAnyOther() {
        var record = LAYOUT.open(sink);
        var late = CountKey.of("KeysTest.MadeLate." + System.nanoTime());
        record.addCount(late, 2);
        record.addCount(late.name(), 3);
        assertThat(record.count(late)).isEqualTo(5);
        assertThat(record.metrics()).hasSize(1);
    }

    @Test
    void aUnitOfWorkStartedFromALayoutsRecordIsAPlainRecord() {
        var record = LAYOUT.open(sink);
        record.addCount(ITEMS, 1);
        var child = record.newUnitOfWork();
        child.addCount(ITEMS, 5);
        child.addProperty(TIER, "child");
        child.close();
        assertThat(delivered).containsExactly(child);
        assertThat(child.parent()).isSameAs(record);
        assertThat(child.count(ITEMS)).isEqualTo(5);
        assertThat(record.count(ITEMS)).isEqualTo(1);
        assertThat(record.property(TIER)).isNull();
    }

    // ---- entries outside a layout

    @Test
    void aRecordGrowsPastItsFirstEntries() {
        for (boolean propertyFirst : new boolean[] {true, false}) {
            var record = MetricsRecord.open(sink);
            var keys = new ArrayList<CountKey>();
            if (propertyFirst) {
                record.addProperty(NOTE, "first");
            }
            for (int i = 0; i < 100; i++) {
                var key = CountKey.of("KeysTest.Grow" + i);
                keys.add(key);
                if (i % 2 == 0) {
                    record.addCount(key, i);
                } else {
                    record.addCount(key.name(), i);
                }
            }
            // The first property of a record that has already grown.
            record.addProperty(TIER, 99);
            record.addProperty("KeysTest.Shard", "s");
            for (int i = 0; i < 100; i++) {
                record.addCount(keys.get(i), 1);
                assertThat(record.count(keys.get(i).name())).isEqualTo(i + 1);
            }
            assertThat(record.property(TIER)).isEqualTo("99");
            assertThat(record.property(SHARD)).isEqualTo("s");
            assertThat(record.property(NOTE)).isEqualTo(propertyFirst ? "first" : null);
            assertThat(record.metrics()).hasSize(propertyFirst ? 103 : 102);
            record.close();
            assertThat(record.find(keys.get(99)))
                    .isEqualTo(new Metric.Count("KeysTest.Grow99", 100, 2, MetricUnit.ONE));
        }
    }

    // ---- threads

    @Test
    void writesByKeyAndByNameFromManyThreadsAddUp() throws Exception {
        int threads = 8;
        int perThread = 20_000;
        var pool = Executors.newFixedThreadPool(threads);
        try {
            for (var record : both()) {
                var start = new CountDownLatch(1);
                var done = new CountDownLatch(threads);
                var failures = new CopyOnWriteArrayList<Throwable>();
                for (int t = 0; t < threads; t++) {
                    boolean byKey = t % 2 == 0;
                    pool.execute(() -> {
                        try {
                            start.await();
                            // The first writes of every entry race with each other.
                            for (int i = 0; i < perThread; i++) {
                                if (byKey) {
                                    record.addCount(ITEMS, 1);
                                    record.addCount(EXTRA, 2);
                                    record.addTimeNanos(WAIT, 3);
                                    record.addLevel(DEPTH, 1);
                                    record.addProperty(TIER, "t");
                                    record.addProperty(NOTE, 1);
                                } else {
                                    record.addCount("KeysTest.Items", 1);
                                    record.addCount("KeysTest.Extra", 2);
                                    record.addTimeNanos("KeysTest.Wait", 3);
                                    record.addLevel("KeysTest.Depth", 1);
                                    record.addProperty("KeysTest.Tier", "t");
                                    record.addProperty("KeysTest.Note", 1);
                                }
                                if (i % 1000 == 0) {
                                    // Readers of a record that is being written see whole entries.
                                    var items = record.find(ITEMS);
                                    if (items != null && items.sum() != items.samples()) {
                                        failures.add(new AssertionError(items));
                                    }
                                    var extra = record.find(Metric.Count.class, "KeysTest.Extra");
                                    if (extra != null && extra.sum() != 2.0 * extra.samples()) {
                                        failures.add(new AssertionError(extra));
                                    }
                                }
                            }
                        } catch (Throwable e) {
                            failures.add(e);
                        } finally {
                            done.countDown();
                        }
                    });
                }
                start.countDown();
                assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
                assertThat(failures).isEmpty();
                int total = threads * perThread;
                assertThat(record.metrics()).containsExactlyInAnyOrder(
                        new Metric.Count("KeysTest.Items", total, total, MetricUnit.ONE),
                        new Metric.Count("KeysTest.Extra", 2.0 * total, total, MetricUnit.ONE),
                        new Metric.Time("KeysTest.Wait", Duration.ofNanos(3L * total), total, MetricUnit.NANOSECONDS),
                        new Metric.Level("KeysTest.Depth", total, total, MetricUnit.ONE),
                        new Metric.Property("KeysTest.Tier", "t"),
                        new Metric.Property("KeysTest.Note", "1"));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void anyTotalIsReadBackAsItWasWritten() {
        // Values an implementation might be tempted to use for "absent".
        long[] times = {0xFFF8_DEAD_0000_0001L, Long.MIN_VALUE, -1, 0, Long.MAX_VALUE};
        double[] counts = {Double.NaN,
                Double.longBitsToDouble(0xFFF8_DEAD_0000_0001L),
                -0.0,
                0.0,
                Double.NEGATIVE_INFINITY};
        for (int i = 0; i < times.length; i++) {
            for (var record : both()) {
                var extraTime = TimeKey.of("KeysTest.ExtraTime");
                record.addTimeNanos(WAIT, times[i]);
                record.addTimeNanos(extraTime, times[i]);
                record.addCount(ITEMS, counts[i]);
                record.addCount(EXTRA, counts[i]);
                for (int round = 0; round < 2; round++) {
                    for (var key : List.of(WAIT, extraTime)) {
                        assertThat(record.timeNanos(key)).isEqualTo(times[i]);
                        assertThat(record.timeNanos(key.name())).isEqualTo(times[i]);
                        assertThat(record.time(key)).isEqualTo(Duration.ofNanos(times[i]));
                        assertThat(record.time(key.name())).isEqualTo(Duration.ofNanos(times[i]));
                        assertThat(record.find(key))
                                .isEqualTo(new Metric.Time(key.name(),
                                        Duration.ofNanos(times[i]),
                                        1,
                                        MetricUnit.NANOSECONDS));
                    }
                    for (var key : List.of(ITEMS, EXTRA)) {
                        // What adding the value to an empty entry makes of it.
                        long bits = Double.doubleToRawLongBits(0.0 + counts[i]);
                        assertThat(Double.doubleToRawLongBits(record.count(key))).isEqualTo(bits);
                        assertThat(Double.doubleToRawLongBits(record.count(key.name()))).isEqualTo(bits);
                        assertThat(Double.doubleToRawLongBits(record.find(key).sum())).isEqualTo(bits);
                    }
                    closeEither(record);
                }
            }
        }
    }

    /**
     * A stress test of what a thread sees of a record it holds while another thread writes and closes it, with
     * nothing between the two threads but the record itself: each round the reader uses one way of reading, over
     * and over, with no other synchronization, until it sees the final value. Everything it sees on the way must
     * be a state the record was in. It cannot prove the absence of a race, and a path whose last value is there
     * before the close may never read the closed record here; it fails when a read path returns something that
     * was never true, or never comes to see the end. Reads of a closed record are checked, with coordination, in
     * {@link #aClosedRecordIsReadInFullWithoutItsMonitor}.
     */
    @Test
    void aReaderSeesOnlyStatesTheRecordWasInAndInTheEndAllOfIt() throws Exception {
        List<Function<MetricsRecord, Object>> paths = List.of(
                r -> r.count(ITEMS),
                r -> r.count("KeysTest.Items"),
                r -> r.count(EXTRA),
                r -> r.timeNanos(WAIT),
                r -> r.time("KeysTest.Wait"),
                r -> r.property(TIER),
                r -> r.property("KeysTest.Note"),
                r -> r.find(ITEMS),
                r -> r.find(Metric.Count.class, "KeysTest.Extra"),
                r -> r.metrics(),
                r -> {
                    var seen = new ArrayList<String>();
                    r.forEach(new MetricsVisitor() {
                        @Override
                        public void count(String name, double sum, int samples, MetricUnit unit) {
                            seen.add(name + "=" + sum + "/" + samples);
                        }

                        @Override
                        public void time(String name, long totalNanos, int samples, MetricUnit firstUnit) {
                            seen.add(name + "=" + totalNanos + "/" + samples);
                        }

                        @Override
                        public void property(String name, String value) {
                            seen.add(name + "=" + value);
                        }
                    });
                    return seen;
                },
                MetricsRecord::toString);
        var pool = Executors.newFixedThreadPool(1);
        try {
            for (int round = 0; round < 1200; round++) {
                boolean layout = round % 2 == 0;
                var path = paths.get((round / 2) % paths.size());
                // What the path returns for a record written like the one below, in every state it goes through
                // and at the end.
                var reference = layout ? LAYOUT.open(sink) : MetricsRecord.open(sink);
                var states = new ArrayList<Object>();
                states.add(path.apply(reference));
                for (int step = 0; step < 6; step++) {
                    write(reference, step);
                    states.add(path.apply(reference));
                }
                closeEither(reference);
                Object last = path.apply(reference);
                states.add(last);

                var record = layout ? LAYOUT.open(sink) : MetricsRecord.open(sink);
                var failures = new CopyOnWriteArrayList<Object>();
                var started = new CountDownLatch(1);
                int[] atTheEnd = new int[1];
                var done = pool.submit(() -> {
                    started.countDown();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                    while (true) {
                        Object seen = path.apply(record);
                        if (!states.contains(seen)) {
                            failures.add(String.valueOf(seen));
                            return;
                        }
                        // Some paths show their last value before the record is closed, so go on for a while
                        // after the first sight of it.
                        if (Objects.equals(seen, last) && ++atTheEnd[0] == 200) {
                            return;
                        }
                        if (System.nanoTime() > deadline) {
                            failures.add("never saw " + last + ", last " + seen);
                            return;
                        }
                    }
                });
                // The reader has the record, safely, before anything is written to it.
                started.await();
                for (int step = 0; step < 6; step++) {
                    write(record, step);
                }
                closeEither(record);
                done.get(60, TimeUnit.SECONDS);
                assertThat(failures).isEmpty();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aClosedRecordIsReadInFullWithoutItsMonitor() throws Exception {
        var pool = Executors.newFixedThreadPool(1);
        try {
            for (var record : both()) {
                for (int step = 0; step < 6; step++) {
                    write(record, step);
                }
                closeEither(record);
                var duration = record.duration();
                var expected = List.of(
                        new Metric.Count("KeysTest.Items", 4, 2, MetricUnit.ONE),
                        new Metric.Time("KeysTest.Wait", Duration.ofNanos(7), 300, MetricUnit.NANOSECONDS),
                        new Metric.Property("KeysTest.Tier", "gold"),
                        new Metric.Count("KeysTest.Extra", 1, 1, MetricUnit.ONE),
                        new Metric.Property("KeysTest.Note", "5"));
                // Another thread reads everything while this one holds the record's monitor: a read that
                // locked would not come back.
                Future<?> read;
                synchronized (record) {
                    read = pool.submit(() -> {
                        assertThat(record.isOpen()).isFalse();
                        assertThat(record.metrics()).containsExactlyInAnyOrderElementsOf(expected);
                        var visited = new ArrayList<Metric>();
                        record.forEach(new MetricsVisitor() {
                            @Override
                            public void count(String name, double sum, int samples, MetricUnit unit) {
                                visited.add(new Metric.Count(name, sum, samples, unit));
                            }

                            @Override
                            public void time(String name, long totalNanos, int samples, MetricUnit firstUnit) {
                                visited.add(new Metric.Time(name,
                                        Duration.ofNanos(totalNanos),
                                        samples,
                                        MetricUnit.NANOSECONDS));
                            }

                            @Override
                            public void property(String name, String value) {
                                visited.add(new Metric.Property(name, value));
                            }
                        });
                        assertThat(visited).isEqualTo(record.metrics());
                        assertThat(record.count(ITEMS)).isEqualTo(4);
                        assertThat(record.count("KeysTest.Items")).isEqualTo(4);
                        assertThat(record.count(EXTRA)).isEqualTo(1);
                        assertThat(record.count("KeysTest.Extra")).isEqualTo(1);
                        assertThat(record.timeNanos(WAIT)).isEqualTo(7);
                        assertThat(record.timeNanos("KeysTest.Wait")).isEqualTo(7);
                        assertThat(record.time(WAIT)).isEqualTo(Duration.ofNanos(7));
                        assertThat(record.time("KeysTest.Wait")).isEqualTo(Duration.ofNanos(7));
                        assertThat(record.property(TIER)).isEqualTo("gold");
                        assertThat(record.property("KeysTest.Tier")).isEqualTo("gold");
                        assertThat(record.property(NOTE)).isEqualTo("5");
                        assertThat(record.property("KeysTest.Note")).isEqualTo("5");
                        assertThat(record.find(WAIT)).isEqualTo(expected.get(1));
                        assertThat(record.find(EXTRA)).isEqualTo(expected.get(3));
                        assertThat(record.find(Metric.Property.class, "KeysTest.Tier")).isEqualTo(expected.get(2));
                        assertThat(record.find(Metric.Count.class, "KeysTest.Extra")).isEqualTo(expected.get(3));
                        assertThat(record.duration()).isEqualTo(duration);
                        assertThat(record.toString()).startsWith("MetricsRecord[closed").contains("KeysTest.Wait=7ns");
                        // Writes and further closes are dropped without the monitor too.
                        record.addCount(ITEMS, 1);
                        record.addProperty("KeysTest.Tier", "late");
                        closeEither(record);
                        assertThat(record.count(ITEMS)).isEqualTo(4);
                    });
                    read.get(30, TimeUnit.SECONDS);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void write(MetricsRecord record, int step) {
        switch (step) {
            case 0 -> record.addCount(ITEMS, 3);
            case 1 -> record.addTimeNanos(WAIT, 7, 300);
            case 2 -> record.addProperty(TIER, "gold");
            case 3 -> record.addCount(EXTRA, 1);
            case 4 -> record.addProperty(NOTE, 5);
            default -> record.addCount("KeysTest.Items", 1);
        }
    }

    // ---- the disabled record

    @Test
    void theDisabledRecordIgnoresKeysAndAllocatesNothing() {
        var disabled = MetricsRecord.disabled();
        var bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long thread = Thread.currentThread().threadId();
        Duration second = Duration.ofSeconds(1);
        var visitor = new MetricsVisitor() {};
        long allocated = Long.MAX_VALUE;
        for (int round = 0; round < 5; round++) {
            long before = bean.getThreadAllocatedBytes(thread);
            for (int i = 0; i < 100_000; i++) {
                disabled.addCount(ITEMS, i);
                disabled.addCount(ITEMS, i, 2);
                disabled.addCount((CountKey) null, i);
                disabled.addTime(WAIT, second);
                disabled.addTimeNanos(WAIT, i);
                disabled.addTimeNanos(WAIT, i, 2);
                disabled.addLevel(DEPTH, i);
                disabled.addLevel(DEPTH, i, 0);
                disabled.addProperty(TIER, "gold");
                disabled.addProperty((PropertyKey) null, "gold");
                try (var timer = disabled.startTimer(WAIT)) {
                    disabled.count(ITEMS);
                }
                disabled.time(WAIT);
                disabled.timeNanos(WAIT);
                disabled.timeNanos("KeysTest.Wait");
                disabled.property(TIER);
                disabled.find(ITEMS);
                disabled.find(WAIT);
                disabled.find(DEPTH);
                disabled.find(TIER);
                disabled.forEach(visitor);
                LAYOUT.close(disabled);
            }
            allocated = Math.min(allocated, bean.getThreadAllocatedBytes(thread) - before);
        }
        assertThat(allocated).isLessThan(1024);
        assertThat(disabled.metrics()).isEmpty();
        assertThat(disabled.count(ITEMS)).isZero();
        assertThat(disabled.startTimer(WAIT)).isSameAs(disabled.startTimer("x"));
    }

    private void closeEither(MetricsRecord record) {
        LAYOUT.close(record);
        record.close();
    }
}
