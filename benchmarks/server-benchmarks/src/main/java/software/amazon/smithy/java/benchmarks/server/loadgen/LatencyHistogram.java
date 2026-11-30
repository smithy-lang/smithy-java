/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;

/**
 * A histogram of non-negative durations with a relative error below 1%, for latency percentiles.
 *
 * <p>Values below 256 are counted exactly. Above that, every power of two is split into 128 equal buckets, so a
 * bucket is at most 1/128 of its lower bound wide and its midpoint is within 0.4% of every value in it. Recording
 * is an array increment: no allocation and no locking. An instance is not thread-safe; give each thread its own
 * and {@link #add merge} them afterwards. Uses only the JDK.
 */
public final class LatencyHistogram {

    private static final int SUB_BITS = 7;
    private static final int SUB_BUCKETS = 1 << SUB_BITS;
    /** Values below this are their own bucket. */
    private static final int EXACT = SUB_BUCKETS * 2;
    /** Values of 2^(MAX_EXPONENT + 1) and above share the last bucket. In nanoseconds that is over two hours. */
    private static final int MAX_EXPONENT = 42;
    static final int BUCKETS = EXACT + (MAX_EXPONENT - SUB_BITS) * SUB_BUCKETS;

    private static final long[] ZEROS = new long[BUCKETS];

    private final long[] counts = new long[BUCKETS];
    private long count;
    private long sum;
    private long max;

    /** Counts one value. Negative values count as zero. */
    public void record(long value) {
        long v = value < 0 ? 0 : value;
        counts[index(v)]++;
        count++;
        sum += v;
        if (v > max) {
            max = v;
        }
    }

    /**
     * Counts one value {@code weight} times. With a duration as its own weight, a percentile says what share of
     * time, not of events, was spent in durations up to that value.
     */
    public void record(long value, long weight) {
        long v = value < 0 ? 0 : value;
        counts[index(v)] += weight;
        count += weight;
        sum += v * weight;
        if (v > max) {
            max = v;
        }
    }

    /** Adds every value counted by another histogram. */
    public void add(LatencyHistogram other) {
        for (int i = 0; i < BUCKETS; i++) {
            counts[i] += other.counts[i];
        }
        count += other.count;
        sum += other.sum;
        max = Math.max(max, other.max);
    }

    /**
     * Clears the histogram. A copy, not a fill: {@code Arrays.fill} is a Java loop until it has been compiled, and
     * the load generator's threads all reset their histograms at the same moment, when a window is marked. If
     * that loop is still cold then, every thread runs it at once, each iteration updating the same profiling
     * counters; on m7i.metal-24xl that took 7 to 40 ms and stopped all of them for as long. An array copy is the
     * same fast code whether or not anything around it has been compiled.
     */
    public void reset() {
        System.arraycopy(ZEROS, 0, counts, 0, BUCKETS);
        count = 0;
        sum = 0;
        max = 0;
    }

    public long count() {
        return count;
    }

    /** The largest value recorded, exactly. */
    public long max() {
        return max;
    }

    /** The mean of the recorded values, exactly, or 0 if there are none. */
    public double mean() {
        return count == 0 ? 0 : (double) sum / count;
    }

    /**
     * The value below which the given percentage of recorded values lie, within 1%.
     *
     * @param percentile between 0 and 100
     * @return 0 if nothing was recorded
     */
    public long valueAtPercentile(double percentile) {
        if (count == 0) {
            return 0;
        }
        long rank = Math.max(1, (long) Math.ceil(percentile / 100.0 * count));
        if (rank >= count) {
            // The largest value is known exactly.
            return max;
        }
        long seen = 0;
        for (int i = 0; i < BUCKETS; i++) {
            seen += counts[i];
            if (seen >= rank) {
                // The last bucket has no upper bound, and no bucket can hold more than the maximum.
                return i == BUCKETS - 1 ? max : Math.min(representative(i), max);
            }
        }
        return max;
    }

    /** Writes the non-empty buckets. Read back with {@link #readFrom}. */
    public void writeTo(DataOutput out) throws IOException {
        out.writeLong(count);
        out.writeLong(sum);
        out.writeLong(max);
        int used = 0;
        for (long c : counts) {
            used += c != 0 ? 1 : 0;
        }
        out.writeInt(used);
        for (int i = 0; i < BUCKETS; i++) {
            if (counts[i] != 0) {
                out.writeInt(i);
                out.writeLong(counts[i]);
            }
        }
    }

    public static LatencyHistogram readFrom(DataInput in) throws IOException {
        var histogram = new LatencyHistogram();
        histogram.count = in.readLong();
        histogram.sum = in.readLong();
        histogram.max = in.readLong();
        int used = in.readInt();
        if (used < 0 || used > BUCKETS) {
            throw new IOException("Histogram bucket count " + used + " is out of range");
        }
        for (int n = 0; n < used; n++) {
            int index = in.readInt();
            if (index < 0 || index >= BUCKETS) {
                throw new IOException("Histogram bucket index " + index + " is out of range");
            }
            histogram.counts[index] = in.readLong();
        }
        return histogram;
    }

    static int index(long value) {
        if (value < EXACT) {
            return (int) value;
        }
        int exponent = 63 - Long.numberOfLeadingZeros(value);
        if (exponent > MAX_EXPONENT) {
            return BUCKETS - 1;
        }
        // The top SUB_BITS + 1 bits of the value: a leading one and the sub-bucket.
        int subBucket = (int) (value >>> (exponent - SUB_BITS)) - SUB_BUCKETS;
        return EXACT + (exponent - SUB_BITS - 1) * SUB_BUCKETS + subBucket;
    }

    /** The midpoint of a bucket. */
    static long representative(int index) {
        if (index < EXACT) {
            return index;
        }
        int group = (index - EXACT) / SUB_BUCKETS;
        int subBucket = (index - EXACT) % SUB_BUCKETS;
        int shift = group + 1;
        long lower = (long) (SUB_BUCKETS + subBucket) << shift;
        return lower + (1L << shift) / 2;
    }
}
