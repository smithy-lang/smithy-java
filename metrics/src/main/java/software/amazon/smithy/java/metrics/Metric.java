/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.time.Duration;

/**
 * One entry of a {@link MetricsRecord}, as an immutable value.
 */
public sealed interface Metric {

    String name();

    /**
     * Things that happened.
     *
     * @param sum the sum of every value added under this name
     * @param samples how many values were added
     */
    record Count(String name, double sum, int samples, MetricUnit unit) implements Metric {}

    /**
     * How long something took.
     *
     * @param total the sum of every time added under this name
     * @param samples how many times were added
     */
    record Time(String name, Duration total, int samples) implements Metric {}

    /**
     * A sampled value, such as a queue depth.
     *
     * @param sum the sum of every value added under this name; the mean is {@code sum / samples}
     * @param samples how many values were added
     */
    record Level(String name, double sum, int samples, MetricUnit unit) implements Metric {}

    /** Text about the unit of work. */
    record Property(String name, String value) implements Metric {}
}
