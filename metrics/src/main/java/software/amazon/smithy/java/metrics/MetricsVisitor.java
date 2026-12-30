/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.util.List;
import java.util.Set;

/**
 * Visits the entries of a {@link MetricsRecord}, with no object made per entry. Override the kinds of interest.
 * See {@link MetricsRecord#forEach} for what a walk costs.
 */
public interface MetricsVisitor {

    /**
     * The kinds to visit call by call: {@link #count}, {@link #time} or {@link #level} is then called once for
     * each call that added to an entry, in the order they were made, with the value and the samples of that call. A kind that
     * is not named here, or whose calls the record did not keep ({@link MetricsRecord#keepsCalls}), is visited once for each entry, with the
     * sum. Asked once for each walk, and only if the record keeps calls.
     */
    default Set<MetricKind> wantsCalls() {
        return Set.of();
    }

    /**
     * @param sum the sum of every value added under this name
     * @param samples how many values were added
     * @param unit the unit of the first value; the others were converted to it
     */
    default void count(String name, double sum, int samples, MetricUnit unit) {}

    /**
     * @param totalNanos the sum of every time added under this name, in nanoseconds
     * @param samples how many times were added
     * @param firstUnit the unit the first time was given in, for a sink that reports in it. {@code totalNanos}
     *        is in nanoseconds whatever this is
     */
    default void time(String name, long totalNanos, int samples, MetricUnit firstUnit) {}

    /**
     * @param sum the sum of every value added under this name; the mean is {@code sum / samples}
     * @param samples how many values were added
     * @param unit the unit of the first value; the others were converted to it
     */
    default void level(String name, double sum, int samples, MetricUnit unit) {}

    default void property(String name, String value) {}

    /** A value recorded with {@link MetricsRecord#addObservation}. Visited after everything else, in the order recorded. */
    default void observation(
            String name,
            double value,
            int samples,
            MetricUnit unit,
            List<MetricsDimension> dimensions
    ) {}
}
