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
 * takes part in the work and handed to a {@link MetricsSink} when the work ends.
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
 * <h2>Threads</h2>
 * Every method may be called from any thread. Writes and reads lock the record's monitor; a caller making many
 * additions at once may hold the monitor around them ({@code synchronized (record)}) to acquire it once. Neither
 * the sink nor a visitor is called with the monitor held, and a record must not be closed while holding it.
 *
 * <h2>Children</h2>
 * {@link #newChild()} starts a unit of work of its own, for a part of the work that should be reported separately
 * or that outlives its parent. It is delivered to the sink when it is closed itself.
 */
public final class MetricsRecord implements AutoCloseable {

    private static final MetricsRecord DISABLED = new MetricsRecord(null, null, null, 0, 0);
    private static final Timer NO_TIMER = new Timer(null, null, 0);

    private static final int COUNT = 0;
    private static final int TIME = 1;
    private static final int LEVEL = 2;
    private static final int PROPERTY = 3;

    // One long per entry: 25 bits of the name's hash (a filter before String.equals), 31 bits of samples, 2 of
    // kind and 6 of unit.
    private static final int KIND_SHIFT = 6;
    private static final int SAMPLES_SHIFT = 8;
    private static final int HASH_SHIFT = 39;
    private static final long UNIT_MASK = 0x3F;
    private static final long KIND_MASK = 0x3L << KIND_SHIFT;
    private static final long SAMPLES_MASK = (long) Integer.MAX_VALUE << SAMPLES_SHIFT;
    private static final long KEY_MASK = (-1L << HASH_SHIFT) | KIND_MASK;

    private static final MetricUnit[] UNITS = MetricUnit.values();
    private static final int INITIAL_CAPACITY = 32;

    /** Null for the disabled record. */
    private final MetricsSink sink;
    private final MetricsRecord parent;
    /** If not null, only {@link #close(Object)} with this key closes the record. */
    private final Object key;
    private final long startMillis;
    private final long startNanos;

    /**
     * Written once, under the monitor. Volatile so that a write to a closed record can be dropped before anything
     * about it is looked at, without taking the monitor; the disabled record never reads it.
     */
    private volatile boolean closed;

    // Everything below is guarded by the monitor.
    private long endNanos;
    private int size;
    private String[] names;
    private Object[] values;
    /** The total of a time in nanoseconds, or the bits of the sum of a count or a level. */
    private long[] sums;
    private long[] info;

    private MetricsRecord(MetricsSink sink, MetricsRecord parent, Object key, long startMillis, long startNanos) {
        this.sink = sink;
        this.parent = parent;
        this.key = key;
        this.startMillis = startMillis;
        this.startNanos = startNanos;
        this.closed = sink == null;
    }

    /**
     * Opens a record. It is handed to {@code sink} when it is closed.
     */
    public static MetricsRecord open(MetricsSink sink) {
        Objects.requireNonNull(sink, "sink");
        return new MetricsRecord(sink, null, null, System.currentTimeMillis(), System.nanoTime());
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
        return new MetricsRecord(sink, null, key, System.currentTimeMillis(), System.nanoTime());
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
    public boolean isEnabled() {
        return sink != null;
    }

    /** Whether writes are still accepted: true from {@link #open} until {@link #close}. */
    public boolean isOpen() {
        return sink != null && !closed;
    }

    // ---- counts

    /** Adds to a count of things that happened. */
    public void addCount(String name, double value) {
        if (sink != null && !closed) {
            add(COUNT, name, Double.doubleToRawLongBits(value), MetricUnit.ONE, 1);
        }
    }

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
    public void addCount(String name, double sum, MetricUnit unit, int samples) {
        if (sink != null && !closed) {
            add(COUNT, name, Double.doubleToRawLongBits(sum), unit, samples);
        }
    }

    // ---- times

    /** Adds how long something took. */
    public void addTime(String name, Duration time) {
        if (sink != null && !closed) {
            add(TIME, name, time.toNanos(), MetricUnit.NANOSECONDS, 1);
        }
    }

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
    public void addTimeNanos(String name, long totalNanos, int samples) {
        if (sink != null && !closed) {
            add(TIME, name, totalNanos, MetricUnit.NANOSECONDS, samples);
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
    public Timer startTimer(String name) {
        if (sink == null || closed) {
            return NO_TIMER;
        }
        return new Timer(this, Objects.requireNonNull(name, "name"), System.nanoTime());
    }

    // ---- levels

    /** Adds a sample of a value that goes up and down, such as a queue depth. */
    public void addLevel(String name, double value) {
        if (sink != null && !closed) {
            add(LEVEL, name, Double.doubleToRawLongBits(value), MetricUnit.ONE, 1);
        }
    }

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
    public void addLevel(String name, double sum, MetricUnit unit, int samples) {
        if (sink != null && !closed) {
            add(LEVEL, name, Double.doubleToRawLongBits(sum), unit, samples);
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
    public void addProperty(String name, Object value) {
        if (sink == null || closed || value == null) {
            return;
        }
        if (!isLazy(value.getClass())) {
            // Application code runs here: never under the monitor, and what it throws is the caller's.
            requireMonitorNotHeld("add a property whose value must be converted to text");
            value = String.valueOf(value.toString());
        }
        int hash = name.hashCode();
        long key = key(hash, PROPERTY);
        synchronized (this) {
            if (closed) {
                return;
            }
            int index = indexOf(key, name);
            if (index < 0) {
                index = append(name, key);
            }
            values[index] = value;
        }
    }

    // ---- lifetime

    /**
     * Starts a unit of work that has this one as its {@link #parent()}. The child is independent: it does not copy
     * this record's entries, it is handed to the same sink when it is closed, and it may be closed before or after
     * this record. Whoever creates a child closes it.
     *
     * @return the child, or {@link #disabled()} if this is the disabled record
     */
    public MetricsRecord newChild() {
        if (sink == null) {
            return this;
        }
        return new MetricsRecord(sink, this, null, System.currentTimeMillis(), System.nanoTime());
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
        if (sink != null && key == null) {
            deliver();
        }
    }

    /**
     * Ends a unit of work opened with {@link #open(MetricsSink, Object)}. Does nothing if {@code key} is not the
     * key the record was opened with.
     *
     * @throws IllegalStateException if the calling thread holds the record's monitor
     */
    public void close(Object key) {
        if (sink != null && key != null && key == this.key) {
            deliver();
        }
    }

    private void deliver() {
        // The sink must not run under the monitor, so a caller that holds it cannot be the one to deliver.
        boolean held = Thread.holdsLock(this);
        synchronized (this) {
            if (closed) {
                return;
            }
            if (held) {
                throw new IllegalStateException("The monitor of a MetricsRecord must not be held to close it");
            }
            closed = true;
            endNanos = System.nanoTime();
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
        long end;
        synchronized (this) {
            end = closed ? endNanos : System.nanoTime();
        }
        return Duration.ofNanos(end - startNanos);
    }

    /** The value of a property as text, or null if it was not set. */
    public String property(String name) {
        if (sink == null) {
            return null;
        }
        synchronized (this) {
            int index = indexOf(key(name.hashCode(), PROPERTY), name);
            return index < 0 ? null : text(values, index);
        }
    }

    /** The total of a time, or null if it was not recorded. */
    public Duration time(String name) {
        if (sink == null) {
            return null;
        }
        synchronized (this) {
            int index = indexOf(key(name.hashCode(), TIME), name);
            return index < 0 ? null : Duration.ofNanos(sums[index]);
        }
    }

    /** The sum of a count, or 0 if it was not recorded. */
    public double count(String name) {
        if (sink == null) {
            return 0;
        }
        synchronized (this) {
            int index = indexOf(key(name.hashCode(), COUNT), name);
            return index < 0 ? 0 : Double.longBitsToDouble(sums[index]);
        }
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
        synchronized (this) {
            int index = indexOf(key(name.hashCode(), k), name);
            return index < 0 ? null : kind.cast(metric(index));
        }
    }

    /**
     * Visits every entry in the order it was first written. The visitor is not called with the record's monitor
     * held. A closed record is walked as it is: the walk allocates nothing, except the text of a number recorded
     * as a property, the first time it is read. An open record is copied first, and the visitor sees the entries
     * as they were at that moment.
     *
     * @throws IllegalStateException if the calling thread holds the record's monitor
     */
    public void forEach(MetricsVisitor visitor) {
        Objects.requireNonNull(visitor, "visitor");
        if (sink == null) {
            return;
        }
        requireMonitorNotHeld("visit it");
        int n;
        String[] names;
        Object[] values;
        long[] sums;
        long[] info;
        synchronized (this) {
            n = size;
            if (n == 0) {
                return;
            }
            if (closed) {
                // Nothing changes these any more, except a lazy value being replaced by its text.
                names = this.names;
                values = this.values;
                sums = this.sums;
                info = this.info;
            } else {
                names = Arrays.copyOf(this.names, n);
                values = Arrays.copyOf(this.values, n);
                sums = Arrays.copyOf(this.sums, n);
                info = Arrays.copyOf(this.info, n);
            }
        }
        for (int i = 0; i < n; i++) {
            long e = info[i];
            String name = names[i];
            switch (kind(e)) {
                case COUNT -> visitor.count(name, Double.longBitsToDouble(sums[i]), samples(e), unit(e));
                case TIME -> visitor.time(name, sums[i], samples(e));
                case LEVEL -> visitor.level(name, Double.longBitsToDouble(sums[i]), samples(e), unit(e));
                default -> visitor.property(name, text(values, i));
            }
        }
    }

    /** A copy of the entries, in the order they were first written. */
    public List<Metric> metrics() {
        if (sink == null) {
            return List.of();
        }
        synchronized (this) {
            var result = new ArrayList<Metric>(size);
            for (int i = 0; i < size; i++) {
                result.add(metric(i));
            }
            return List.copyOf(result);
        }
    }

    @Override
    public String toString() {
        if (sink == null) {
            return "MetricsRecord[disabled]";
        }
        synchronized (this) {
            var result = new StringBuilder("MetricsRecord[").append(closed ? "closed" : "open");
            for (int i = 0; i < size; i++) {
                result.append(", ").append(names[i]).append('=');
                switch (kind(info[i])) {
                    case PROPERTY -> result.append(text(values, i));
                    case TIME -> result.append(sums[i]).append("ns");
                    default -> result.append(Double.longBitsToDouble(sums[i]));
                }
            }
            return result.append(']').toString();
        }
    }

    // ---- storage; every method below is called with the monitor held

    /**
     * @param value nanoseconds for a time, the bits of a double for a count or a level
     */
    private void add(int kind, String name, long value, MetricUnit unit, int samples) {
        int hash = name.hashCode();
        int unitOrdinal = unit.ordinal();
        if (samples < 1) {
            throw new IllegalArgumentException("samples must be at least 1: " + samples);
        }
        long key = key(hash, kind);
        synchronized (this) {
            if (closed) {
                return;
            }
            int index = indexOf(key, name);
            if (index < 0) {
                // A new slot holds 0, which is also the bits of 0.0.
                index = append(name, key | unitOrdinal);
            } else if ((info[index] & UNIT_MASK) != unitOrdinal) {
                throw new IllegalArgumentException(name + " was recorded in " + unit(info[index])
                        + " and cannot also be recorded in " + unit);
            }
            // Nothing is changed unless both the sum and the number of samples can be: one without the other
            // would be a different mean.
            long e = info[index];
            long total = (long) samples(e) + samples;
            if (total > Integer.MAX_VALUE) {
                throw new ArithmeticException(name + " has too many samples");
            }
            sums[index] = kind == TIME
                    ? Math.addExact(sums[index], value)
                    : Double.doubleToRawLongBits(
                            Double.longBitsToDouble(sums[index]) + Double.longBitsToDouble(value));
            info[index] = (e & ~SAMPLES_MASK) | (total << SAMPLES_SHIFT);
        }
    }

    private static long key(int hash, int kind) {
        return ((long) hash << HASH_SHIFT) | ((long) kind << KIND_SHIFT);
    }

    private int indexOf(long key, String name) {
        long[] info = this.info;
        for (int i = 0, n = size; i < n; i++) {
            if ((info[i] & KEY_MASK) == key && names[i].equals(name)) {
                return i;
            }
        }
        return -1;
    }

    private int append(String name, long entry) {
        int index = size;
        if (names == null) {
            names = new String[INITIAL_CAPACITY];
            values = new Object[INITIAL_CAPACITY];
            sums = new long[INITIAL_CAPACITY];
            info = new long[INITIAL_CAPACITY];
        } else if (index == names.length) {
            int capacity = index * 2;
            names = Arrays.copyOf(names, capacity);
            values = Arrays.copyOf(values, capacity);
            sums = Arrays.copyOf(sums, capacity);
            info = Arrays.copyOf(info, capacity);
        }
        names[index] = name;
        info[index] = entry;
        size = index + 1;
        return index;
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

    private Metric metric(int index) {
        long e = info[index];
        String name = names[index];
        return switch (kind(e)) {
            case COUNT -> new Metric.Count(name, Double.longBitsToDouble(sums[index]), samples(e), unit(e));
            case TIME -> new Metric.Time(name, Duration.ofNanos(sums[index]), samples(e));
            case LEVEL -> new Metric.Level(name, Double.longBitsToDouble(sums[index]), samples(e), unit(e));
            default -> new Metric.Property(name, text(values, index));
        };
    }

    /**
     * Times a piece of work; made by {@link MetricsRecord#startTimer}. Closing it adds the elapsed time to the
     * record, once. Use it from one thread.
     */
    public static final class Timer implements AutoCloseable {
        private final MetricsRecord record;
        private final String name;
        private final long startNanos;
        private boolean stopped;

        private Timer(MetricsRecord record, String name, long startNanos) {
            this.record = record;
            this.name = name;
            this.startNanos = startNanos;
        }

        @Override
        public void close() {
            if (record != null && !stopped) {
                stopped = true;
                record.addTimeNanos(name, System.nanoTime() - startNanos);
            }
        }
    }
}
