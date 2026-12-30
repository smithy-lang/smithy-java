/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Units, individual calls, observations and the index of names: what most records never have. */
class MetricsDetailTest {

    private static final CountKey ITEMS = CountKey.of("DetailTest.Items");
    private static final CountKey SIZE = CountKey.of("DetailTest.Size", MetricUnit.BYTES);
    private static final CountKey BLOB = CountKey.of("DetailTest.Blob", MetricUnit.KILOBYTES);
    private static final TimeKey WAIT = TimeKey.of("DetailTest.Wait");
    private static final LevelKey DEPTH = LevelKey.of("DetailTest.Depth");
    private static final PropertyKey USER = PropertyKey.of("DetailTest.User");
    private static final MetricsLayout LAYOUT = MetricsLayout.of(ITEMS, SIZE, BLOB, WAIT, DEPTH, USER);
    private static final MetricsGroup GROUP = MetricsGroup.of("DetailTest.Group");
    private static final Set<MetricKind> ALL = EnumSet.allOf(MetricKind.class);
    private static final MetricUnit NANOS = MetricUnit.NANOSECONDS;

    /** Records what it is given, and asks for the calls of some kinds. */
    private static final class Sink implements MetricsSink {
        final List<MetricsRecord> records = new ArrayList<>();
        private final Set<MetricKind> wanted;
        int asked;

        Sink(Set<MetricKind> wanted) {
            this.wanted = wanted;
        }

        @Override
        public void accept(MetricsRecord record) {
            records.add(record);
        }

        @Override
        public Set<MetricKind> wantsCalls() {
            asked++;
            return wanted;
        }
    }

    private static List<Metric> visit(MetricsRecord record, Set<MetricKind> wanted) {
        return visit(record, MetricsGroup.DEFAULT, wanted);
    }

    private static List<Metric> visit(MetricsRecord record, MetricsGroup group, Set<MetricKind> wanted) {
        var seen = new ArrayList<Metric>();
        record.forEach(group, collect(seen, wanted));
        return seen;
    }

    private static MetricsVisitor collect(List<Metric> seen, Set<MetricKind> wanted) {
        return new MetricsVisitor() {
            @Override
            public Set<MetricKind> wantsCalls() {
                return wanted;
            }

            @Override
            public void count(String name, double sum, int samples, MetricUnit unit) {
                seen.add(new Metric.Count(name, sum, samples, unit));
            }

            @Override
            public void time(String name, long totalNanos, int samples, MetricUnit firstUnit) {
                seen.add(MetricsDetailTest.time(name, totalNanos, samples, firstUnit));
            }

            @Override
            public void level(String name, double sum, int samples, MetricUnit unit) {
                seen.add(new Metric.Level(name, sum, samples, unit));
            }

            @Override
            public void property(String name, String value) {
                seen.add(new Metric.Property(name, value));
            }

            @Override
            public void observation(
                    String name,
                    double value,
                    int samples,
                    MetricUnit unit,
                    List<MetricsDimension> dimensions
            ) {
                seen.add(new Metric.Observation(name, value, samples, unit, dimensions));
            }
        };
    }

    private static Metric.Time time(String name, long nanos, int samples, MetricUnit unit) {
        return new Metric.Time(name, Duration.ofNanos(nanos), samples, unit);
    }

    private static Metric.Count count(CountKey key, double sum, int samples, MetricUnit unit) {
        return new Metric.Count(key.name(), sum, samples, unit);
    }

    private static List<MetricsRecord> both(MetricsSink sink) {
        return List.of(LAYOUT.open(sink), MetricsRecord.open(sink));
    }

    // ---- units

    @Test
    void everyPairOfUnitsConvertsThereAndBackOrIsRefused() {
        for (var from : MetricUnit.values()) {
            for (var to : MetricUnit.values()) {
                if (from.isCompatibleWith(to)) {
                    double there = from.convert(3, to);
                    assertThat(to.convert(there, from)).isCloseTo(3, Offset.offset(1e-12));
                    assertThat(to.isCompatibleWith(from)).isTrue();
                } else {
                    assertThatThrownBy(() -> from.convert(3, to)).isInstanceOf(IllegalArgumentException.class);
                }
            }
        }
        assertThat(MetricUnit.TERABYTES.convert(1, MetricUnit.BITS)).isEqualTo(8e12);
        assertThat(MetricUnit.BITS.convert(16, MetricUnit.BYTES)).isEqualTo(2);
        assertThat(MetricUnit.PERCENT.convert(50, MetricUnit.ONE)).isEqualTo(0.5);
        assertThat(MetricUnit.BYTES.convert(1001, MetricUnit.KILOBYTES)).isEqualTo(1.001);
    }

