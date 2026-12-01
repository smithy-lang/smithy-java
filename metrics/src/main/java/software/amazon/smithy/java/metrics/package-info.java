/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * Unit-of-work metrics: a {@link software.amazon.smithy.java.metrics.MetricsRecord} collects the counts, times,
 * levels and properties of one piece of work, and is handed to a
 * {@link software.amazon.smithy.java.metrics.MetricsSink} when the work ends.
 *
 * <p>A metric is written and read by name or by a {@link software.amazon.smithy.java.metrics.MetricKey}, a
 * constant that carries the name, the kind and the unit:
 * {@link software.amazon.smithy.java.metrics.CountKey}, {@link software.amazon.smithy.java.metrics.TimeKey},
 * {@link software.amazon.smithy.java.metrics.LevelKey} and
 * {@link software.amazon.smithy.java.metrics.PropertyKey}. Code that opens a record for every unit of work, as
 * a server does for every request, opens them with a {@link software.amazon.smithy.java.metrics.MetricsLayout},
 * which gives each of its keys a fixed place in the record.
 */
package software.amazon.smithy.java.metrics;
