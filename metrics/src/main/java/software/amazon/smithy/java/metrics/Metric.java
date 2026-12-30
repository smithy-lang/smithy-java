/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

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
     * @param unit the unit of the first value; the others were converted to it
     */
    record Count(String name, double sum, int samples, MetricUnit unit) implements Metric {}

    /**
     * How long something took.
     *
     * @param total the sum of every time added under this name
     * @param samples how many times were added
     * @param firstUnit the unit the first time was given in: {@code NANOSECONDS} unless it was given with
     *        {@link MetricsRecord#addTime(String, double, MetricUnit)}
     */
    record Time(String name, Duration total, int samples, MetricUnit firstUnit) implements Metric {}

    /**
     * A sampled value, such as a queue depth.
     *
     * @param sum the sum of every value added under this name; the mean is {@code sum / samples}
     * @param samples how many values were added
     * @param unit the unit of the first value; the others were converted to it
     */
    record Level(String name, double sum, int samples, MetricUnit unit) implements Metric {}

    /** Text about the unit of work. */
    record Property(String name, String value) implements Metric {}

    /**
     * A value recorded by itself with {@link MetricsRecord#addObservation}. There may be many of one name; they are
     * not added up.
     *
     * @param samples how many samples the value is of
     * @param dimensions what the value is about, as they were given
     */
    record Observation(String name, double value, int samples, MetricUnit unit, List<MetricsDimension> dimensions)
            implements Metric {
        public Observation {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(unit, "unit");
            if (samples < 1) {
                throw new IllegalArgumentException("samples must be at least 1: " + samples);
            }
            dimensions = List.copyOf(dimensions);
        }
    }
}
