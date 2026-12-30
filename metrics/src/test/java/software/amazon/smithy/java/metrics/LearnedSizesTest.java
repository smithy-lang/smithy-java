/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class LearnedSizesTest {
    /** A chance that changes the guess, and one that does not. */
    private static final long CHOSEN = 0;
    private static final long NOT_CHOSEN = 1;

    private static long entry(String name) {
        return UnitRecord.key(name.hashCode(), MetricKey.COUNT);
    }

    private static int learned(String name, int size) {
        LearnedSizes.learn(entry(name), size, CHOSEN);
        return LearnedSizes.of(entry(name));
    }

    @Test
    void aGuessIsRaisedToWhatWasNeededAndLoweredWhenLessThanHalfWas() {
        assertThat(learned("Sizes.A", 5)).isEqualTo(8);
        assertThat(learned("Sizes.A", 9)).isEqualTo(16);
        // Exactly what a record that grew by itself has room for: learned all the same.
        assertThat(learned("Sizes.A", 32)).isEqualTo(32);
        assertThat(learned("Sizes.A", 45)).isEqualTo(48);
        assertThat(learned("Sizes.A", 24)).isEqualTo(48);
        assertThat(learned("Sizes.A", 23)).isEqualTo(24);
        assertThat(learned("Sizes.A", 1)).isEqualTo(8);
    }

    @Test
    void aGuessHasALimit() {
        assertThat(learned("Sizes.B", 100_000)).isEqualTo(LearnedSizes.MAX);
        assertThat(learned("Sizes.B", LearnedSizes.MAX)).isEqualTo(LearnedSizes.MAX);
        assertThat(learned("Sizes.B", 1)).isEqualTo(LearnedSizes.DEFAULT);
    }

    @Test
    void mostRecordsWriteNothing() {
        assertThat(learned("Sizes.C", 16)).isEqualTo(16);
        LearnedSizes.learn(entry("Sizes.C"), 45, NOT_CHOSEN);
        assertThat(LearnedSizes.of(entry("Sizes.C"))).isEqualTo(16);
        long now = System.nanoTime();
        int chosen = 0;
        for (int i = 0; i < 64_000; i++) {
            LearnedSizes.learn(entry("Sizes.C"), 16, CHOSEN);
            LearnedSizes.learn(entry("Sizes.C"), 45, now + i * 1000L);
            if (LearnedSizes.of(entry("Sizes.C")) == 48) {
                chosen++;
                LearnedSizes.learn(entry("Sizes.C"), 16, CHOSEN);
                LearnedSizes.learn(entry("Sizes.C"), 1, CHOSEN);
                LearnedSizes.learn(entry("Sizes.C"), 16, CHOSEN);
            }
        }
        assertThat(chosen).isBetween(500, 2000);
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void recordsAndGroupsTeachTheNextOnes() {
        while (LearnedSizes.of(entry("Sizes.Record")) != 40 || LearnedSizes.of(entry("Sizes.Group")) != 24) {
            var record = MetricsRecord.open(r -> {});
            var child = record.newChild(MetricsGroup.of("Sizes"));
            for (int i = 0; i < 40; i++) {
                record.addCount(i == 0 ? "Sizes.Record" : "R" + i, 1);
                if (i < 20) {
                    child.addCount(i == 0 ? "Sizes.Group" : "G" + i, 1);
                }
            }
            child.close();
            record.close();
        }
    }
}
