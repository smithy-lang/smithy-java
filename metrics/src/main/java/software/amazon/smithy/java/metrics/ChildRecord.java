/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * A child of a record: another handle on the same record, with a close of its own. What it writes goes to the
 * record's entries, or to those of its group, and those are what it reads. It keeps nothing itself.
 *
 * <p>The record's monitor guards {@link #closed}. A write is dropped once the child has been closed or the
 * record has been delivered.
 */
final class ChildRecord extends MetricsRecord {

    private final UnitRecord record;
    /** Where the entries are kept: the record, or the storage of this child's group. */
    private final UnitRecord target;
    /** Written once, by the record, under its monitor. */
    volatile boolean closed;
    /** Whether the record has a tracker for this child. Written before anybody else has the child. */
    boolean tracked;

    ChildRecord(UnitRecord record, UnitRecord target) {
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

    @Override
    public void addTime(String name, double value, MetricUnit unit) {
        if (live()) {
            target.add(MetricKey.TIME, name, unit.toNanos(value), unit, 1);
        }
    }

    @Override
    public void addTime(String name, double total, MetricUnit unit, int samples) {
        if (live()) {
            target.add(MetricKey.TIME, name, unit.toNanos(total), unit, samples);
        }
    }

    @Override
    public void addTime(TimeKey key, double value, MetricUnit unit) {
        if (live()) {
            target.add(key, unit.toNanos(value), unit, 1);
        }
    }

    @Override
    public void addTime(TimeKey key, double total, MetricUnit unit, int samples) {
        if (live()) {
            target.add(key, unit.toNanos(total), unit, samples);
        }
    }

    /** The timer adds through this child, so it adds nothing once the child has been closed. */
    @Override
    public MetricsTimer startTimer(String name) {
        return live()
                ? new MetricsTimer(this, Objects.requireNonNull(name, "name"), System.nanoTime())
                : MetricsTimer.NONE;
    }

    @Override
    public MetricsTimer startTimer(TimeKey key) {
        return live()
                ? new MetricsTimer(this, Objects.requireNonNull(key, "key"), System.nanoTime())
                : MetricsTimer.NONE;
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

    // ---- observations

    @Override
    public void addObservation(String name, double value, MetricUnit unit, MetricsDimension... dimensions) {
        if (live()) {
            target.add(new Metric.Observation(name, value, 1, unit, List.of(dimensions)));
        }
    }

    @Override
    public void addObservation(
            String name,
            double value,
            MetricUnit unit,
            int samples,
            MetricsDimension... dimensions
    ) {
        if (live()) {
            target.add(new Metric.Observation(name, value, samples, unit, List.of(dimensions)));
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
            Object stored = record.storable(value);
            // The child may have been closed while the text was made.
            if (stored == value || live()) {
                target.put(name, stored);
            }
        }
    }

    @Override
    public void addProperty(PropertyKey key, Object value) {
        if (live() && value != null) {
            Object stored = record.storable(value);
            if (stored == value || live()) {
                target.put(key, stored);
            }
        }
    }

    // ---- lifetime

    /** Another child of the same record, in the default group. */
    @Override
    public MetricsRecord newChild() {
        return record.child(MetricsGroup.DEFAULT, this);
    }

    @Override
    public MetricsRecord newChild(MetricsGroup group) {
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

    /** A child is not opened with a key. */
    @Override
    public void close(Object key) {}

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public boolean isOpen() {
        return live();
    }

    @Override
    public boolean keepsCalls(MetricKind kind) {
        return record.keepsCalls(kind);
    }

    // ---- reading: the entries this child writes to

    @Override
    public String property(String name) {
        return target.property(name);
    }

    @Override
    public String property(PropertyKey key) {
        return target.property(key);
    }

    @Override
    public Duration time(String name) {
        return target.time(name);
    }

    @Override
    public Duration time(TimeKey key) {
        return target.time(key);
    }

    @Override
    public long timeNanos(String name) {
        return target.timeNanos(name);
    }

    @Override
    public long timeNanos(TimeKey key) {
        return target.timeNanos(key);
    }

    @Override
    public double count(String name) {
        return target.count(name);
    }

    @Override
    public double count(CountKey key) {
        return target.count(key);
    }

    @Override
    public <M extends Metric> M find(Class<M> kind, String name) {
        return target.find(kind, name);
    }

    @Override
    public <M extends Metric> List<M> findAll(Class<M> kind, String name) {
        return target.findAll(kind, name);
    }

    @Override
    public Metric.Count find(CountKey key) {
        return target.find(key);
    }

    @Override
    public Metric.Time find(TimeKey key) {
        return target.find(key);
    }

    @Override
    public Metric.Level find(LevelKey key) {
        return target.find(key);
    }

    @Override
    public Metric.Property find(PropertyKey key) {
        return target.find(key);
    }

    /** By the record's rule: never with the record's monitor held, whichever group is visited. */
    @Override
    public void forEach(MetricsVisitor visitor) {
        record.visit(target, visitor);
    }

    @Override
    public List<Metric> metrics() {
        return target.metrics();
    }

    // ---- reading: the record

    @Override
    public MetricsRecord parent() {
        return record.parent();
    }

    @Override
    public MetricsRecord root() {
        return record.root();
    }

    @Override
    public List<MetricsGroup> groups() {
        return record.groups();
    }

    @Override
    public void forEach(MetricsGroup group, MetricsVisitor visitor) {
        record.forEach(group, visitor);
    }

    @Override
    public List<Metric> metrics(MetricsGroup group) {
        return record.metrics(group);
    }

    @Override
    public boolean isComplete() {
        return record.isComplete();
    }

    @Override
    public int unclosedChildren() {
        return record.unclosedChildren();
    }

    @Override
    public List<Throwable> unclosedChildSites() {
        return record.unclosedChildSites();
    }

    @Override
    public Instant startTime() {
        return record.startTime();
    }

    @Override
    public long startNanos() {
        return record.startNanos();
    }

    @Override
    public Duration duration() {
        return record.duration();
    }

    @Override
    public String toString() {
        return target.toString("child, " + (live() ? "open" : "closed"));
    }
}
