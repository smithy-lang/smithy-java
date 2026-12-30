/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.time.Duration;

/**
 * A child of a {@link MetricsRecord}: another writer for the same record, with a close of its own. What it writes
 * goes to the record's entries, or to those of its group. It keeps nothing itself.
 *
 * <p>The record's monitor guards {@link #closed}. A write is dropped once the child has been closed or the
 * record has been delivered.
 */
final class MetricsChild implements MetricsWriter {

    private final MetricsRecord record;
    /** Where the entries are kept: the record, or the storage of this child's group. */
    private final MetricsRecord target;
    /** Written once, by the record, under its monitor. */
    volatile boolean closed;
    /** Whether the record has a tracker for this child. Written before anybody else has the child. */
    boolean tracked;

    MetricsChild(MetricsRecord record, MetricsRecord target) {
        this.record = record;
        this.target = target;
    }

    /** Whether a write that starts now is taken. */
    private boolean live() {
        return !closed && !record.isDelivered();
    }

    // ---- counts

    @Override
    public void addCount(String name, double value) {
        if (live()) {
            target.add(MetricKey.COUNT, name, Double.doubleToRawLongBits(value), MetricUnit.ONE, 1);
        }
    }

    @Override
    public void addCount(String name, double value, MetricUnit unit) {
        if (live()) {
            target.add(MetricKey.COUNT, name, Double.doubleToRawLongBits(value), unit, 1);
        }
    }

    @Override
    public void addCount(String name, double sum, MetricUnit unit, int samples) {
        if (live()) {
            target.add(MetricKey.COUNT, name, Double.doubleToRawLongBits(sum), unit, samples);
        }
    }

    @Override
    public void addCount(CountKey key, double value) {
        if (live()) {
            target.add(key, Double.doubleToRawLongBits(value), 1);
        }
    }

    @Override
    public void addCount(CountKey key, double sum, int samples) {
        if (live()) {
            target.add(key, Double.doubleToRawLongBits(sum), samples);
        }
    }

    // ---- times

    @Override
    public void addTime(String name, Duration time) {
        if (live()) {
            target.add(MetricKey.TIME, name, time.toNanos(), MetricUnit.NANOSECONDS, 1);
        }
    }

    @Override
    public void addTimeNanos(String name, long nanos) {
        if (live()) {
            target.add(MetricKey.TIME, name, nanos, MetricUnit.NANOSECONDS, 1);
        }
    }

    @Override
    public void addTimeNanos(String name, long totalNanos, int samples) {
        if (live()) {
            target.add(MetricKey.TIME, name, totalNanos, MetricUnit.NANOSECONDS, samples);
        }
    }

    @Override
    public void addTime(TimeKey key, Duration time) {
        if (live()) {
            target.add(key, time.toNanos(), 1);
        }
    }

    @Override
    public void addTimeNanos(TimeKey key, long nanos) {
        if (live()) {
            target.add(key, nanos, 1);
        }
    }

    @Override
    public void addTimeNanos(TimeKey key, long totalNanos, int samples) {
        if (live()) {
            target.add(key, totalNanos, samples);
        }
    }

    /** The timer adds through this child, so it adds nothing once the child has been closed. */
    @Override
    public MetricsTimer startTimer(String name) {
        return live() ? MetricsTimer.start(this, name) : MetricsTimer.none();
    }

    @Override
    public MetricsTimer startTimer(TimeKey key) {
        return live() ? MetricsTimer.start(this, key) : MetricsTimer.none();
    }

    // ---- levels

    @Override
    public void addLevel(String name, double value) {
        if (live()) {
            target.add(MetricKey.LEVEL, name, Double.doubleToRawLongBits(value), MetricUnit.ONE, 1);
        }
    }

    @Override
    public void addLevel(String name, double value, MetricUnit unit) {
        if (live()) {
            target.add(MetricKey.LEVEL, name, Double.doubleToRawLongBits(value), unit, 1);
        }
    }

    @Override
    public void addLevel(String name, double sum, MetricUnit unit, int samples) {
        if (live()) {
            target.add(MetricKey.LEVEL, name, Double.doubleToRawLongBits(sum), unit, samples);
        }
    }

    @Override
    public void addLevel(LevelKey key, double value) {
        if (live()) {
            target.add(key, Double.doubleToRawLongBits(value), 1);
        }
    }

    @Override
    public void addLevel(LevelKey key, double sum, int samples) {
        if (live()) {
            target.add(key, Double.doubleToRawLongBits(sum), samples);
        }
    }

    // ---- properties

    /**
     * A value that has to be turned into text is turned into text here, by the record's rule: never with the
     * record's monitor held, whichever group the child writes to.
     */
    @Override
    public void addProperty(String name, Object value) {
        if (live() && value != null) {
            target.put(name, record.storable(value));
        }
    }

    @Override
    public void addProperty(PropertyKey key, Object value) {
        if (live() && value != null) {
            target.put(key, record.storable(value));
        }
    }

    // ---- lifetime

    /** Another child of the same record, in the default group. */
    @Override
    public MetricsWriter newChild() {
        return record.child(MetricsGroup.DEFAULT, this);
    }

    @Override
    public MetricsWriter newChild(MetricsGroup group) {
        return record.child(group, this);
    }

    @Override
    public MetricsRecord newUnitOfWork() {
        return record.newUnitOfWork();
    }

    /**
     * Ends this child. If the record's owner has closed it and this was the last child, the record goes to its
     * sink, on the calling thread, and what the sink throws is thrown from here.
     *
     * @throws IllegalStateException if the calling thread holds the record's monitor
     */
    @Override
    public void close() {
        if (!closed) {
            record.closeChild(this);
        }
    }

    /** The record this child writes to, or this writer. */
    @Override
    public <T> T unwrap(Class<T> type) {
        if (type.isInstance(record)) {
            return type.cast(record);
        }
        return type.isInstance(this) ? type.cast(this) : null;
    }

    @Override
    public String toString() {
        return "MetricsChild[" + (closed ? "closed" : "open") + "]";
    }
}
