/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * Unit-of-work metrics: the counts, times, levels and properties of one piece of work, such as one request,
 * written by whoever takes part in it.
 *
 * <p>All of it is in one type, {@link software.amazon.smithy.java.metrics.MetricsRecord}. It is written to while the
 * work runs, it can be read at any time, and when the work ends it is handed to a
 * {@link software.amazon.smithy.java.metrics.MetricsSink}.
 * {@link software.amazon.smithy.java.metrics.MetricsRecord#disabled()} is the record for when nobody listens.
 *
 * <p>A part of the work that is done elsewhere, or that ends at another time, is given a child
 * ({@link software.amazon.smithy.java.metrics.MetricsRecord#newChild()}): another handle on the same record, which
 * is delivered when it and every child have been closed, or, if a child is left open, when a grace period is over.
 * A child with a {@link software.amazon.smithy.java.metrics.MetricsGroup} keeps its entries apart from the rest.
 * Work that goes on by itself starts a unit of work of its own
 * ({@link software.amazon.smithy.java.metrics.MetricsRecord#newUnitOfWork()}).
 *
 * <p>A child or a record that was dropped without a close is looked for with the garbage collector, and
 * {@link software.amazon.smithy.java.metrics.MetricsSink#leaked} says where it was made.
 *
 * <p>A metric is written by name or by a {@link software.amazon.smithy.java.metrics.MetricKey}, a constant that
 * carries the name, the kind and the unit: {@link software.amazon.smithy.java.metrics.CountKey},
 * {@link software.amazon.smithy.java.metrics.TimeKey}, {@link software.amazon.smithy.java.metrics.LevelKey} and
 * {@link software.amazon.smithy.java.metrics.PropertyKey}. Code that opens a record for every unit of work, as a server does for every request, opens
 * them with a {@link software.amazon.smithy.java.metrics.MetricsLayout}, which gives each of its keys a fixed
 * place in the record.
 */
package software.amazon.smithy.java.metrics;