    @Test
    void anEntryIsInTheUnitOfItsFirstWriteAndAKeyReadsInItsOwn() {
        for (var record : both(new Sink(Set.of()))) {
            record.addCount(SIZE.name(), 1, MetricUnit.KILOBYTES);
            record.addCount(SIZE, 500);
            record.addCount(SIZE.name(), 500, MetricUnit.BYTES);

            assertThat(record.count(SIZE)).isEqualTo(2000);
            assertThat(record.count(SIZE.name())).isEqualTo(2);
            var whole = count(SIZE, 2, 3, MetricUnit.KILOBYTES);
            assertThat(record.find(SIZE)).isEqualTo(whole);
            assertThat(record.find(Metric.Count.class, SIZE.name())).isEqualTo(whole);
            assertThat(record.metrics()).containsExactly(whole);
            assertThat(visit(record, Set.of())).containsExactly(whole);
            record.close();
            LAYOUT.close(record);
            assertThat(record.metrics()).containsExactly(whole);
            assertThat(visit(record, Set.of())).containsExactly(whole);
        }
    }

    @Test
    void bytesAddedToAKeyInBytesStayWhole() {
        var record = LAYOUT.open(new Sink(Set.of()));
        record.addCount(SIZE.name(), 1, MetricUnit.KILOBYTES);
        record.addCount(SIZE, 1001);
        assertThat(record.count(SIZE)).isEqualTo(2001);
    }

