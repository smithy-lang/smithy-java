/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class LearnedSizesTest {
    /** A chance that raises a guess, and one that does not. */
    static final long CHOSEN = 0;
    private static final long NOT_CHOSEN = 1;
    private static final long A = entry("Sizes.A");

    private final LearnedSizes sizes = new LearnedSizes();

    static long entry(String name) {
        return UnitRecord.key(name.hashCode(), MetricKey.COUNT);
    }

    private int learned(int size) {
        sizes.learn(A, size, CHOSEN);
        return sizes.of(A);
    }

    @Test
    void aGuessIsRaisedToWhatWasNeededAndLoweredWhenLessThanHalfWas() {
        assertThat(sizes.of(A)).isEqualTo(8);
        assertThat(learned(1)).isEqualTo(8);
        assertThat(learned(9)).isEqualTo(16);
        // Exactly what a record that grew by itself has room for: learned all the same.
        assertThat(learned(32)).isEqualTo(32);
        assertThat(learned(45)).isEqualTo(48);
        assertThat(learned(24)).isEqualTo(48);
        assertThat(learned(23)).isEqualTo(24);
        assertThat(learned(1)).isEqualTo(8);
    }

    @Test
    void aGuessHasALimit() {
        assertThat(learned(100_000)).isEqualTo(LearnedSizes.MAX);
        assertThat(learned(LearnedSizes.MAX)).isEqualTo(LearnedSizes.MAX);
        assertThat(learned(1)).isEqualTo(LearnedSizes.DEFAULT);
    }

    @Test
    void aRecordGrowsInFewStepsFromAnyGuess() {
        int[][] steps = {{8, 32}, {16, 64}, {24, 64}, {32, 64}, {40, 64}, {64, 128}, {72, 128}, {248, 256}, {256, 512}};
        for (int[] step : steps) {
            assertThat(LearnedSizes.after(step[0])).isEqualTo(step[1]);
        }
    }

    @Test
    void fewRecordsRaiseAGuessAndAnyLowersIt() {
        long now = System.nanoTime();
        int raised = 0;
        for (int i = 0; i < 32_000; i++) {
            sizes.learn(A, 45, now + i * 1000L);
            if (sizes.of(A) == 48) {
                raised++;
            }
            sizes.learn(A, 5, NOT_CHOSEN);
            assertThat(sizes.of(A)).isEqualTo(8);
        }
        assertThat(raised).isBetween(500, 2000);
    }

    @Test
    void recordsAndGroupsTeachTheNextOnes() {
        long own = entry("Sizes.Record");
        long group = entry("Sizes.Group");
        UnitRecord.SIZES.learn(own, 1, NOT_CHOSEN);
        UnitRecord.SIZES.learn(group, 1, NOT_CHOSEN);
        for (int i = 0; i < 100_000 && !(UnitRecord.SIZES.of(own) == 40 && UnitRecord.SIZES.of(group) == 24); i++) {
            deliver(40, 20);
        }
        assertThat(UnitRecord.SIZES.of(own)).isEqualTo(40);
        assertThat(UnitRecord.SIZES.of(group)).isEqualTo(24);
        deliver(3, 2);
        assertThat(UnitRecord.SIZES.of(own)).isEqualTo(8);
        assertThat(UnitRecord.SIZES.of(group)).isEqualTo(8);
    }

    private static void deliver(int own, int group) {
        var record = MetricsRecord.open(r -> {});
        var child = record.newChild(MetricsGroup.of("Sizes"));
        for (int i = 0; i < own; i++) {
            record.addCount(i == 0 ? "Sizes.Record" : "R" + i, 1);
        }
        for (int i = 0; i < group; i++) {
            child.addCount(i == 0 ? "Sizes.Group" : "G" + i, 1);
        }
        child.close();
        record.close();
    }

    @Test
    void anIndexMadeWithTheFirstEntryFindsItBeforeAndAfterItGrows() {
        String first = "Sizes.Indexed";
        var key = CountKey.of(first);
        UnitRecord.SIZES.learn(entry(first), 1, NOT_CHOSEN);
        UnitRecord.SIZES.learn(entry(first), 48, CHOSEN);
        assertThat(UnitRecord.SIZES.of(entry(first))).isEqualTo(48);
        var record = MetricsRecord.open(r -> {});
        record.addCount(first, 1);
        record.addCount(new String(first.toCharArray()), 1);
        assertThat(record.count(key)).isEqualTo(2);
        record.addCount(key, 1);
        for (int i = 1; i < 120; i++) {
            record.addCount("I" + i, i);
            // On both sides of the growth, by an equal string.
            record.addCount(new String(first.toCharArray()), 1);
            record.addCount("I" + i, i);
            assertThat(record.count(first)).isEqualTo(3 + i);
            assertThat(record.count("I" + i)).isEqualTo(2 * i);
        }
        record.close();
        assertThat(record.metrics()).hasSize(120);
        assertThat(record.metrics().get(0)).isEqualTo(new Metric.Count(first, 122, 122, MetricUnit.ONE));
        assertThat(record.count(key)).isEqualTo(122);
        assertThat(record.count("I119")).isEqualTo(238);
    }

    @Test
    void anIndexTakesAsManyEntriesAsFitAChar() {
        int most = NameIndex.MAX_ENTRIES;
        var cells = new long[most];
        for (int i = 0; i < most; i++) {
            cells[i] = entry("Many" + i);
        }
        assertThat(NameIndex.of(cells, 0, most + 1)).isNull();
        char[] index = NameIndex.of(cells, most, most);
        assertThat(NameIndex.fits(index, most)).isTrue();
        assertThat(NameIndex.fits(index, most + 1)).isFalse();
        for (int position : new int[] {0, 1, most / 2, most - 1}) {
            int cell = NameIndex.cell(index, cells[position]);
            while (index[cell] != 0 && index[cell] != position + 1) {
                cell = NameIndex.next(index, cell);
            }
            assertThat((int) index[cell]).isEqualTo(position + 1);
        }
    }
}
