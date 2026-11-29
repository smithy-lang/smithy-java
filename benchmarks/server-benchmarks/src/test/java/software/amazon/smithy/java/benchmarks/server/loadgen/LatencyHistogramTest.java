/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Random;
import org.assertj.core.data.Offset;
import org.assertj.core.data.Percentage;
import org.junit.jupiter.api.Test;

class LatencyHistogramTest {

    @Test
    void emptyHistogramReportsZeros() {
        var histogram = new LatencyHistogram();

        assertThat(histogram.count()).isZero();
        assertThat(histogram.mean()).isZero();
        assertThat(histogram.max()).isZero();
        assertThat(histogram.valueAtPercentile(99)).isZero();
    }

    @Test
    void smallValuesAreExact() {
        var histogram = new LatencyHistogram();
        for (int value = 0; value < 256; value++) {
            histogram.record(value);
        }

        assertThat(histogram.count()).isEqualTo(256);
        assertThat(histogram.valueAtPercentile(50)).isEqualTo(127);
        assertThat(histogram.valueAtPercentile(100)).isEqualTo(255);
        assertThat(histogram.max()).isEqualTo(255);
        assertThat(histogram.mean()).isEqualTo(127.5);
    }

    @Test
    void everyValueIsRepresentedWithinOnePercent() {
        // Every bucket boundary region from 1 to 2^43, and values around each power of two.
        var random = new Random(42);
        for (int n = 0; n < 200_000; n++) {
            long value = (long) Math.pow(2, random.nextDouble() * 43);
            assertWithinOnePercent(value);
        }
        for (int exponent = 0; exponent <= 42; exponent++) {
            long power = 1L << exponent;
            for (long value : new long[] {power - 1, power, power + 1, power + power / 2, 2 * power - 1}) {
                assertWithinOnePercent(Math.max(0, value));
            }
        }
    }

    private static void assertWithinOnePercent(long value) {
        long representative = LatencyHistogram.representative(LatencyHistogram.index(value));
        assertThat(Math.abs(representative - value)).as("value %d is represented by %d", value, representative)
                .isLessThanOrEqualTo(Math.max(0, (long) Math.ceil(value * 0.01)));
    }

    @Test
    void percentilesOfAKnownDistributionAreWithinOnePercent() {
        var histogram = new LatencyHistogram();
        var random = new Random(7);
        long[] values = new long[100_000];
        for (int i = 0; i < values.length; i++) {
            // Log-normal-like latencies in nanoseconds: tens of microseconds with a long tail.
            values[i] = (long) (20_000 * Math.exp(random.nextGaussian() * 1.2));
            histogram.record(values[i]);
        }
        Arrays.sort(values);

        for (double percentile : new double[] {50, 90, 99, 99.9}) {
            long exact = values[(int) Math.ceil(percentile / 100 * values.length) - 1];
            assertThat((double) histogram.valueAtPercentile(percentile)).as("p%s", percentile)
                    .isCloseTo(exact, Percentage.withPercentage(1));
        }
        assertThat(histogram.max()).isEqualTo(values[values.length - 1]);
        assertThat(histogram.mean()).isCloseTo(Arrays.stream(values).average().orElseThrow(),
                Offset.offset(0.001));
        assertThat(histogram.valueAtPercentile(100)).isEqualTo(histogram.max());
    }

    @Test
    void aPercentileNeverExceedsTheMaximum() {
        var histogram = new LatencyHistogram();
        histogram.record(1_000_003);

        assertThat(histogram.valueAtPercentile(50)).isEqualTo(1_000_003);
        assertThat(histogram.valueAtPercentile(99.9)).isEqualTo(1_000_003);
    }

    @Test
    void negativeAndHugeValuesAreClamped() {
        var histogram = new LatencyHistogram();
        histogram.record(-5);
        histogram.record(Long.MAX_VALUE / 2);

        assertThat(histogram.count()).isEqualTo(2);
        assertThat(histogram.valueAtPercentile(1)).isZero();
        assertThat(histogram.valueAtPercentile(100)).isEqualTo(Long.MAX_VALUE / 2);
        assertThat(LatencyHistogram.index(Long.MAX_VALUE)).isEqualTo(LatencyHistogram.BUCKETS - 1);
    }

    @Test
    void mergingAddsCountsAndKeepsTheLargerMaximum() {
        var first = new LatencyHistogram();
        var second = new LatencyHistogram();
        for (int i = 0; i < 900; i++) {
            first.record(1_000);
        }
        for (int i = 0; i < 100; i++) {
            second.record(50_000);
        }

        first.add(second);

        assertThat(first.count()).isEqualTo(1_000);
        assertThat(first.max()).isEqualTo(50_000);
        assertThat(first.valueAtPercentile(90)).isCloseTo(1_000L, Percentage.withPercentage(1));
        assertThat(first.valueAtPercentile(91)).isCloseTo(50_000L, Percentage.withPercentage(1));
        assertThat(first.mean()).isEqualTo(5_900.0);
        first.reset();
        assertThat(first.count()).isZero();
        assertThat(first.valueAtPercentile(50)).isZero();
    }

    @Test
    void survivesTheControlChannelEncoding() throws IOException {
        var histogram = new LatencyHistogram();
        var random = new Random(3);
        for (int i = 0; i < 10_000; i++) {
            histogram.record(random.nextInt(5_000_000));
        }
        var bytes = new ByteArrayOutputStream();
        histogram.writeTo(new DataOutputStream(bytes));

        var copy = LatencyHistogram.readFrom(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));

        assertThat(copy.count()).isEqualTo(histogram.count());
        assertThat(copy.max()).isEqualTo(histogram.max());
        assertThat(copy.mean()).isEqualTo(histogram.mean());
        for (double percentile : new double[] {1, 50, 90, 99, 99.9, 100}) {
            assertThat(copy.valueAtPercentile(percentile)).isEqualTo(histogram.valueAtPercentile(percentile));
        }
    }

    @Test
    void rejectsACorruptEncoding() throws IOException {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeLong(1);
        out.writeLong(1);
        out.writeLong(1);
        out.writeInt(1);
        out.writeInt(LatencyHistogram.BUCKETS);
        out.writeLong(1);

        assertThatThrownBy(
                () -> LatencyHistogram.readFrom(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("out of range");
    }
}
