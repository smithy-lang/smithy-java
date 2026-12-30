/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * Unit-of-work metrics: the counts, times, levels and properties of one piece of work, such as one request,
 * written by whoever takes part in it.
 *
 * <p>They are written through a {@link software.amazon.smithy.java.metrics.MetricsWriter}, which cannot be read.
 * What is written goes where the implementation sends it:
 * <ul>
 * <li>a {@link software.amazon.smithy.java.metrics.MetricsRecord} keeps it, and is handed to a
 *     {@link software.amazon.smithy.java.metrics.MetricsSink} when the work ends. A record can be read: by the
 *     sink, and before that by whoever holds it. This is the implementation of this library, and
 *     {@link software.amazon.smithy.java.metrics.MetricsWriter#disabled()}, the writer for when nobody listens,
 *     is one of them;
 * <li>a writer made by a {@link software.amazon.smithy.java.metrics.MetricsWriterFactory} writes it straight
 *     through to another metrics library, with nothing kept in between.
 *     {@link software.amazon.smithy.java.metrics.MetricsWriter#unwrap} gives a caller that library's own object.
 * </ul>
 *
 * <p>A part of the work that is done elsewhere, or that ends at another time, writes through a child
 * ({@link software.amazon.smithy.java.metrics.MetricsWriter#newChild()}): another writer for the same unit of
 * work, which is reported when it and every child have been closed, or, if a child is left open, when a grace
 * period is over. A child with a
 * {@link software.amazon.smithy.java.metrics.MetricsGroup} keeps its entries apart from the rest. Work that goes
 * on by itself starts a unit of work of its own
 * ({@link software.amazon.smithy.java.metrics.MetricsWriter#newUnitOfWork()}).
 *
 * <p>A child or a record that was dropped without a close is looked for with the garbage collector, and
 * {@link software.amazon.smithy.java.metrics.MetricsSink#leaked} says where it was made.
 *
 * <p>A metric is written by name or by a {@link software.amazon.smithy.java.metrics.MetricKey}, a constant that
 * carries the name, the kind and the unit: {@link software.amazon.smithy.java.metrics.CountKey},
 * {@link software.amazon.smithy.java.metrics.TimeKey}, {@link software.amazon.smithy.java.metrics.LevelKey} and
 * {@link software.amazon.smithy.java.metrics.PropertyKey}. To a writer that goes somewhere else a key is its
 * name and its unit. Code that opens a record for every unit of work, as a server does for every request, opens
 * them with a {@link software.amazon.smithy.java.metrics.MetricsLayout}, which gives each of its keys a fixed
 * place in the record.
 */
package software.amazon.smithy.java.metrics;
