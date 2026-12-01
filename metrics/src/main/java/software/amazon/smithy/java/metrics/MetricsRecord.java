/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * The metrics of one unit of work, such as one request: counts, times, levels and properties, written by whoever
 * takes part in the work and handed to a {@link MetricsSink} when the work ends. This is the {@link MetricsWriter}
 * that keeps what is written to it, so it can also be read: by a sink once it is closed, and before that by
 * whoever holds it.
 *
 * <pre>{@code
 * var metrics = context.metrics();
 * metrics.addCount("ItemsOrdered", items.size());
 * try (var timer = metrics.startTimer("InventoryTime")) {
 *     inventory.reserve(items);
 * }
 * }</pre>
 *
 * <h2>Entries</h2>
 * A kind and a name identify an entry. Adding a count, a time or a level to an entry that exists adds to its sum
 * and to its number of samples. Adding a property replaces its value.
 *
 * <p>Sums of counts and levels are doubles. Totals of times are exact, in nanoseconds. An addition that an entry
 * cannot hold is refused with an exception and leaves the entry as it was: a second unit for the same entry
 * ({@code IllegalArgumentException}), more than {@code Integer.MAX_VALUE} samples, or a total time beyond the
 * range of a {@code long} ({@code ArithmeticException}).
 *
 * <h2>Disabled and closed records</h2>
 * {@link #disabled()} is the record to use when nobody listens. Every method of it returns at once: nothing is
 * stored, allocated or timed, and arguments are not looked at. A record that has been closed ignores writes in the
 * same way, so a thread that outlives the unit of work may keep its reference and is not failed for using it. (A
 * write that is under way when the record is closed either lands before the close or is dropped.)
 *
 * <h2>Names and keys</h2>
 * Every write and read takes a name or a {@link MetricKey}, a constant that carries the name. The two reach the
 * same entry, so code that uses keys and code that uses names can share a record.
 *
 * <h2>Threads</h2>
 * Every method may be called from any thread. Writes lock the record's monitor, and so do reads of a record that
 * is still open; a caller making many additions at once may hold the monitor around them
 * ({@code synchronized (record)}) to acquire it once. Neither the sink nor a visitor is called with the monitor
 * held, and a record must not be closed while holding it. A record that has been closed no longer changes and is
 * read without locking.
 *
 * <h2>Children</h2>
 * {@link #newChild()} starts a unit of work of its own, for a part of the work that should be reported separately
 * or that outlives its parent. It is delivered to the sink when it is closed itself.
 */
public final class MetricsRecord implements MetricsWriter {

    private static final MetricsRecord DISABLED = new MetricsRecord(null, null, null, MetricsLayout.EMPTY, 0, 0);
    private static final Timer NO_TIMER = new Timer(null, null, 0);

    private static final int COUNT = MetricKey.COUNT;
    private static final int TIME = MetricKey.TIME;
    private static final int LEVEL = MetricKey.LEVEL;
    private static final int PROPERTY = MetricKey.PROPERTY;

    // One long per entry outside the layout: 25 bits of the name's hash (a filter before String.equals), 31 bits
    // of samples, 2 of kind and 6 of unit.
    private static final int KIND_SHIFT = 6;
    private static final int SAMPLES_SHIFT = 8;
    private static final int HASH_SHIFT = 39;
    private static final long UNIT_MASK = 0x3F;
    private static final long KIND_MASK = 0x3L << KIND_SHIFT;
    private static final long SAMPLES_MASK = (long) Integer.MAX_VALUE << SAMPLES_SHIFT;
    private static final long KEY_MASK = (-1L << HASH_SHIFT) | KIND_MASK;

    private static final MetricUnit[] UNITS = MetricUnit.values();
    private static final int INITIAL_CAPACITY = 8;
    /** In {@link #fixedSamples}: the number of samples is in {@link #fixedMoreSamples}. */
    private static final int MANY_SAMPLES = 255;

    /** Null for the disabled record. */
    private final MetricsSink sink;
    private final MetricsRecord parent;
    /** If not null, only {@link #close(Object)} with this key closes the record. */
    private final Object key;
    private final long startMillis;
    private final long startNanos;

    /**
     * Written once, under the monitor, after everything else that is written to the record. Volatile so that a
     * write to a closed record can be dropped before anything about it is looked at, without taking the monitor,
     * and so that whoever has read it as true sees the whole record; the disabled record never reads it.
     */
    private volatile boolean closed;
    private long endNanos;

    // The entries of the layout: a slot for each of its keys, in arrays that are never replaced. Guarded by the
    // monitor, like the others.
    private final MetricsLayout layout;
    /** The values of the layout's properties; null where there is none. */
    private final Object[] fixedValues;
    /** For each count, time and level of the layout: the total of a time, or the bits of the sum. */
    private final long[] fixedSums;
    /** How many samples each has: 0 if it is absent, {@link #MANY_SAMPLES} if the number is elsewhere. */
    private final byte[] fixedSamples;
    /** The number of samples of the slots that have 255 or more. Allocated, under the monitor, when one does. */
    private int[] fixedMoreSamples;

    // Every other entry, in the order it was first written. Guarded by the monitor.
    private int size;
    /** What each entry was first written with: its name, or its key. */
    private Object[] ids;
    /** The values of properties. Allocated with the first one. */
    private Object[] values;
    /** The total of a time in nanoseconds, or the bits of the sum of a count or a level. */
    private long[] sums;
    private long[] info;

    private MetricsRecord(
            MetricsSink sink,
            MetricsRecord parent,
            Object key,
            MetricsLayout layout,
            long startMillis,
            long startNanos
    ) {
        this.sink = sink;
        this.parent = parent;
        this.key = key;
        this.layout = layout;
        this.fixedValues = layout.properties == 0 ? null : new Object[layout.properties];
        this.fixedSums = layout.measures == 0 ? null : new long[layout.measures];
        this.fixedSamples = layout.measures == 0 ? null : new byte[layout.measures];
        this.startMillis = startMillis;
        this.startNanos = startNanos;
        this.closed = sink == null;
    }

    /**
     * Opens a record. It is handed to {@code sink} when it is closed.
     */
    public static MetricsRecord open(MetricsSink sink) {
        Objects.requireNonNull(sink, "sink");
        return new MetricsRecord(sink, null, null, MetricsLayout.EMPTY, System.currentTimeMillis(), System.nanoTime());
    }

    /**
     * Opens a record that only the holder of {@code key} can close, with {@link #close(Object)}. Its
     * {@link #close()} does nothing, so the record can be lent to code that must not end it: a server lends each
     * request's record to the handler this way.
     *
     * @param key any object; compared by identity
     */
    public static MetricsRecord open(MetricsSink sink, Object key) {
        Objects.requireNonNull(sink, "sink");
        Objects.requireNonNull(key, "key");
        return new MetricsRecord(sink, null, key, MetricsLayout.EMPTY, System.currentTimeMillis(), System.nanoTime());
    }

    /** For {@link MetricsLayout#open}: the layout is also the key that closes the record. */
    static MetricsRecord open(MetricsSink sink, MetricsLayout layout) {
        return new MetricsRecord(sink, null, layout, layout, System.currentTimeMillis(), System.nanoTime());
    }

    /**
     * The record that records nothing. There is one; it has no sink and is never open.
     */
    public static MetricsRecord disabled() {
        return DISABLED;
    }

    /**
     * Whether anything written to this record can reach a sink. False only for {@link #disabled()}. Use it to skip
     * computing a value that nobody will read.
     */
    @Override
    public boolean isEnabled() {
        return sink != null;
    }

    /** Whether writes are still accepted: true from {@link #open} until {@link #close}. */
    public boolean isOpen() {
        return sink != null && !closed;
    }

    // ---- counts

    /** Adds to a count of things that happened. */
    @Override
    public void addCount(String name, double value) {
        if (sink != null && !closed) {
            add(COUNT, name, Double.doubleToRawLongBits(value), MetricUnit.ONE, 1);
        }
    }

    @Override
    public void addCount(String name, double value, MetricUnit unit) {
        if (sink != null && !closed) {
            add(COUNT, name, Double.doubleToRawLongBits(value), unit, 1);
        }
    }

    /**
     * Adds several values at once, for an adapter that already holds a sum.
     *
     * @param sum the sum of the values
     * @param samples how many values the sum is of; at least 1
     */
    @Override
    public void addCount(String name, double sum, MetricUnit unit, int samples) {
        if (sink != null && !closed) {
            add(COUNT, name, Double.doubleToRawLongBits(sum), unit, samples);
        }
    }

    /** Adds to a count of things that happened, in the unit of the key. */
    @Override
    public void addCount(CountKey key, double value) {
        if (sink != null && !closed) {
            add(key, Double.doubleToRawLongBits(value), 1);
        }
    }

    /**
     * Adds several values at once, for an adapter that already holds a sum.
     *
     * @param samples how many values the sum is of; at least 1
     */
    @Override
    public void addCount(CountKey key, double sum, int samples) {
        if (sink != null && !closed) {
            add(key, Double.doubleToRawLongBits(sum), samples);
        }
    }

    // ---- times

    /** Adds how long something took. */
    @Override
    public void addTime(String name, Duration time) {
        if (sink != null && !closed) {
            add(TIME, name, time.toNanos(), MetricUnit.NANOSECONDS, 1);
        }
    }

    @Override
    public void addTimeNanos(String name, long nanos) {
        if (sink != null && !closed) {
            add(TIME, name, nanos, MetricUnit.NANOSECONDS, 1);
        }
    }

    /**
     * Adds several times at once, for an adapter that already holds a sum.
     *
     * @param samples how many times the total is of; at least 1
     */
    @Override
    public void addTimeNanos(String name, long totalNanos, int samples) {
        if (sink != null && !closed) {
            add(TIME, name, totalNanos, MetricUnit.NANOSECONDS, samples);
        }
    }

    /** Adds how long something took. */
    @Override
    public void addTime(TimeKey key, Duration time) {
        if (sink != null && !closed) {
            add(key, time.toNanos(), 1);
        }
    }

    @Override
    public void addTimeNanos(TimeKey key, long nanos) {
        if (sink != null && !closed) {
            add(key, nanos, 1);
        }
    }

    /**
     * Adds several times at once, for an adapter that already holds a sum.
     *
     * @param samples how many times the total is of; at least 1
     */
    @Override
    public void addTimeNanos(TimeKey key, long totalNanos, int samples) {
        if (sink != null && !closed) {
            add(key, totalNanos, samples);
        }
    }

    /**
     * Starts timing. Closing the timer adds the elapsed time under {@code name}.
     *
     * <pre>{@code
     * try (var timer = metrics.startTimer("InventoryTime")) {
     *     inventory.reserve(items);
     * }
     * }</pre>
     */
    @Override
    public Timer startTimer(String name) {
        if (sink == null || closed) {
            return NO_TIMER;
        }
        return new Timer(this, Objects.requireNonNull(name, "name"), System.nanoTime());
    }

    /** Starts timing. Closing the timer adds the elapsed time to the entry of {@code key}. */
    @Override
    public Timer startTimer(TimeKey key) {
        if (sink == null || closed) {
            return NO_TIMER;
        }
        return new Timer(this, Objects.requireNonNull(key, "key"), System.nanoTime());
    }

    // ---- levels

    /** Adds a sample of a value that goes up and down, such as a queue depth. */
    @Override
    public void addLevel(String name, double value) {
        if (sink != null && !closed) {
            add(LEVEL, name, Double.doubleToRawLongBits(value), MetricUnit.ONE, 1);
        }
    }

    @Override
    public void addLevel(String name, double value, MetricUnit unit) {
        if (sink != null && !closed) {
            add(LEVEL, name, Double.doubleToRawLongBits(value), unit, 1);
        }
    }

    /**
     * Adds several samples at once, for an adapter that already holds a sum.
     *
     * @param samples how many samples the sum is of; at least 1
     */
    @Override
    public void addLevel(String name, double sum, MetricUnit unit, int samples) {
        if (sink != null && !closed) {
            add(LEVEL, name, Double.doubleToRawLongBits(sum), unit, samples);
        }
    }

    /** Adds a sample of a value that goes up and down, in the unit of the key. */
    @Override
    public void addLevel(LevelKey key, double value) {
        if (sink != null && !closed) {
            add(key, Double.doubleToRawLongBits(value), 1);
        }
    }

    /**
     * Adds several samples at once, for an adapter that already holds a sum.
     *
     * @param samples how many samples the sum is of; at least 1
     */
    @Override
    public void addLevel(LevelKey key, double sum, int samples) {
        if (sink != null && !closed) {
            add(key, Double.doubleToRawLongBits(sum), samples);
        }
    }

    // ---- properties

    /**
     * Sets a property: text about the unit of work. The last value set for a name wins. A null value is ignored.
     *
     * <p>A value whose class is exactly {@code String} or a boxed primitive is kept as given and turned into text
     * the first time it is read, so recording a number does not allocate its text unless a sink wants it. Any
     * other value is turned into text here, with its {@code toString}, on the calling thread.
     *
     * @throws IllegalStateException if the value has to be turned into text here and the calling thread holds the
     *         record's monitor
     */
    @Override
    public void addProperty(String name, Object value) {
        if (sink == null || closed || value == null) {
            return;
        }
        value = storable(value);
        int hash = name.hashCode();
        int position = layout.find(PROPERTY, hash, name);
        synchronized (this) {
            if (closed) {
                return;
            }
            if (position >= 0) {
                fixedValues[layout.slots[position]] = value;
                return;
            }
            long key = key(hash, PROPERTY);
            int index = indexOf(key, name);
            if (index < 0) {
                index = append(name, key);
            }
            setValue(index, value);
        }
    }

    /**
     * Sets a property, as {@link #addProperty(String, Object)} does.
     *
     * @throws IllegalStateException if the value has to be turned into text here and the calling thread holds the
     *         record's monitor
     */
    @Override
    public void addProperty(PropertyKey key, Object value) {
        if (sink == null || closed || value == null) {
            return;
        }
        value = storable(value);
        int slot = layout.slot(key);
        synchronized (this) {
            if (closed) {
                return;
            }
            if (slot >= 0) {
                fixedValues[slot] = value;
                return;
            }
            int index = indexOf(key);
            if (index < 0) {
                index = append(key, key.entry);
            }
            setValue(index, value);
        }
    }

    /** A property value as it is kept: as it is if its text can be made later, otherwise its text, made now. */
    private Object storable(Object value) {
        if (isLazy(value.getClass())) {
            return value;
        }
        // Application code runs here: never under the monitor, and what it throws is the caller's.
        requireMonitorNotHeld("add a property whose value must be converted to text");
        return String.valueOf(value.toString());
    }

    // ---- lifetime

    /**
     * Starts a unit of work that has this one as its {@link #parent()}. The child is independent: it does not copy
     * this record's entries, it is handed to the same sink when it is closed, and it may be closed before or after
     * this record. Whoever creates a child closes it.
     *
     * @return the child, or {@link #disabled()} if this is the disabled record
     */
    @Override
    public MetricsRecord newChild() {
        if (sink == null) {
            return this;
        }
        return new MetricsRecord(sink, this, null, MetricsLayout.EMPTY, System.currentTimeMillis(), System.nanoTime());
    }

    /**
     * Ends the unit of work and hands the record to its sink, on the calling thread. Only the first call does
     * anything. What the sink throws is thrown from here.
     *
     * <p>Does nothing on a record opened with a key ({@link #open(MetricsSink, Object)}): such a record is on loan
     * and is closed by its owner.
     *
     * @throws IllegalStateException if the calling thread holds the record's monitor, since the sink would then be
     *         called with it held
     */
    @Override
    public void close() {
        if (sink != null && key == null && !closed) {
            deliver(true);
        }
    }

    /**
     * Ends a unit of work opened with {@link #open(MetricsSink, Object)}. Does nothing if {@code key} is not the
     * key the record was opened with.
     *
     * @throws IllegalStateException if the calling thread holds the record's monitor
     */
    public void close(Object key) {
        if (sink != null && key != null && key == this.key && !closed) {
            deliver(true);
        }
    }

    /** For {@link MetricsLayout#close}: the owner's close, which does not check that the monitor is not held. */
    void close(MetricsLayout owner) {
        if (sink != null && owner == key && !closed) {
            deliver(false);
        }
    }

    /**
     * @param check whether to refuse a caller that holds the monitor. The test is not cheap, so the owner of a
     *        layout's record, who closes one for every unit of work, promises instead.
     */
    private void deliver(boolean check) {
        // The sink must not run under the monitor, so a caller that holds it cannot be the one to deliver.
        boolean held = check && Thread.holdsLock(this);
        synchronized (this) {
            if (closed) {
                return;
            }
            if (held) {
                throw new IllegalStateException("The monitor of a MetricsRecord must not be held to close it");
            }
            endNanos = System.nanoTime();
            // Last: whoever reads this as true must find everything else written.
            closed = true;
        }
        sink.accept(this);
    }

    /**
     * Whether a value's text can be made later: only immutable values whose text is a pure function of the value
     * and is made by JDK code. Matched exactly. Addresses do not qualify: their text can change (a cached host
     * name) or come from application code (a path).
     */
    private static boolean isLazy(Class<?> type) {
        return type == String.class
                || type == Integer.class
                || type == Long.class
                || type == Boolean.class
                || type == Double.class
                || type == Float.class
                || type == Short.class
                || type == Byte.class
                || type == Character.class;
    }

    /** Sinks, visitors and {@code toString} of application values are never run with the monitor held. */
    private void requireMonitorNotHeld(String action) {
        if (Thread.holdsLock(this)) {
            throw new IllegalStateException("The monitor of a MetricsRecord must not be held to " + action);
        }
    }

    // ---- reading

    /** The record this one was made from with {@link #newChild()}, or null. */
    public MetricsRecord parent() {
        return parent;
    }

    /** The outermost ancestor: the record this one descends from that has no parent, or this record. */
    public MetricsRecord root() {
        MetricsRecord record = this;
        while (record.parent != null) {
            record = record.parent;
        }
        return record;
    }

    /** The wall-clock time at which the record was opened. */
    public Instant startTime() {
        return Instant.ofEpochMilli(startMillis);
    }

    /** {@link System#nanoTime()} as read when the record was opened, for timing against the same start. */
    public long startNanos() {
        return startNanos;
    }

    /** From open to close, or to now if the record is still open. Zero for the disabled record. */
    public Duration duration() {
        if (sink == null) {
            return Duration.ZERO;
        }
        long end = closed ? endNanos : System.nanoTime();
        return Duration.ofNanos(end - startNanos);
    }

    /** The value of a property as text, or null if it was not set. */
    public String property(String name) {
        if (sink == null) {
            return null;
        }
        int hash = name.hashCode();
        int position = layout.find(PROPERTY, hash, name);
        if (closed) {
            return propertyAt(position, hash, name);
        }
        synchronized (this) {
            return propertyAt(position, hash, name);
        }
    }

    /** The value of a property as text, or null if it was not set. */
    public String property(PropertyKey key) {
        if (sink == null) {
            return null;
        }
        int slot = layout.slot(key);
        if (closed) {
            return propertyAt(slot, key);
        }
        synchronized (this) {
            return propertyAt(slot, key);
        }
    }

    private String propertyAt(int position, int hash, String name) {
        if (position >= 0) {
            return fixedText(layout.slots[position]);
        }
        int index = indexOf(key(hash, PROPERTY), name);
        return index < 0 ? null : text(values, index);
    }

    private String propertyAt(int slot, PropertyKey key) {
        if (slot >= 0) {
            return fixedText(slot);
        }
        int index = lookup(key);
        return index < 0 ? null : text(values, index);
    }

    private String fixedText(int slot) {
        Object[] values = fixedValues;
        return values[slot] == null ? null : text(values, slot);
    }

    /** The total of a time, or null if it was not recorded. */
    public Duration time(String name) {
        if (sink == null) {
            return null;
        }
        int hash = name.hashCode();
        int position = layout.find(TIME, hash, name);
        if (closed) {
            return timeAt(position, hash, name);
        }
        synchronized (this) {
            return timeAt(position, hash, name);
        }
    }

    /** The total of a time, or null if it was not recorded. */
    public Duration time(TimeKey key) {
        if (sink == null) {
            return null;
        }
        int slot = layout.slot(key);
        if (closed) {
            return timeAt(slot, key);
        }
        synchronized (this) {
            return timeAt(slot, key);
        }
    }

    private Duration timeAt(int position, int hash, String name) {
        if (position >= 0) {
            int slot = layout.slots[position];
            return fixedSamples[slot] == 0 ? null : Duration.ofNanos(fixedSums[slot]);
        }
        int index = indexOf(key(hash, TIME), name);
        return index < 0 ? null : Duration.ofNanos(sums[index]);
    }

    private Duration timeAt(int slot, TimeKey key) {
        if (slot >= 0) {
            return fixedSamples[slot] == 0 ? null : Duration.ofNanos(fixedSums[slot]);
        }
        int index = lookup(key);
        return index < 0 ? null : Duration.ofNanos(sums[index]);
    }

    /** The total of a time in nanoseconds, or 0 if it was not recorded. Unlike {@link #time}, allocates nothing. */
    public long timeNanos(String name) {
        return sink == null ? 0 : total(TIME, name);
    }

    /** The total of a time in nanoseconds, or 0 if it was not recorded. Unlike {@link #time}, allocates nothing. */
    public long timeNanos(TimeKey key) {
        return sink == null ? 0 : total(key);
    }

    /** The sum of a count, or 0 if it was not recorded. */
    public double count(String name) {
        return sink == null ? 0 : Double.longBitsToDouble(total(COUNT, name));
    }

    /** The sum of a count, or 0 if it was not recorded. */
    public double count(CountKey key) {
        return sink == null ? 0 : Double.longBitsToDouble(total(key));
    }

    /**
     * The total of a count, a time or a level by name, or 0 if there is none: no nanoseconds, and the bits of 0.0.
     * An entry that is absent is told from one that holds this very value by its samples, never by the total.
     */
    private long total(int kind, String name) {
        int hash = name.hashCode();
        int position = layout.find(kind, hash, name);
        if (closed) {
            return totalAt(position, kind, hash, name);
        }
        synchronized (this) {
            return totalAt(position, kind, hash, name);
        }
    }

    private long totalAt(int position, int kind, int hash, String name) {
        if (position >= 0) {
            // A slot that was never written holds 0.
            return fixedSums[layout.slots[position]];
        }
        int index = indexOf(key(hash, kind), name);
        return index < 0 ? 0 : sums[index];
    }

    /** The total of a count, a time or a level by key, or 0 if there is none. */
    private long total(MetricKey key) {
        int slot = layout.slot(key);
        if (closed) {
            return totalAt(slot, key);
        }
        synchronized (this) {
            return totalAt(slot, key);
        }
    }

    private long totalAt(int slot, MetricKey key) {
        if (slot >= 0) {
            return fixedSums[slot];
        }
        int index = lookup(key);
        return index < 0 ? 0 : sums[index];
    }

    /**
     * One entry, with its number of samples and its unit.
     *
     * @param kind {@code Metric.Count.class}, {@code Metric.Time.class}, {@code Metric.Level.class} or
     *        {@code Metric.Property.class}
     * @return the entry, or null if there is none of that kind and name
     */
    public <M extends Metric> M find(Class<M> kind, String name) {
        Objects.requireNonNull(name, "name");
        int k;
        if (kind == Metric.Count.class) {
            k = COUNT;
        } else if (kind == Metric.Time.class) {
            k = TIME;
        } else if (kind == Metric.Level.class) {
            k = LEVEL;
        } else if (kind == Metric.Property.class) {
            k = PROPERTY;
        } else {
            throw new IllegalArgumentException("Not a kind of metric: " + kind);
        }
        if (sink == null) {
            return null;
        }
        int hash = name.hashCode();
        int position = layout.find(k, hash, name);
        if (closed) {
            return kind.cast(metricAt(position, k, hash, name));
        }
        synchronized (this) {
            return kind.cast(metricAt(position, k, hash, name));
        }
    }

    private Metric metricAt(int position, int kind, int hash, String name) {
        if (position >= 0) {
            return fixedMetric(layout.keys[position], layout.slots[position]);
        }
        int index = indexOf(key(hash, kind), name);
        return index < 0 ? null : metric(index);
    }

    /** The whole entry of a count, or null if it was not recorded. */
    public Metric.Count find(CountKey key) {
        return (Metric.Count) find((MetricKey) key);
    }

    /** The whole entry of a time, or null if it was not recorded. */
    public Metric.Time find(TimeKey key) {
        return (Metric.Time) find((MetricKey) key);
    }

    /** The whole entry of a level, or null if it was not recorded. */
    public Metric.Level find(LevelKey key) {
        return (Metric.Level) find((MetricKey) key);
    }

    /** The whole entry of a property, or null if it was not set. */
    public Metric.Property find(PropertyKey key) {
        return (Metric.Property) find((MetricKey) key);
    }

    private Metric find(MetricKey key) {
        if (sink == null) {
            return null;
        }
        int slot = layout.slot(key);
        if (closed) {
            return metricAt(slot, key);
        }
        synchronized (this) {
            return metricAt(slot, key);
        }
    }

    private Metric metricAt(int slot, MetricKey key) {
        if (slot >= 0) {
            return fixedMetric(key, slot);
        }
        int index = lookup(key);
        return index < 0 ? null : metric(index);
    }

    /**
     * Visits every entry: first those of the record's {@link MetricsLayout}, if it was opened by one, in the
     * order of the layout, then the others in the order they were first written. A closed record is walked as it
     * is: the walk allocates nothing, except the text of a number recorded as a property, the first time it is
     * read. An open record is copied first, and the visitor sees the entries as they were at that moment.
     *
     * <p>The visitor is not called with the record's monitor held, so the caller must not hold it either. That
     * is checked while the record is open; on a closed record, where a sink does its walk, it is the caller's
     * to observe.
     *
     * @throws IllegalStateException if the record is open and the calling thread holds its monitor
     */
    public void forEach(MetricsVisitor visitor) {
        Objects.requireNonNull(visitor, "visitor");
        if (sink == null) {
            return;
        }
        if (closed) {
            // Nothing changes these any more, except a lazy value being replaced by its text.
            visit(visitor, fixedValues, fixedSums, fixedSamples, fixedMoreSamples, size, ids, values, sums, info);
            return;
        }
        requireMonitorNotHeld("visit it");
        Object[] fixedValues;
        long[] fixedSums;
        byte[] fixedSamples;
        int[] fixedMoreSamples;
        int n;
        Object[] ids = null;
        Object[] values = null;
        long[] sums = null;
        long[] info = null;
        synchronized (this) {
            fixedValues = this.fixedValues == null ? null : this.fixedValues.clone();
            fixedSums = this.fixedSums == null ? null : this.fixedSums.clone();
            fixedSamples = this.fixedSamples == null ? null : this.fixedSamples.clone();
            fixedMoreSamples = this.fixedMoreSamples == null ? null : this.fixedMoreSamples.clone();
            n = size;
            if (n != 0) {
                ids = Arrays.copyOf(this.ids, n);
                values = this.values == null ? null : Arrays.copyOf(this.values, n);
                sums = Arrays.copyOf(this.sums, n);
                info = Arrays.copyOf(this.info, n);
            }
        }
        visit(visitor, fixedValues, fixedSums, fixedSamples, fixedMoreSamples, n, ids, values, sums, info);
    }

    private void visit(
            MetricsVisitor visitor,
            Object[] fixedValues,
            long[] fixedSums,
            byte[] fixedSamples,
            int[] fixedMoreSamples,
            int n,
            Object[] ids,
            Object[] values,
            long[] sums,
            long[] info
    ) {
        MetricKey[] keys = layout.keys;
        int[] slots = layout.slots;
        for (int i = 0; i < keys.length; i++) {
            MetricKey key = keys[i];
            int slot = slots[i];
            if (key.kind == PROPERTY) {
                if (fixedValues[slot] != null) {
                    visitor.property(key.name, text(fixedValues, slot));
                }
                continue;
            }
            int samples = fixedSamples[slot] & 0xFF;
            if (samples == 0) {
                continue;
            }
            if (samples == MANY_SAMPLES) {
                samples = fixedMoreSamples[slot];
            }
            switch (key.kind) {
                case COUNT -> visitor.count(key.name, Double.longBitsToDouble(fixedSums[slot]), samples, key.unit);
                case TIME -> visitor.time(key.name, fixedSums[slot], samples);
                default -> visitor.level(key.name, Double.longBitsToDouble(fixedSums[slot]), samples, key.unit);
            }
        }
        for (int i = 0; i < n; i++) {
            long e = info[i];
            String name = name(ids[i]);
            switch (kind(e)) {
                case COUNT -> visitor.count(name, Double.longBitsToDouble(sums[i]), samples(e), unit(e));
                case TIME -> visitor.time(name, sums[i], samples(e));
                case LEVEL -> visitor.level(name, Double.longBitsToDouble(sums[i]), samples(e), unit(e));
                default -> visitor.property(name, text(values, i));
            }
        }
    }

    /** A copy of the entries, in the order {@link #forEach} visits them. */
    public List<Metric> metrics() {
        if (sink == null) {
            return List.of();
        }
        if (closed) {
            return snapshot();
        }
        synchronized (this) {
            return snapshot();
        }
    }

    private List<Metric> snapshot() {
        MetricKey[] keys = layout.keys;
        var result = new ArrayList<Metric>(keys.length + size);
        for (int i = 0; i < keys.length; i++) {
            Metric metric = fixedMetric(keys[i], layout.slots[i]);
            if (metric != null) {
                result.add(metric);
            }
        }
        for (int i = 0; i < size; i++) {
            result.add(metric(i));
        }
        return List.copyOf(result);
    }

    @Override
    public String toString() {
        if (sink == null) {
            return "MetricsRecord[disabled]";
        }
        var result = new StringBuilder("MetricsRecord[").append(closed ? "closed" : "open");
        for (Metric metric : metrics()) {
            result.append(", ").append(metric.name()).append('=');
            switch (metric) {
                case Metric.Property property -> result.append(property.value());
                case Metric.Time time -> result.append(time.total().toNanos()).append("ns");
                case Metric.Count count -> result.append(count.sum());
                case Metric.Level level -> result.append(level.sum());
            }
        }
        return result.append(']').toString();
    }

    // ---- storage; every method below is called with the monitor held, or on a closed record

    /**
     * Adds to a count, a time or a level by name.
     *
     * @param value nanoseconds for a time, the bits of a double for a count or a level
     */
    private void add(int kind, String name, long value, MetricUnit unit, int samples) {
        int hash = name.hashCode();
        int unitOrdinal = unit.ordinal();
        if (samples < 1) {
            throw new IllegalArgumentException("samples must be at least 1: " + samples);
        }
        int position = layout.find(kind, hash, name);
        long key = key(hash, kind);
        synchronized (this) {
            if (closed) {
                return;
            }
            if (position >= 0) {
                MetricKey fixed = layout.keys[position];
                if (fixed.unit != unit) {
                    throw differentUnit(name, fixed.unit, unit);
                }
                addFixed(layout.slots[position], fixed, value, samples);
                return;
            }
            int index = indexOf(key, name);
            if (index < 0) {
                // A new slot holds 0, which is also the bits of 0.0.
                index = append(name, key | unitOrdinal);
            } else if ((info[index] & UNIT_MASK) != unitOrdinal) {
                throw differentUnit(name, unit(info[index]), unit);
            }
            accumulate(index, kind, name, value, samples);
        }
    }

    /** Adds to a count, a time or a level by key. */
    private void add(MetricKey key, long value, int samples) {
        if (samples < 1) {
            throw new IllegalArgumentException("samples must be at least 1: " + samples);
        }
        int slot = layout.slot(key);
        synchronized (this) {
            if (closed) {
                return;
            }
            if (slot >= 0) {
                addFixed(slot, key, value, samples);
                return;
            }
            int index = indexOf(key);
            if (index < 0) {
                index = append(key, key.entry);
            } else if ((info[index] & UNIT_MASK) != (key.entry & UNIT_MASK)) {
                // The entry was made by name, in another unit.
                throw differentUnit(key.name, unit(info[index]), key.unit);
            }
            accumulate(index, key.kind, key.name, value, samples);
        }
    }

    private static IllegalArgumentException differentUnit(String name, MetricUnit recorded, MetricUnit unit) {
        return new IllegalArgumentException(name + " was recorded in " + recorded
                + " and cannot also be recorded in " + unit);
    }

    /** Adds to an entry outside the layout. */
    private void accumulate(int index, int kind, String name, long value, int samples) {
        // Nothing is changed unless both the sum and the number of samples can be: one without the other
        // would be a different mean.
        long e = info[index];
        long total = (long) samples(e) + samples;
        if (total > Integer.MAX_VALUE) {
            throw new ArithmeticException(name + " has too many samples");
        }
        sums[index] = sum(kind, sums[index], value);
        info[index] = (e & ~SAMPLES_MASK) | (total << SAMPLES_SHIFT);
    }

    /** Adds to an entry of the layout. Changes only that entry's own elements. */
    private void addFixed(int slot, MetricKey key, long value, int samples) {
        int count = fixedSamples[slot] & 0xFF;
        long total = (count == MANY_SAMPLES ? (long) fixedMoreSamples[slot] : count) + samples;
        if (total > Integer.MAX_VALUE) {
            throw new ArithmeticException(key.name + " has too many samples");
        }
        fixedSums[slot] = sum(key.kind, fixedSums[slot], value);
        if (total < MANY_SAMPLES) {
            fixedSamples[slot] = (byte) total;
        } else {
            if (fixedMoreSamples == null) {
                fixedMoreSamples = new int[fixedSamples.length];
            }
            fixedMoreSamples[slot] = (int) total;
            fixedSamples[slot] = (byte) MANY_SAMPLES;
        }
    }

    private static long sum(int kind, long sum, long value) {
        return kind == TIME
                ? Math.addExact(sum, value)
                : Double.doubleToRawLongBits(Double.longBitsToDouble(sum) + Double.longBitsToDouble(value));
    }

    static long key(int hash, int kind) {
        return ((long) hash << HASH_SHIFT) | ((long) kind << KIND_SHIFT);
    }

    /** The entry of this kind and name outside the layout, or -1. */
    private int indexOf(long key, String name) {
        long[] info = this.info;
        Object[] ids = this.ids;
        for (int i = 0, n = size; i < n; i++) {
            if ((info[i] & KEY_MASK) == key && name(ids[i]).equals(name)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * The entry of a key outside the layout, or -1, for a write. An entry that was made by name is found by name,
     * and from then on holds the key, so that it is found by reference.
     */
    private int indexOf(MetricKey key) {
        Object[] ids = this.ids;
        int n = size;
        for (int i = 0; i < n; i++) {
            if (ids[i] == key) {
                return i;
            }
        }
        if (n != 0) {
            int index = indexOf(key.entry & KEY_MASK, key.name);
            if (index >= 0) {
                ids[index] = key;
            }
            return index;
        }
        return -1;
    }

    /** The entry of a key outside the layout, or -1, for a read: changes nothing. */
    private int lookup(MetricKey key) {
        Object[] ids = this.ids;
        for (int i = 0, n = size; i < n; i++) {
            if (ids[i] == key) {
                return i;
            }
        }
        return size == 0 ? -1 : indexOf(key.entry & KEY_MASK, key.name);
    }

    /** The name of an entry that was first written with {@code id}: a name, or a key. */
    private static String name(Object id) {
        return id.getClass() == String.class ? (String) id : ((MetricKey) id).name;
    }

    /**
     * @param id the name or the key the entry is written with
     */
    private int append(Object id, long entry) {
        int index = size;
        if (ids == null) {
            ids = new Object[INITIAL_CAPACITY];
            sums = new long[INITIAL_CAPACITY];
            info = new long[INITIAL_CAPACITY];
        } else if (index == ids.length) {
            // From 8 straight to 32: a record that outgrows the first is likely one that holds a whole unit of
            // work by name, and should not be copied three times on the way.
            int capacity = Math.max(index * 2, 32);
            ids = Arrays.copyOf(ids, capacity);
            sums = Arrays.copyOf(sums, capacity);
            info = Arrays.copyOf(info, capacity);
            if (values != null) {
                values = Arrays.copyOf(values, capacity);
            }
        }
        ids[index] = id;
        info[index] = entry;
        size = index + 1;
        return index;
    }

    private void setValue(int index, Object value) {
        if (values == null) {
            values = new Object[ids.length];
        }
        values[index] = value;
    }

    private static int kind(long entry) {
        return (int) ((entry & KIND_MASK) >>> KIND_SHIFT);
    }

    private static int samples(long entry) {
        return (int) ((entry & SAMPLES_MASK) >>> SAMPLES_SHIFT);
    }

    private static MetricUnit unit(long entry) {
        return UNITS[(int) (entry & UNIT_MASK)];
    }

    /**
     * The text of a property. A lazy value is replaced by its text once made. Lazy values are only boxed
     * primitives (see {@link #isLazy}), so this runs no application code. On a closed record this store is the
     * only change to the arrays and may be made without the monitor: a reader sees the immutable value or an equal
     * string, and two threads doing it at once store equal strings.
     */
    private static String text(Object[] values, int index) {
        Object value = values[index];
        if (value instanceof String s) {
            return s;
        }
        String text = String.valueOf(value);
        values[index] = text;
        return text;
    }

    /** An entry outside the layout. */
    private Metric metric(int index) {
        long e = info[index];
        String name = name(ids[index]);
        return switch (kind(e)) {
            case COUNT -> new Metric.Count(name, Double.longBitsToDouble(sums[index]), samples(e), unit(e));
            case TIME -> new Metric.Time(name, Duration.ofNanos(sums[index]), samples(e));
            case LEVEL -> new Metric.Level(name, Double.longBitsToDouble(sums[index]), samples(e), unit(e));
            default -> new Metric.Property(name, text(values, index));
        };
    }

    /** An entry of the layout, or null if it is absent. */
    private Metric fixedMetric(MetricKey key, int slot) {
        if (key.kind == PROPERTY) {
            return fixedValues[slot] == null ? null : new Metric.Property(key.name, text(fixedValues, slot));
        }
        int samples = fixedSamples[slot] & 0xFF;
        if (samples == 0) {
            return null;
        }
        if (samples == MANY_SAMPLES) {
            samples = fixedMoreSamples[slot];
        }
        long sum = fixedSums[slot];
        return switch (key.kind) {
            case COUNT -> new Metric.Count(key.name, Double.longBitsToDouble(sum), samples, key.unit);
            case TIME -> new Metric.Time(key.name, Duration.ofNanos(sum), samples);
            default -> new Metric.Level(key.name, Double.longBitsToDouble(sum), samples, key.unit);
        };
    }

    /**
     * Times a piece of work; made by {@link MetricsRecord#startTimer}. Closing it adds the elapsed time to the
     * record, once. Use it from one thread.
     */
    public static final class Timer implements MetricsTimer {
        private final MetricsRecord record;
        /** The name or the {@link TimeKey} to add the time to. */
        private final Object id;
        private final long startNanos;
        private boolean stopped;

        private Timer(MetricsRecord record, Object id, long startNanos) {
            this.record = record;
            this.id = id;
            this.startNanos = startNanos;
        }

        @Override
        public void close() {
            if (record != null && !stopped) {
                stopped = true;
                long nanos = System.nanoTime() - startNanos;
                if (id instanceof TimeKey key) {
                    record.addTimeNanos(key, nanos);
                } else {
                    record.addTimeNanos((String) id, nanos);
                }
            }
        }
    }
}
