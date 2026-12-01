/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.acmeshaped;

import java.util.Objects;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsWriter;
import software.amazon.smithy.java.metrics.MetricsWriterFactory;

/**
 * A {@link MetricsWriter} that writes each entry straight to a {@link AcmeMetrics}, keeping nothing itself:
 * the whole of what a Acme bridge registers with a server.
 *
 * <pre>{@code
 * Server.builder().addService(service).metricsFactory(AcmeWriter.factory(acmeMetricsFactory)).build();
 * }</pre>
 *
 * <ul>
 * <li>Only the six methods without a default are written. A key is its name and its unit.
 * <li>There is no lock and no memory of having been closed: the server never calls a unit of work from two
 *     threads at once, and never after its {@code close()}, which it calls once. So the Acme object, which
 *     refuses to be used once closed, is never asked to.
 * <li>A child is {@code newMetrics()} of the Acme object: in Acme's terms another contributor to the same
 *     record, with a close of its own. The record is complete when every contributor has closed, so a child
 *     that outlives the request holds the request's record back. With {@link #factory(AcmeMetricsFactory,
 *     boolean) the other choice} a child is a record of its own from the Acme factory.
 * <li>{@link #unwrap} gives the Acme object itself, for a library that takes one. Dates, ratios, dimensions,
 *     groups and {@code discard()} have no counterpart on {@link MetricsWriter} and are reached that way, on
 *     Acme's terms.
 * </ul>
 */
public final class AcmeWriter implements MetricsWriter {

    /** From {@link MetricUnit#ordinal()}. */
    private static final AcmeUnit[] UNITS = {
            AcmeUnit.ONE,
            AcmeUnit.PERCENT,
            AcmeUnit.BYTE,
            AcmeUnit.KILOBYTE,
            AcmeUnit.MEGABYTE,
            AcmeUnit.GIGABYTE,
            AcmeUnit.NANOSECOND,
            AcmeUnit.MICROSECOND,
            AcmeUnit.MILLISECOND,
            AcmeUnit.SECOND
    };

    private final AcmeMetrics acme;
    /** Where a child's record comes from if a child is a record of its own; null if it is a contributor. */
    private final AcmeMetricsFactory childRecords;

    public AcmeWriter(AcmeMetrics acme) {
        this(acme, null);
    }

    private AcmeWriter(AcmeMetrics acme, AcmeMetricsFactory childRecords) {
        this.acme = Objects.requireNonNull(acme, "acme");
        this.childRecords = childRecords;
    }

    /** Each request's unit of work is a new record from {@code factory}; a child is a contributor to it. */
    public static MetricsWriterFactory factory(AcmeMetricsFactory factory) {
        return factory(factory, false);
    }

    /**
     * @param childrenAreRecords whether a child is a record of its own from {@code factory}, reported when the
     *        child closes, instead of a contributor to its parent's record
     */
    public static MetricsWriterFactory factory(AcmeMetricsFactory factory, boolean childrenAreRecords) {
        Objects.requireNonNull(factory, "factory");
        AcmeMetricsFactory childRecords = childrenAreRecords ? factory : null;
        return () -> new AcmeWriter(factory.newMetrics(), childRecords);
    }

    @Override
    public void addCount(String name, double sum, MetricUnit unit, int samples) {
        acme.addCount(name, sum, UNITS[unit.ordinal()], samples);
    }

    @Override
    public void addTimeNanos(String name, long totalNanos, int samples) {
        acme.addTime(name, totalNanos / 1e6, AcmeUnit.MILLISECOND, samples);
    }

    @Override
    public void addLevel(String name, double sum, MetricUnit unit, int samples) {
        acme.addLevel(name, sum, UNITS[unit.ordinal()], samples);
    }

    @Override
    public void addProperty(String name, Object value) {
        if (value != null) {
            acme.addProperty(name, value instanceof CharSequence text ? text : String.valueOf(value));
        }
    }

    @Override
    public MetricsWriter newChild() {
        return new AcmeWriter(childRecords != null ? childRecords.newMetrics() : acme.newMetrics(), childRecords);
    }

    @Override
    public void close() {
        acme.close();
    }

    @Override
    public <T> T unwrap(Class<T> type) {
        return type.isInstance(acme) ? type.cast(acme) : null;
    }
}
