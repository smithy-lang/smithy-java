/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.acmeshaped;

import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

/**
 * A {@link AcmeMetrics} that does about the least a real one can: it checks that it is open, as Acme's
 * {@code DefaultMetrics} does before every addition, and adds what it is given to a sum. It keeps no entries and
 * reports nothing, so a benchmark or an allocation probe that writes through it measures the way there and not
 * the destination.
 */
public final class SummingAcmeMetrics extends AcmeMetrics {

    private static final AtomicIntegerFieldUpdater<SummingAcmeMetrics> CLOSED =
            AtomicIntegerFieldUpdater.newUpdater(SummingAcmeMetrics.class, "closed");

    /** Starts a new one for each record, as a Acme factory does. */
    public static final class Factory implements AcmeMetricsFactory {
        private volatile double total;

        /** What the record closed last added up to, so that the work cannot be optimized away. */
        public double total() {
            return total;
        }

        @Override
        public SummingAcmeMetrics newMetrics() {
            return new SummingAcmeMetrics(this);
        }
    }

    private final Factory factory;
    private volatile int closed;
    private double sum;
    private int entries;

    private SummingAcmeMetrics(Factory factory) {
        this.factory = factory;
    }

    private void requireOpen() {
        if (closed != 0) {
            throw new IllegalStateException("Metrics instances may not be used once closed");
        }
    }

    @Override
    public AcmeMetricsFactory getMetricsFactory() {
        return factory;
    }

    @Override
    public AcmeMetrics newMetrics(AcmeGroup group) {
        requireOpen();
        return new SummingAcmeMetrics(factory);
    }

    @Override
    public void close() {
        if (CLOSED.compareAndSet(this, 0, 1)) {
            factory.total = sum + entries;
        }
    }

    @Override
    public void addProperty(String name, CharSequence value) {
        requireOpen();
        entries += value.length();
    }

    @Override
    public void addDate(String name, double value) {
        requireOpen();
        sum += value;
    }

    @Override
    public void addCount(String name, double value, AcmeUnit unit, int repeat) {
        requireOpen();
        sum += value;
        entries += repeat;
    }

    @Override
    public void addLevel(String name, double value, AcmeUnit unit, int repeat) {
        requireOpen();
        sum += value;
        entries += repeat;
    }

    @Override
    public void addTime(String name, double value, AcmeUnit unit, int repeat) {
        requireOpen();
        sum += value;
        entries += repeat;
    }
}