    @Test
    void anIncompatibleUnitIsRefusedByAnEmptyPlaceTooAndARatioEverywhere() {
        for (var record : both(new Sink(ALL))) {
            assertThatThrownBy(() -> record.addCount(ITEMS.name(), 1, MetricUnit.RATIO))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> record.addLevel("DetailTest.Rate", 1, MetricUnit.RATIO))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(record.metrics()).isEmpty();
            record.addCount(ITEMS, 1);
            record.addCount(ITEMS, 2);
            assertThatThrownBy(() -> record.addCount(ITEMS.name(), 1, MetricUnit.BYTES))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(record.findAll(Metric.Count.class, ITEMS.name())).hasSize(2);
        }
        var record = LAYOUT.open(new Sink(Set.of()));
        assertThatThrownBy(() -> record.addCount(SIZE.name(), 1, MetricUnit.SECONDS))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CountKey.of("DetailTest.RatioCount", MetricUnit.RATIO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LevelKey.of("DetailTest.RatioLevel", MetricUnit.RATIO))
                .isInstanceOf(IllegalArgumentException.class);
        // The refusal did not take the names.
        assertThat(CountKey.of("DetailTest.RatioCount").unit()).isEqualTo(MetricUnit.ONE);
        assertThat(LevelKey.of("DetailTest.RatioLevel").unit()).isEqualTo(MetricUnit.ONE);
    }

    @Test
    void aKeyCannotReadAnEntryInAUnitItCannotBeConvertedTo() {
        var record = MetricsRecord.open(new Sink(Set.of()));
        record.addCount(SIZE.name(), 2, MetricUnit.SECONDS);
        assertThatThrownBy(() -> record.count(SIZE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> record.addCount(SIZE, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(record.find(SIZE).unit()).isEqualTo(MetricUnit.SECONDS);
        record.close();
    }

    @Test
    void aTimeGivenInAUnitIsKeptInNanosecondsAndItsFirstUnitIsSeen() {
        for (boolean byKey : new boolean[] {true, false}) {
            for (var record : both(new Sink(Set.of()))) {
                if (byKey) {
                    record.addTime(WAIT, 2.5, MetricUnit.MILLISECONDS);
                    record.addTime(WAIT.name(), 3, MetricUnit.SECONDS, 3);
                } else {
                    record.addTime(WAIT.name(), 2.5, MetricUnit.MILLISECONDS);
                    record.addTime(WAIT, 3, MetricUnit.SECONDS, 3);
                }
                record.addTimeNanos(WAIT, 7);
                record.addTime(WAIT.name(), Duration.ofNanos(1));
                var whole = time(WAIT.name(), 3_002_500_008L, 6, MetricUnit.MILLISECONDS);
                assertThat(record.find(WAIT)).isEqualTo(whole);
                assertThat(visit(record, Set.of())).containsExactly(whole);
                assertThat(record.timeNanos(WAIT)).isEqualTo(3_002_500_008L);
                assertThat(record.timeNanos(WAIT.name())).isEqualTo(3_002_500_008L);
                assertThat(record.time(WAIT.name())).isEqualTo(whole.total());
                record.close();
            }
        }
        var record = LAYOUT.open(new Sink(Set.of()));
        record.addTimeNanos(WAIT, 1);
        record.addTime(WAIT, 1, MetricUnit.SECONDS);
        assertThat(record.find(WAIT).firstUnit()).isEqualTo(NANOS);
    }

    @Test
    void aTimeThatIsNoTimeOrDoesNotFitIsRefused() {
        for (var record : both(new Sink(ALL))) {
            assertThatThrownBy(() -> record.addTime(WAIT, 1, MetricUnit.BYTES))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> record.addTime(WAIT.name(), Double.NaN, MetricUnit.SECONDS))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> record.addTime(WAIT, 0x1p63, NANOS)).isInstanceOf(ArithmeticException.class);
            assertThatThrownBy(() -> record.addTime(WAIT, Double.POSITIVE_INFINITY, MetricUnit.SECONDS))
                    .isInstanceOf(ArithmeticException.class);
            assertThatThrownBy(() -> record.addTime(WAIT, Math.nextDown(-0x1p63), NANOS))
                    .isInstanceOf(ArithmeticException.class);
            assertThatThrownBy(() -> record.addTime(WAIT, 1, NANOS, 0)).isInstanceOf(IllegalArgumentException.class);
            assertThat(record.metrics()).isEmpty();
            record.addTime(WAIT, -0x1p63, NANOS);
            assertThat(record.timeNanos(WAIT)).isEqualTo(Long.MIN_VALUE);
            record.addTime(WAIT, Math.nextDown(0x1p63), NANOS);
            assertThat(record.timeNanos(WAIT)).isEqualTo(Long.MIN_VALUE + (long) Math.nextDown(0x1p63));
            record.close();
        }
        // Nothing is looked at once the record is closed.
        MetricsRecord.disabled().addTime(WAIT, Double.NaN, MetricUnit.BYTES);
        MetricsRecord.disabled().addObservation(null, 1, null);
    }

    // ---- individual calls

    @Test
    void callsAreKeptForTheKindsTheSinkWantsAndOnlyThose() {
        var sink = new Sink(Set.of(MetricKind.COUNT));
        for (var record : both(sink)) {
            assertThat(record.keepsCalls(MetricKind.COUNT)).isTrue();
            assertThat(record.keepsCalls(MetricKind.TIME)).isFalse();
            record.addCount(ITEMS, 1);
            record.addTimeNanos(WAIT, 10);
            assertThat(record.findAll(Metric.Count.class, ITEMS.name()))
                    .containsExactly(count(ITEMS, 1, 1, MetricUnit.ONE));
            record.addCount(ITEMS.name(), 5, MetricUnit.ONE, 4);
            record.addTimeNanos(WAIT, 20);
            record.addCount(ITEMS, 2);

            Metric[] calls = {
                    count(ITEMS, 1, 1, MetricUnit.ONE),
                    count(ITEMS, 5, 4, MetricUnit.ONE),
                    count(ITEMS, 2, 1, MetricUnit.ONE)};
            var sum = count(ITEMS, 8, 6, MetricUnit.ONE);
            var times = time(WAIT.name(), 30, 2, NANOS);
            // Live, and then delivered.
            for (int i = 0; i < 2; i++) {
                assertThat(record.findAll(Metric.Count.class, ITEMS.name())).containsExactly(
                        count(ITEMS, 1, 1, MetricUnit.ONE),
                        count(ITEMS, 5, 4, MetricUnit.ONE),
                        count(ITEMS, 2, 1, MetricUnit.ONE));
                assertThat(record.findAll(Metric.Time.class, WAIT.name())).containsExactly(times);
                assertThat(record.find(ITEMS)).isEqualTo(sum);
                assertThat(record.metrics()).containsExactly(sum, times);
                assertThat(visit(record, Set.of())).containsExactly(sum, times);
                assertThat(visit(record, ALL)).startsWith(calls).hasSize(4).endsWith(times);
                record.close();
                LAYOUT.close(record);
            }
        }
        assertThat(sink.records).hasSize(2);
        assertThat(sink.asked).isEqualTo(2);
    }

    @Test
    void callsKeepWhatWasWrittenInTheUnitOfTheFirst() {
        for (var record : both(new Sink(ALL))) {
            // Through the key's kilobytes this would be 1000.9999999999999 bytes.
            record.addCount(BLOB.name(), 1001, MetricUnit.BYTES);
            assertThat(record.findAll(Metric.Count.class, BLOB.name()))
                    .containsExactly(count(BLOB, 1001, 1, MetricUnit.BYTES));
            record.addCount(BLOB, 2);
            record.addCount(BLOB.name(), 3, MetricUnit.BYTES);
            var calls = List.of(
                    count(BLOB, 1001, 1, MetricUnit.BYTES),
                    count(BLOB, 2000, 1, MetricUnit.BYTES),
                    count(BLOB, 3, 1, MetricUnit.BYTES));
            assertThat(record.findAll(Metric.Count.class, BLOB.name())).isEqualTo(calls);
            assertThat(visit(record, ALL)).isEqualTo(calls);

            record.addTime(WAIT, 1, MetricUnit.SECONDS);
            record.addTimeNanos(WAIT, 5);
            assertThat(record.findAll(Metric.Time.class, WAIT.name())).containsExactly(
                    time(WAIT.name(), 1_000_000_000, 1, MetricUnit.SECONDS),
                    time(WAIT.name(), 5, 1, MetricUnit.SECONDS));

            // The first call is what the sum says, and a sum starts at 0.0.
            record.addLevel(DEPTH, -0.0);
            record.addLevel(DEPTH, 1);
            assertThat(Double.doubleToRawLongBits(record.findAll(Metric.Level.class, DEPTH.name()).get(0).sum()))
                    .isZero();
            record.close();
        }
    }

    @Test
    void aRefusedCallIsNotKept() {
        for (var record : both(new Sink(ALL))) {
            record.addTimeNanos(WAIT, Long.MAX_VALUE);
            assertThatThrownBy(() -> record.addTimeNanos(WAIT, 1)).isInstanceOf(ArithmeticException.class);
            record.addTimeNanos(WAIT, -1);
            assertThatThrownBy(() -> record.addTimeNanos(WAIT.name(), 5)).isInstanceOf(ArithmeticException.class);
            record.addCount(ITEMS, 1, Integer.MAX_VALUE);
            assertThatThrownBy(() -> record.addCount(ITEMS, 1)).isInstanceOf(ArithmeticException.class);
            assertThat(record.findAll(Metric.Time.class, WAIT.name())).hasSize(2);
            assertThat(record.findAll(Metric.Count.class, ITEMS.name())).hasSize(1);
            record.close();
        }
    }

    @Test
    void groupsChildrenAndUnitsOfWorkKeepTheSameCalls() {
        var sink = new Sink(Set.of(MetricKind.TIME));
        var record = LAYOUT.open(sink);
        var child = record.newChild();
        var grouped = record.newChild(GROUP);
        var unit = grouped.newUnitOfWork();
        assertThat(sink.asked).isEqualTo(1);
        for (var handle : List.of(record, child, grouped, unit)) {
            assertThat(handle.keepsCalls(MetricKind.TIME)).isTrue();
            assertThat(handle.keepsCalls(MetricKind.LEVEL)).isFalse();
        }
        record.addTimeNanos(WAIT, 1);
        child.addTimeNanos(WAIT.name(), 2);
        for (var handle : List.of(grouped, unit)) {
            handle.addTimeNanos(WAIT, 3);
            handle.addTimeNanos(WAIT, 4);
            assertThat(handle.findAll(Metric.Time.class, WAIT.name()))
                    .containsExactly(time(WAIT.name(), 3, 1, NANOS), time(WAIT.name(), 4, 1, NANOS));
        }
        var own = List.of(time(WAIT.name(), 1, 1, NANOS), time(WAIT.name(), 2, 1, NANOS));
        assertThat(child.findAll(Metric.Time.class, WAIT.name())).isEqualTo(own);
        assertThat(visit(record, GROUP, ALL)).hasSize(2);
        assertThat(visit(record, GROUP, Set.of())).containsExactly(time(WAIT.name(), 7, 2, NANOS));
        child.close();
        grouped.close();
        unit.close();
        LAYOUT.close(record);
        assertThat(sink.records).hasSize(2);
        assertThat(visit(record, ALL)).isEqualTo(own);
        assertThat(visit(record, GROUP, ALL)).hasSize(2);
    }

    @Test
    void anOwnerCanAskItsSinksOnce() {
        var counts = new Sink(Set.of(MetricKind.COUNT));
        var levels = new Sink(Set.of(MetricKind.LEVEL));
        var layout = LAYOUT.keepCallsFor(counts, levels, r -> {});
        var plain = new Sink(ALL);
        for (var made : List.of(layout, layout.childGrace(Duration.ZERO))) {
            var record = made.open(plain);
            assertThat(record.keepsCalls(MetricKind.COUNT)).isTrue();
            assertThat(record.keepsCalls(MetricKind.TIME)).isFalse();
            assertThat(record.newUnitOfWork().keepsCalls(MetricKind.LEVEL)).isTrue();
            LAYOUT.close(record);
            assertThat(record.isOpen()).isTrue();
            made.close(record);
            assertThat(record.isOpen()).isFalse();
        }
        assertThat(plain.asked).isZero();
        assertThat(counts.asked).isEqualTo(1);
        assertThat(LAYOUT.childGrace(Duration.ofSeconds(1)).open(plain).keepsCalls(MetricKind.TIME)).isTrue();
        assertThat(LAYOUT.open(r -> {}).keepsCalls(MetricKind.COUNT)).isFalse();
        assertThat(MetricsRecord.disabled().keepsCalls(MetricKind.COUNT)).isFalse();
    }

    @Test
    void preparingALayoutTwiceKeepsWhatBothSinksWant() {
        var layout = LAYOUT.keepCallsFor(new Sink(Set.of(MetricKind.COUNT)))
                .keepCallsFor(new Sink(Set.of(MetricKind.TIME)));
        var record = layout.open(r -> {});
        assertThat(record.keepsCalls(MetricKind.COUNT)).isTrue();
        assertThat(record.keepsCalls(MetricKind.TIME)).isTrue();
        assertThat(record.keepsCalls(MetricKind.LEVEL)).isFalse();
        layout.close(record);
    }

    @Test
    void whatASinkWantsDoesNotChangeASum() {
        for (var wanted : List.of(ALL, Set.<MetricKind>of(), Set.of(MetricKind.TIME))) {
            for (var record : both(new Sink(wanted))) {
                record.addLevel(DEPTH, -0.0);
                assertThat(Double.doubleToRawLongBits(record.find(DEPTH).sum()))
                        .isEqualTo(Double.doubleToRawLongBits(0.0));
                record.close();
            }
        }
    }

    @Test
    void aPropertyWhoseTextIsMadeWhileItsHandleClosesIsDropped() {
        var record = MetricsRecord.open(new Sink(Set.of()));
        var other = record.newChild();
        var child = record.newChild();
        for (var handle : List.of(child, record)) {
            var closing = new Object() {
                @Override
                public String toString() {
                    handle.close();
                    return "late";
                }
            };
            handle.addProperty("ByName", closing);
            assertThat(other.metrics()).isEmpty();
        }
        var keyed = other.newChild();
        keyed.addProperty(USER, new Object() {
            @Override
            public String toString() {
                keyed.close();
                return "late";
            }
        });
        assertThat(other.metrics()).isEmpty();
        other.close();
        assertThat(record.metrics()).isEmpty();
    }

    @Test
    void aVisitorOfALiveRecordSeesOneMoment() {
        for (var record : both(new Sink(ALL))) {
            record.addCount(ITEMS, 1);
            record.addCount(ITEMS, 2);
            record.addObservation("Ratio", 0.5, MetricUnit.RATIO);
            var seen = new ArrayList<Metric>();
            var inner = collect(seen, ALL);
            record.forEach(new MetricsVisitor() {
                @Override
                public Set<MetricKind> wantsCalls() {
                    assertThat(Thread.holdsLock(record)).isFalse();
                    return ALL;
                }

                @Override
                public void count(String name, double sum, int samples, MetricUnit unit) {
                    inner.count(name, sum, samples, unit);
                    record.addCount(ITEMS, 10);
                    record.addObservation("Ratio", 0.6, MetricUnit.RATIO);
                }

                @Override
                public void observation(
                        String name,
                        double value,
                        int samples,
                        MetricUnit unit,
                        List<MetricsDimension> dimensions
                ) {
                    inner.observation(name, value, samples, unit, dimensions);
                }
            });
            assertThat(seen).containsExactly(
                    count(ITEMS, 1, 1, MetricUnit.ONE),
                    count(ITEMS, 2, 1, MetricUnit.ONE),
                    new Metric.Observation("Ratio", 0.5, 1, MetricUnit.RATIO, List.of()));
            record.close();
        }
    }

    @Test
    void nothingOfAVisitorRunsWithTheMonitorHeld() {
        var record = MetricsRecord.open(new Sink(ALL));
        var child = record.newChild(GROUP);
        var asking = new MetricsVisitor() {
            @Override
            public Set<MetricKind> wantsCalls() {
                throw new AssertionError("called");
            }
        };
        synchronized (record) {
            for (var handle : List.of(record, child)) {
                assertThatThrownBy(() -> handle.forEach(asking)).isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> handle.forEach(GROUP, asking)).isInstanceOf(IllegalStateException.class);
            }
        }
        child.close();
        record.close();
    }

    // ---- observations

    @Test
    void observationsAreKeptOneByOneWithTheirDimensions() {
        var sink = new Sink(Set.of());
        for (var record : both(sink)) {
            var table = new MetricsDimension("Table", "Orders");
            var again = new MetricsDimension("Table", "Items");
            var dimensions = new MetricsDimension[] {table, again, table};
            record.addObservation("Hits", 0.75, MetricUnit.RATIO, 8, dimensions);
            dimensions[0] = again;
            record.addCount("Hits", 3);
            record.addObservation("Hits", 0.75, MetricUnit.RATIO);
            record.addObservation("Other", 5, MetricUnit.BYTES, table);

            var first = new Metric.Observation("Hits", 0.75, 8, MetricUnit.RATIO, List.of(table, again, table));
            var second = new Metric.Observation("Hits", 0.75, 1, MetricUnit.RATIO, List.of());
            var other = new Metric.Observation("Other", 5, 1, MetricUnit.BYTES, List.of(table));
            var counted = new Metric.Count("Hits", 3, 1, MetricUnit.ONE);
            assertThatThrownBy(() -> record.addObservation("Hits", 1, MetricUnit.RATIO, 0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> record.find(Metric.Observation.class, "Hits"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("findAll");
            for (int i = 0; i < 2; i++) {
                assertThat(record.metrics()).containsExactly(counted, first, second, other);
                assertThat(visit(record, ALL)).containsExactly(counted, first, second, other);
                assertThat(record.findAll(Metric.Observation.class, "Hits")).containsExactly(first, second);
                assertThat(record.findAll(Metric.Observation.class, "None")).isEmpty();
                assertThat(record.findAll(Metric.Count.class, "Hits")).containsExactly(counted);
                assertThat(record.toString()).contains("Hits=0.75");
                record.close();
                LAYOUT.close(record);
                record.addObservation("Late", 1, MetricUnit.ONE);
            }
        }
    }

    @Test
    void observationsOfAGroupAreTheGroups() {
        var record = MetricsRecord.open(new Sink(Set.of()));
        var child = record.newChild(GROUP);
        child.addObservation("Hits", 1, MetricUnit.RATIO);
        assertThat(record.metrics()).isEmpty();
        assertThat(record.metrics(GROUP)).hasSize(1);
        child.close();
        child.addObservation("Hits", 1, MetricUnit.RATIO);
        assertThat(child.metrics()).hasSize(1);
        record.addProperty(USER, "me");
        assertThat(record.findAll(Metric.Property.class, USER.name()))
                .containsExactly(new Metric.Property(USER.name(), "me"));
        record.close();
    }

    // ---- everything together, against a plain model

    private record Call(double value, int samples) {}

    /** What an entry should hold: its unit and its calls in that unit. */
    private static final class Expected {
        MetricUnit unit;
        final List<Call> calls = new ArrayList<>();
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 32, 33, 64, 65, 300})
    void anyMixOfWritesHoldsWhatAPlainModelDoes(int names) {
        for (int seed = 0; seed < 8; seed++) {
            var random = new Random(seed * 31L + names);
            var sink = new Sink(seed % 2 == 0 ? ALL : Set.of());
            for (var record : both(sink)) {
                var model = new LinkedHashMap<String, Expected>();
                var observations = new ArrayList<Metric>();
                for (int i = 0; i < names * 6; i++) {
                    write(record, random, names, model, observations);
                    if (i % 97 == 0) {
                        check(record, model, observations, seed % 2 == 0);
                    }
                }
                check(record, model, observations, seed % 2 == 0);
                record.close();
                LAYOUT.close(record);
                check(record, model, observations, seed % 2 == 0);
            }
        }
    }

    private static final MetricUnit[] DATA = {MetricUnit.BITS, MetricUnit.BYTES, MetricUnit.KILOBYTES};

    private static void write(
            MetricsRecord record,
            Random random,
            int names,
            Map<String, Expected> model,
            List<Metric> observations
    ) {
        // Values are multiples of 1024 of the largest unit's worth, so that every sum is exact in any order.
        int which = random.nextInt(names);
        int samples = 1 + random.nextInt(3) * random.nextInt(100);
        long value = random.nextInt(64);
        var unit = DATA[random.nextInt(DATA.length)];
        double given = value * switch (unit) {
            case BITS -> 8000;
            case BYTES -> 1000;
            default -> 1;
        };
        // Every third name comes in pairs with one hash.
        String name = (which % 3 == 0 ? (which % 2 == 0 ? "Aa" : "BB") + which / 6 : "Name" + which);
        switch (random.nextInt(5)) {
            case 0 -> {
                record.addCount(name, given, unit, samples);
                expect(model, "C" + name, given, unit, unit, samples);
            }
            case 1 -> {
                var key = CountKey.of(name, MetricUnit.BYTES);
                record.addCount(key, value * 1000, samples);
                expect(model, "C" + name, value * 1000, MetricUnit.BYTES, MetricUnit.BYTES, samples);
            }
            case 2 -> {
                record.addLevel(BLOB.name(), given, unit, samples);
                expect(model, "L" + BLOB.name(), given, unit, unit, samples);
            }
            case 3 -> {
                // In the layout, or not.
                record.addCount(BLOB.name(), given, unit, samples);
                expect(model, "C" + BLOB.name(), given, unit, unit, samples);
            }
            default -> {
                record.addObservation(name, value, MetricUnit.RATIO, samples);
                observations.add(new Metric.Observation(name, value, samples, MetricUnit.RATIO, List.of()));
            }
        }
    }

    private static void expect(
            Map<String, Expected> model,
            String id,
            double value,
            MetricUnit unit,
            MetricUnit first,
            int samples
    ) {
        var entry = model.computeIfAbsent(id, i -> new Expected());
        if (entry.unit == null) {
            entry.unit = first;
        }
        entry.calls.add(new Call(unit.convert(value, entry.unit), samples));
    }

    private static void check(
            MetricsRecord record,
            Map<String, Expected> model,
            List<Metric> observations,
            boolean calls
    ) {
        var wholes = new ArrayList<Metric>();
        var each = new ArrayList<Metric>();
        model.forEach((id, entry) -> {
            boolean count = id.charAt(0) == 'C';
            String name = id.substring(1);
            double sum = 0;
            int samples = 0;
            var ones = new ArrayList<Metric>();
            for (var call : entry.calls) {
                sum += call.value;
                samples += call.samples;
                ones.add(metric(count, name, call.value, call.samples, entry.unit));
            }
            var whole = metric(count, name, sum, samples, entry.unit);
            wholes.add(whole);
            each.addAll(calls ? ones : List.of(whole));
            Class<? extends Metric> kind = count ? Metric.Count.class : Metric.Level.class;
            assertThat(record.find(kind, name)).isEqualTo(whole);
            assertThat((List<?>) record.findAll(kind, name)).isEqualTo(calls ? ones : List.of(whole));
        });
        wholes.addAll(observations);
        each.addAll(observations);
        assertThat(record.metrics()).containsExactlyInAnyOrderElementsOf(wholes);
        assertThat(visit(record, Set.of())).isEqualTo(record.metrics());
        assertThat(visit(record, ALL)).containsExactlyInAnyOrderElementsOf(each);
    }

    private static Metric metric(boolean count, String name, double sum, int samples, MetricUnit unit) {
        return count ? new Metric.Count(name, sum, samples, unit) : new Metric.Level(name, sum, samples, unit);
    }

    @Test
    void namesAreFoundOnBothSidesOfEveryLimitOfTheIndex() {
        var record = MetricsRecord.open(new Sink(Set.of()));
        int n = NameIndex.MAX_ENTRIES + 50;
        for (int i = 0; i < n; i++) {
            record.addCount("N" + i, 1);
            record.addLevel("N" + i, 2);
            if (i > 16_380 && i < 16_390 || i == n / 3) {
                for (int j = 0; j <= i; j += 97) {
                    assertThat(record.count("N" + j)).isEqualTo(1);
                }
            }
            if (i > 17_000) {
                // Beyond the index each name is searched for: enough have been.
                break;
            }
        }
        assertThat(record.count("N0")).isEqualTo(1);
        assertThat(record.count("N17001")).isEqualTo(1);
        assertThat(record.find(Metric.Level.class, "N17001").sum()).isEqualTo(2);
        assertThat(record.count("N17002")).isZero();
        assertThat(record.metrics()).hasSize(34_004);
        record.close();
    }

    @Test
    void whatEarlierRecordsHeldChangesNothingInALaterOne() {
        // All begin with one name, so each record starts with the size that others taught.
        var random = new Random(7);
        int[] sizes = {1, 8, 9, 31, 32, 33, 47, 64, 65, 150, 256, 257, 700};
        for (int round = 0; round < 60; round++) {
            for (int size : sizes) {
                // As if many such records had been closed.
                UnitRecord.SIZES.learn(LearnedSizesTest.entry("LearnedFirst"),
                        sizes[random.nextInt(sizes.length)],
                        LearnedSizesTest.CHOSEN);
                var record = MetricsRecord.open(new Sink(Set.of()));
                var expected = new ArrayList<Metric>();
                record.addCount("LearnedFirst", 1);
                expected.add(new Metric.Count("LearnedFirst", 1, 1, MetricUnit.ONE));
                for (int i = 1; i < size; i++) {
                    if (i % 5 == 0) {
                        record.addProperty("P" + i, i);
                        expected.add(new Metric.Property("P" + i, String.valueOf(i)));
                    } else {
                        record.addLevel("L" + i, i);
                        expected.add(new Metric.Level("L" + i, i, 1, MetricUnit.ONE));
                    }
                }
                assertThat(record.metrics()).isEqualTo(expected);
                record.close();
                assertThat(record.metrics()).isEqualTo(expected);
                assertThat(visit(record, Set.of())).isEqualTo(expected);
                assertThat(record.property("P" + size)).isNull();
            }
        }
    }

    @Test
    void anEntryKeepsItsPlaceWhenAKeyTakesOverItsName() {
        var record = MetricsRecord.open(new Sink(ALL));
        for (int i = 0; i < 100; i++) {
            record.addTimeNanos("DetailTest.T" + i, i);
        }
        for (int i = 0; i < 100; i++) {
            var key = TimeKey.of("DetailTest.T" + i);
            assertThat(record.timeNanos(key)).isEqualTo(i);
            record.addTimeNanos(key, 1);
            record.addTimeNanos(key, 1);
            assertThat(record.timeNanos(key.name())).isEqualTo(i + 2);
            assertThat(record.findAll(Metric.Time.class, key.name())).hasSize(3);
        }
        assertThat(record.metrics()).hasSize(100);
        record.close();
    }
}
