/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.acmeshaped;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The shape of {@code com.example.acme.metrics.Metrics}, method for method: the same abstract methods, and the
 * same concrete ones with the same bodies. Write-only.
 */
public abstract class AcmeMetrics implements AutoCloseable {

    /** How often {@link #addMetric} or {@link #addRatio} reached this class because a subclass lacks them. */
    public static final AtomicLong UNSUPPORTED = new AtomicLong();

    public abstract AcmeMetricsFactory getMetricsFactory();

    /** Another contributor to the same record, in the default group. */
    public AcmeMetrics newMetrics() {
        return newMetrics(AcmeGroup.DEFAULT_GROUP);
    }

    /** Another contributor to the same record, whose entries are aggregated under {@code group}. */
    public abstract AcmeMetrics newMetrics(AcmeGroup group);

    /** Optional: gives the record up without reporting it. False if that is not supported. */
    public boolean discard() {
        return false;
    }

    @Override
    public abstract void close();

    public abstract void addProperty(String name, CharSequence value);

    /** @param value milliseconds since the epoch */
    public abstract void addDate(String name, double value);

    public void addCount(String name, boolean value) {
        addCount(name, value ? 1.0 : 0.0, AcmeUnit.ONE, 1);
    }

    public void addCount(String name, double value, AcmeUnit unit) {
        addCount(name, value, unit, 1);
    }

    public abstract void addCount(String name, double value, AcmeUnit unit, int repeat);

    public void addLevel(String name, double value, AcmeUnit unit) {
        addLevel(name, value, unit, 1);
    }

    public abstract void addLevel(String name, double value, AcmeUnit unit, int repeat);

    public void addTime(String name, double value, AcmeUnit unit) {
        addTime(name, value, unit, 1);
    }

    public abstract void addTime(String name, double value, AcmeUnit unit, int repeat);

    /** Acme warns once a minute here and drops the entry; this counts instead. */
    public void addMetric(String name, double value, int repeat, AcmeUnit unit, AcmeDimension... dimensions) {
        UNSUPPORTED.incrementAndGet();
    }

    public void addMetric(String name, double value, AcmeUnit unit, AcmeDimension... dimensions) {
        addMetric(name, value, 1, unit, dimensions);
    }

    /** Acme warns once a minute here and drops the entry; this counts instead. */
    public void addRatio(String name, double ratio, int count, AcmeDimension... dimensions) {
        UNSUPPORTED.incrementAndGet();
    }
}
