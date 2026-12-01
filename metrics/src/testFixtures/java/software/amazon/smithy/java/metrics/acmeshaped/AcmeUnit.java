/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.acmeshaped;

/**
 * Stands for {@code javax.measure.unit.Unit}: a symbol, and for a unit of time how many nanoseconds it is.
 */
public final class AcmeUnit {
    public static final AcmeUnit ONE = new AcmeUnit("", 0);
    public static final AcmeUnit PERCENT = new AcmeUnit("%", 0);
    public static final AcmeUnit BYTE = new AcmeUnit("B", 0);
    public static final AcmeUnit KILOBYTE = new AcmeUnit("kB", 0);
    public static final AcmeUnit MEGABYTE = new AcmeUnit("MB", 0);
    public static final AcmeUnit GIGABYTE = new AcmeUnit("GB", 0);
    public static final AcmeUnit NANOSECOND = new AcmeUnit("ns", 1);
    public static final AcmeUnit MICROSECOND = new AcmeUnit("us", 1e3);
    public static final AcmeUnit MILLISECOND = new AcmeUnit("ms", 1e6);
    public static final AcmeUnit SECOND = new AcmeUnit("s", 1e9);
    /** A unit of time that the metrics API of this repository does not have. */
    public static final AcmeUnit MINUTE = new AcmeUnit("min", 60e9);
    /** A unit that has no counterpart at all. */
    public static final AcmeUnit VOLT = new AcmeUnit("V", 0);

    private final String symbol;
    private final double nanos;

    private AcmeUnit(String symbol, double nanos) {
        this.symbol = symbol;
        this.nanos = nanos;
    }

    public String symbol() {
        return symbol;
    }

    /** How many nanoseconds one of this unit is, or 0 if it is not a unit of time. */
    public double nanos() {
        return nanos;
    }

    @Override
    public String toString() {
        return symbol;
    }
}
