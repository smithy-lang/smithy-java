/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

/**
 * The unit of a value. A sink maps these to the units of the system it writes to.
 *
 * <p>Units of the same family are compatible: a value in one is converted to another where that is needed
 * ({@link #convert}). The families are plain numbers ({@code ONE}, {@code PERCENT}), amounts of data, durations, and
 * {@code RATIO} by itself. A kilobyte is 1000 bytes.
 */
public enum MetricUnit {
    // The position of a constant is part of what a record stores for each entry; there is room for 64.
    /** A plain number: occurrences, items. */
    ONE(Family.NUMBER, 100),
    PERCENT(Family.NUMBER, 1),
    BYTES(Family.DATA, 8),
    KILOBYTES(Family.DATA, 8_000L),
    MEGABYTES(Family.DATA, 8_000_000L),
    GIGABYTES(Family.DATA, 8_000_000_000L),
    NANOSECONDS(Family.DURATION, 1),
    MICROSECONDS(Family.DURATION, 1_000L),
    MILLISECONDS(Family.DURATION, 1_000_000L),
    SECONDS(Family.DURATION, 1_000_000_000L),
    TERABYTES(Family.DATA, 8_000_000_000_000L),
    BITS(Family.DATA, 1),
    /**
     * A part of a whole, such as a hit rate. Ratios cannot be added up, so only
     * {@link MetricsRecord#addObservation} takes one: a count or a level in this unit is refused.
     */
    RATIO(Family.RATIO, 1);

    private enum Family {
        NUMBER,
        DATA,
        DURATION,
        RATIO
    }

    private final Family family;
    /** How many of the smallest unit of the family this is. The larger of two is a multiple of the smaller. */
    private final long scale;

    MetricUnit(Family family, long scale) {
        this.family = family;
        this.scale = scale;
    }

    /** Whether a value in this unit can be converted to {@code other}. */
    public boolean isCompatibleWith(MetricUnit other) {
        return family == other.family;
    }

    /**
     * A value in this unit as one in another.
     *
     * @throws IllegalArgumentException if the units are not compatible
     */
    public double convert(double value, MetricUnit to) {
        if (this == to) {
            return value;
        }
        if (family != to.family) {
            throw new IllegalArgumentException("Cannot convert " + this + " to " + to);
        }
        // Always by the whole number between the two: a factor below one, such as 0.001, is not exact in a double.
        if (scale > to.scale) {
            long times = scale / to.scale;
            return value * times;
        }
        long parts = to.scale / scale;
        return value / parts;
    }

    /** Whether this is a unit of time. */
    boolean isDuration() {
        return family == Family.DURATION;
    }

    /**
     * A duration in this unit in nanoseconds, rounded to the nearest.
     *
     * @throws IllegalArgumentException if this is not a unit of time or the value is not a number
     * @throws ArithmeticException if the nanoseconds do not fit a long
     */
    long toNanos(double value) {
        if (!isDuration()) {
            throw new IllegalArgumentException("Not a unit of time: " + this);
        }
        if (Double.isNaN(value)) {
            throw new IllegalArgumentException("A time must be a number");
        }
        double nanos = value * scale;
        if (nanos < -0x1p63 || nanos >= 0x1p63) {
            throw new ArithmeticException("Does not fit in nanoseconds: " + value + " " + this);
        }
        return Math.round(nanos);
    }
}
