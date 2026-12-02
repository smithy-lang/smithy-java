/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Random;
import org.junit.jupiter.api.Test;

class BodyGrowthTest {

    private static final int MAX = BodyGrowth.MAX_BUFFERED;
    private static final int FIRST = 64 * 1024;

    /** What the rule promises for one step. */
    private static void assertStep(int filled, long declared) {
        int next = BodyGrowth.next(filled, declared);
        String at = "filled=" + filled + " declared=" + declared + " next=" + next;
        assertThat(next).as(at).isGreaterThan(filled);
        assertThat((long) next).as(at).isLessThanOrEqualTo(declared);
        // Never five times what has arrived.
        assertThat((long) next).as(at).isLessThan(5L * filled);
        if (next != declared) {
            // A step that is not the last leaves a real remainder: no final copy for a few bytes.
            assertThat(declared - next).as(at).isGreaterThanOrEqualTo(next / 4);
            assertThat((long) next).as(at).isEqualTo(4L * filled);
        }
    }

    @Test
    void aStepIsMoreThanWhatArrivedLessThanFiveTimesItAndNeverJustShort() {
        int[] filled = {
                1,
                2,
                3,
                4,
                5,
                1000,
                FIRST - 1,
                FIRST,
                FIRST + 1,
                100_000,
                1 << 20,
                (1 << 20) + 12,
                1 << 29,
                (1 << 29) + 1,
                MAX / 5,
                MAX / 4,
                MAX / 4 + 1,
                MAX / 2,
                MAX - 2,
                MAX - 1};
        for (int f : filled) {
            long[] declared = {
                    f + 1L,
                    f + 2L,
                    2L * f,
                    4L * f - 1,
                    4L * f,
                    4L * f + 1,
                    5L * f - 1,
                    5L * f,
                    5L * f + 1,
                    8L * f,
                    16L * f,
                    100L * f,
                    MAX - 1,
                    MAX};
            for (long d : declared) {
                if (d > f && d <= MAX) {
                    assertStep(f, d);
                }
            }
        }
        var random = new Random(42);
        for (int i = 0; i < 200_000; i++) {
            int f = 1 + random.nextInt(MAX - 1);
            long d = f + 1 + (long) (random.nextDouble() * (MAX - f - 1));
            assertStep(f, d);
        }
    }

    @Test
    void aBodyGrownFromTheFirstArrayIsCopiedLittleMoreThanOnceAtTheWorst() {
        var random = new Random(7);
        long[] lengths = {
                FIRST + 1,
                4 * FIRST,
                4 * FIRST + 1,
                5 * FIRST - 1,
                5 * FIRST,
                300 * 1024,
                1_048_576,
                1_048_588,
                8 * 1024 * 1024,
                MAX};
        for (int i = 0; i < 100_000 + lengths.length; i++) {
            long declared =
                    i < lengths.length ? lengths[i] : FIRST + 1 + (long) (random.nextDouble() * (MAX - FIRST - 1));
            int capacity = FIRST;
            long allocated = capacity;
            long copied = 0;
            int steps = 0;
            while (capacity < declared) {
                // The array is full when it is regrown.
                copied += capacity;
                capacity = BodyGrowth.next(capacity, declared);
                allocated += capacity;
                steps++;
            }
            String at = "declared=" + declared;
            assertThat((long) capacity).as(at).isEqualTo(declared);
            // The array before the last is at most four fifths of the length, and each one before it a quarter
            // of the next: 16/15 of the length in all, where doubling copies up to twice the length.
            assertThat(copied).as(at).isLessThanOrEqualTo(declared + declared / 15 + FIRST);
            assertThat(allocated).as(at).isLessThanOrEqualTo(2 * declared + declared / 15 + FIRST);
            // 64 KB to 2 GB in eight steps at the most.
            assertThat(steps).as(at).isLessThanOrEqualTo(8);
        }
    }

    @Test
    void theBodyThatUsedToFallTwelveBytesShortIsGrownInTwoSteps() {
        // 64 KB, 256 KB, then the length: doubling went through four more arrays and then copied once more.
        assertThat(BodyGrowth.next(FIRST, 1_048_588)).isEqualTo(4 * FIRST);
        assertThat(BodyGrowth.next(4 * FIRST, 1_048_588)).isEqualTo(1_048_588);
    }

    @Test
    void aLengthJustOverFiveTimesAStepIsTheWorstCase() {
        // 64 KB, 256 KB, then 320 KB: the whole body is copied once while it grows.
        assertThat(BodyGrowth.next(FIRST, 5 * FIRST)).isEqualTo(4 * FIRST);
        assertThat(BodyGrowth.next(4 * FIRST, 5 * FIRST)).isEqualTo(5 * FIRST);
        // One byte less goes straight to the length.
        assertThat(BodyGrowth.next(FIRST, 5 * FIRST - 1)).isEqualTo(5 * FIRST - 1);
    }

    @Test
    void theLimitIsTheConfiguredMaximumOrWhatAnArrayHolds() {
        assertThat(BodyGrowth.limit(100)).isEqualTo(100);
        assertThat(BodyGrowth.limit(MAX)).isEqualTo(MAX);
        assertThat(BodyGrowth.limit(Integer.MAX_VALUE)).isEqualTo(MAX);
        assertThat(BodyGrowth.limit(1L << 32)).isEqualTo(MAX);
        assertThat(BodyGrowth.limit(Long.MAX_VALUE)).isEqualTo(MAX);
        assertThat(BodyGrowth.limit(0)).isZero();
        assertThat(BodyGrowth.limit(-1)).isZero();
    }

    @Test
    void aBodyWithoutALengthDoublesUpToTheCapAndNeverOverflows() {
        assertThat(BodyGrowth.grow(1024, 1025, MAX)).isEqualTo(2048);
        assertThat(BodyGrowth.grow(1024, 5000, MAX)).isEqualTo(5000);
        assertThat(BodyGrowth.grow(1024, 1025, 1500)).isEqualTo(1500);
        // Twice a gigabyte does not fit an int.
        assertThat(BodyGrowth.grow(1 << 30, (1 << 30) + 1L, MAX)).isEqualTo(MAX);
        assertThat(BodyGrowth.grow(MAX - 1, MAX, MAX)).isEqualTo(MAX);
        // One byte past a limit, as the chunked reader asks for.
        assertThat(BodyGrowth.grow(8, 9, 11)).isEqualTo(11);
        assertThat(BodyGrowth.grow(1, 2, 1L + 1)).isEqualTo(2);
    }
}
