/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

/**
 * Visits the entries of a {@link MetricsRecord}, with no object made per entry. Override the kinds of interest.
 * See {@link MetricsRecord#forEach} for what a walk costs.
 */
public interface MetricsVisitor {

    /**
     * @param sum the sum of every value added under this name
     * @param samples how many values were added
     */
    default void count(String name, double sum, int samples, MetricUnit unit) {}

    /**
     * @param totalNanos the sum of every time added under this name, in nanoseconds
     * @param samples how many times were added
     */
    default void time(String name, long totalNanos, int samples) {}

    /**
     * @param sum the sum of every value added under this name; the mean is {@code sum / samples}
     * @param samples how many values were added
     */
    default void level(String name, double sum, int samples, MetricUnit unit) {}

    default void property(String name, String value) {}
}
