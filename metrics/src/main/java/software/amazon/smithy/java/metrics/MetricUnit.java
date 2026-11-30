/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

/**
 * The unit of a count or a level. A sink maps these to the units of the system it writes to.
 *
 * <p>Times recorded with {@code addTime} have no unit to choose; the time units here are for counts and levels that
 * happen to be durations.
 */
public enum MetricUnit {
    /** A plain number: occurrences, items, a ratio. */
    ONE,
    PERCENT,
    BYTES,
    KILOBYTES,
    MEGABYTES,
    GIGABYTES,
    NANOSECONDS,
    MICROSECONDS,
    MILLISECONDS,
    SECONDS
}
