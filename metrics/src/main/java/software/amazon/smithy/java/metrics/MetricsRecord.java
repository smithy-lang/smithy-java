/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.lang.ref.Reference;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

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
 * A kind and a name identify an entry, within a group (see Children below; everything is in the default group
 * unless a child was made with another). Adding a count, a time or a level to an entry that exists adds to its
 * sum and to its number of samples. Adding a property replaces its value.
 *
 * <p>Sums of counts and levels are doubles. Totals of times are exact, in nanoseconds. An addition that an entry
 * cannot hold is refused with an exception and leaves the entry as it was: a second unit for the same entry
 * ({@code IllegalArgumentException}), more than {@code Integer.MAX_VALUE} samples, or a total time beyond the
 * range of a {@code long} ({@code ArithmeticException}).
 *
 * <h2>Disabled and closed records</h2>
 * {@link #disabled()} is the record to use when nobody listens. Every method of it that writes returns at once:
 * nothing is stored, allocated or timed, and arguments are not looked at; its children and units of work are
 * itself. A record that has been closed ignores writes in the same way, so a thread that outlives the unit of work may keep its reference and is not failed for using it. (A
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
 * held, and neither a record nor a child of it may be closed while holding it. A record that has been delivered
 * no longer changes and is read without locking.
 *
 * <h2>Children</h2>
 * {@link #newChild()} gives another writer for this record, with a close of its own, for a part of the work that
 * is done somewhere else or ends at another time. What a child writes adds to the record's entries: a count
 * added through a child is the record's count. A child made with {@link #newChild(MetricsGroup)} writes to the
 * entries of its group, which the record keeps apart and a sink reads with {@link #groups()}.
 *
 * <p>The record goes to its sink when it and every child have been closed, on the thread that makes the last of
 * those closes. A child that is never closed does not keep the record for good: when the record itself is closed
 * with a child open, a deadline is set, a grace period away ({@link MetricsLayout#childGrace}, five seconds
 * unless set). If the deadline comes before the last child's close, the record is delivered as it is, and says
 * so with {@link #isComplete()}; if the close comes first, the record is delivered whole.
 *
 * <p>A child that was dropped without a close is also looked for by itself, and so is a record that was opened
 * with {@link #open} or {@link #newUnitOfWork()}: when the garbage collector finds one, {@link MetricsSink#leaked}
 * says where it was made, also while the record is still open. A sample of them is watched, 10 a second unless
 * {@code -Dsmithy.java.metrics.leakSampling} says otherwise. This changes nothing about the delivery.
 *
 * <p>Work that goes on after the record has ended is not a child. {@link #newUnitOfWork()} starts a record of
 * its own for it.
 */
public final class MetricsRecord implements MetricsWriter {

    private static final MetricsRecord DISABLED = new MetricsRecord(null, null, null, MetricsLayout.EMPTY, 0, 0);
    /** The key of the object that keeps a group's entries: it is not a writer's and nothing closes it. */
    private static final Object STORAGE = new Object();

    /** The owner's writer accepts writes. */
    private static final byte OPEN = 0;
    /** The owner has closed the record and children are still open: they write, the owner's writer does not. */
    private static final byte ENDED = 1;
    /** Nothing changes any more: the sink has been called, or is about to be. */
    private static final byte DELIVERED = 2;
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
     * {@link #OPEN}, {@link #ENDED} or {@link #DELIVERED}. Written under the monitor, and to {@code DELIVERED}
     * after everything else that is written to the record. Volatile so that a write through a writer that has
     * ended can be dropped before anything about it is looked at, without taking the monitor, and so that
     * whoever has read {@code DELIVERED} sees the whole record; the disabled record never reads it.
     */
    private volatile byte state;
    private long endNanos;
    /** The record's children and groups; null until the first child is made. Guarded by the monitor. */
    private Parts parts;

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
        this.state = sink == null ? DELIVERED : OPEN;
    }

    /**
     * Opens a record. It is handed to {@code sink} when it has been closed and has no child open.
     */
    public static MetricsRecord open(MetricsSink sink) {
        Objects.requireNonNull(sink, "sink");
        return tracked(
                new MetricsRecord(sink,
                        null,
                        null,
                        MetricsLayout.EMPTY,
                        System.currentTimeMillis(),
                        System.nanoTime()));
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
        return tracked(
                new MetricsRecord(sink, null, key, MetricsLayout.EMPTY, System.currentTimeMillis(), System.nanoTime()));
    }

    /** A record that whoever opened it has to close: it may be one of those that are watched for a close. */
    private static MetricsRecord tracked(MetricsRecord record) {
        if (LeakDetector.sample()) {
            record.watch();
        }
        return record;
    }

    private void watch() {
        LeakDetector.Tracker tracker = null;
        try {
            tracker = LeakDetector.tracker(this, false, sink);
            synchronized (this) {
                parts = new Parts(this);
                parts.own = tracker;
            }
            LeakDetector.watch(tracker);
        } catch (Throwable t) {
            // Out of memory, say. The record is as good without it.
            if (tracker != null) {
                tracker.cancel();
            }
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    /**
     * For {@link MetricsLayout#open}: the layout is also the key that closes the record. Such a record is not
     * watched for a close: its owner opens one for every unit of work, and answers for closing it.
     */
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

    /**
     * Whether the record's own writer still accepts writes: true from {@link #open} until its owner closes it.
     * A record that has been closed while a child is open is not open, and not delivered yet.
     */
    public boolean isOpen() {
        return sink != null && state == OPEN;
    }

    // ---- counts

    /** Adds to a count of things that happened. */
    @Override
    public void addCount(String name, double value) {
        if (sink != null && state == OPEN) {
            add(COUNT, name, Double.doubleToRawLongBits(value), MetricUnit.ONE, 1);
        }
    }

    @Override
    public void addCount(String name, double value, MetricUnit unit) {
        if (sink != null && state == OPEN) {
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
        if (sink != null && state == OPEN) {
            add(COUNT, name, Double.doubleToRawLongBits(sum), unit, samples);
        }
    }

    /** Adds to a count of things that happened, in the unit of the key. */
    @Override
    public void addCount(CountKey key, double value) {
        if (sink != null && state == OPEN) {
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
        if (sink != null && state == OPEN) {
            add(key, Double.doubleToRawLongBits(sum), samples);
        }
    }

    // ---- times

    /** Adds how long something took. */
    @Override
    public void addTime(String name, Duration time) {
        if (sink != null && state == OPEN) {
            add(TIME, name, time.toNanos(), MetricUnit.NANOSECONDS, 1);
        }
    }

    @Override
    public void addTimeNanos(String name, long nanos) {
        if (sink != null && state == OPEN) {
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
        if (sink != null && state == OPEN) {
            add(TIME, name, totalNanos, MetricUnit.NANOSECONDS, samples);
        }
    }

    /** Adds how long something took. */
    @Override
    public void addTime(TimeKey key, Duration time) {
        if (sink != null && state == OPEN) {
            add(key, time.toNanos(), 1);
        }
    }

    @Override
    public void addTimeNanos(TimeKey key, long nanos) {
        if (sink != null && state == OPEN) {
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
        if (sink != null && state == OPEN) {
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
        if (sink == null || state != OPEN) {
            return NO_TIMER;
        }
        return new Timer(this, Objects.requireNonNull(name, "name"), System.nanoTime());
    }

    /** Starts timing. Closing the timer adds the elapsed time to the entry of {@code key}. */
    @Override
    public Timer startTimer(TimeKey key) {
        if (sink == null || state != OPEN) {
            return NO_TIMER;
        }
        return new Timer(this, Objects.requireNonNull(key, "key"), System.nanoTime());
    }

    // ---- levels

    /** Adds a sample of a value that goes up and down, such as a queue depth. */
    @Override
    public void addLevel(String name, double value) {
        if (sink != null && state == OPEN) {
            add(LEVEL, name, Double.doubleToRawLongBits(value), MetricUnit.ONE, 1);
        }
    }

    @Override
    public void addLevel(String name, double value, MetricUnit unit) {
        if (sink != null && state == OPEN) {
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
        if (sink != null && state == OPEN) {
            add(LEVEL, name, Double.doubleToRawLongBits(sum), unit, samples);
        }
    }

    /** Adds a sample of a value that goes up and down, in the unit of the key. */
    @Override
    public void addLevel(LevelKey key, double value) {
        if (sink != null && state == OPEN) {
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
        if (sink != null && state == OPEN) {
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
        if (sink == null || state != OPEN || value == null) {
            return;
        }
        value = storable(value);
        int hash = name.hashCode();
        int position = layout.find(PROPERTY, hash, name);
        synchronized (this) {
            if (state == DELIVERED) {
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
     * For a child: sets a property to a value that {@link #storable} has passed. The same as the second half
     * of {@link #addProperty(String, Object)}, which is kept in one piece as it was before there were children.
     */
    void put(String name, Object value) {
        int hash = name.hashCode();
        int position = layout.find(PROPERTY, hash, name);
        synchronized (this) {
            if (state == DELIVERED) {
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
        if (sink == null || state != OPEN || value == null) {
            return;
        }
        value = storable(value);
        int slot = layout.slot(key);
        synchronized (this) {
            if (state == DELIVERED) {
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

    /** For a child: the second half of {@link #addProperty(PropertyKey, Object)}. */
    void put(PropertyKey key, Object value) {
        int slot = layout.slot(key);
        synchronized (this) {
            if (state == DELIVERED) {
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
    Object storable(Object value) {
        if (isLazy(value.getClass())) {
            return value;
        }
        // Application code runs here: never under the monitor, and what it throws is the caller's.
        requireMonitorNotHeld("add a property whose value must be converted to text");
        return String.valueOf(value.toString());
    }

    // ---- lifetime

    /**
     * Another writer for this record, with a close of its own. What it writes adds to this record's entries,
     * and the record goes to its sink when it and every child have been closed. Whoever makes a child closes it.
     *
     * @return the child, or {@link #disabled()} if this is the disabled record or it has been closed
     */
    @Override
    public MetricsWriter newChild() {
        return sink == null ? this : child(MetricsGroup.DEFAULT, null);
    }

    /**
     * A child that writes to the entries of {@code group} in this record. Every child of an equal group writes
     * to the same entries. A sink reads them with {@link #groups()}.
     *
     * @return the child, or {@link #disabled()} if this is the disabled record or it has been closed
     */
    @Override
    public MetricsWriter newChild(MetricsGroup group) {
        return sink == null ? this : child(group, null);
    }

    /**
     * Starts a unit of work of its own, for work with an end of its own: a new record with the same sink and
     * the same grace period, which has this record as its {@link #parent()}. It starts empty. This record does
     * not wait for it and it does not keep this record open. It follows the same rules as any record: it goes
     * to the sink when it and its own children have been closed. It may be started at any time, also after
     * this record has been closed. Whoever starts it closes it.
     *
     * @return the record, or {@link #disabled()} if this is the disabled record
     */
    @Override
    public MetricsRecord newUnitOfWork() {
        if (sink == null) {
            return this;
        }
        return tracked(
                new MetricsRecord(sink, this, null, layout.empty, System.currentTimeMillis(), System.nanoTime()));
    }

    /**
     * Makes a child.
     *
     * @param from the child that asks, or null for the owner's writer
     */
    MetricsWriter child(MetricsGroup group, MetricsChild from) {
        synchronized (this) {
            // A writer that has ended looks at none of its arguments.
            if (from == null ? state != OPEN : from.closed || state == DELIVERED) {
                return DISABLED;
            }
            Objects.requireNonNull(group, "group");
            Parts parts = this.parts;
            if (parts == null) {
                this.parts = parts = new Parts(this);
            }
            var child = new MetricsChild(this, group.isDefault() ? this : parts.storage(group));
            if (LeakDetector.sample()) {
                parts.watch(child);
            }
            parts.open++;
            return child;
        }
    }

    /**
     * Ends the unit of work for its owner. The record goes to its sink, on the calling thread, unless a child
     * is still open: then it goes when the last child is closed, on that thread, or when the grace period runs
     * out. Only the first call does anything. What the sink throws is thrown from here.
     *
     * <p>Does nothing on a record opened with a key ({@link #open(MetricsSink, Object)}): such a record is on loan
     * and is closed by its owner.
     *
     * @throws IllegalStateException if the calling thread holds the record's monitor, since the sink would then be
     *         called with it held
     */
    @Override
    public void close() {
        if (sink != null && key == null && state == OPEN) {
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
        if (sink != null && key != null && key == this.key && state == OPEN) {
            deliver(true);
        }
    }

    /** For {@link MetricsLayout#close}: the owner's close, which does not check that the monitor is not held. */
    void close(MetricsLayout owner) {
        if (sink != null && owner == key && state == OPEN) {
            deliver(false);
        }
    }

    /**
     * The owner's close.
     *
     * @param check whether to refuse a caller that holds the monitor. The test is not cheap, so the owner of a
     *        layout's record, who closes one for every unit of work, promises instead.
     */
    private void deliver(boolean check) {
        // The sink must not run under the monitor, so a caller that holds it cannot be the one to deliver.
        boolean held = check && Thread.holdsLock(this);
        Parts parts;
        synchronized (this) {
            if (state != OPEN) {
                return;
            }
            if (held) {
                throw new IllegalStateException("The monitor of a MetricsRecord must not be held to close it");
            }
            parts = this.parts;
            if (parts != null) {
                if (parts.own != null) {
                    parts.own.cancel();
                    parts.own = null;
                    // Until here the record is reachable, so the collector cannot have found it before.
                    Reference.reachabilityFence(this);
                }
                if (parts.open != 0 && parts.await()) {
                    state = ENDED;
                    return;
                }
            }
            endNanos = System.nanoTime();
            // Last: whoever reads this sees everything else written.
            state = DELIVERED;
        }
        if (parts != null) {
            parts.freeze();
        }
        sink.accept(this);
    }

    /** A child's close. The last one, of a record whose owner has closed it, delivers the record. */
    void closeChild(MetricsChild child) {
        // Always, and not only when this close delivers: the rule must not depend on who closes last.
        if (Thread.holdsLock(this)) {
            throw new IllegalStateException("The monitor of a MetricsRecord must not be held to close a child of it");
        }
        Parts parts;
        ScheduledFuture<?> deadline;
        synchronized (this) {
            if (child.closed) {
                return;
            }
            parts = this.parts;
            child.closed = true;
            parts.open--;
            if (child.tracked) {
                parts.trackers.cancel(child);
                // Until here the child is reachable, so the collector cannot have found it before.
                Reference.reachabilityFence(child);
            }
            if (state != ENDED || parts.open != 0) {
                return;
            }
            deadline = parts.deadline;
            parts.deadline = null;
            endNanos = System.nanoTime();
            state = DELIVERED;
        }
        if (deadline != null) {
            deadline.cancel(false);
        }
        parts.freeze();
        sink.accept(this);
    }

    /** The grace period is over, on the timer's thread: the record is delivered as it is. */
    private void expire() {
        Parts parts;
        synchronized (this) {
            if (state != ENDED) {
                return;
            }
            parts = this.parts;
            parts.deadline = null;
            parts.incomplete();
            endNanos = System.nanoTime();
            state = DELIVERED;
        }
        // From here this thread owns the delivery. The sink is application code and may block, so it runs
        // on a thread of its own; if there cannot be one, it runs here, and the record is not lost.
        parts.freeze();
        Runnable delivery = () -> sink.accept(this);
        try {
            starter.accept(delivery);
        } catch (Throwable t) {
            try {
                delivery.run();
            } catch (Throwable failure) {
                Thread thread = Thread.currentThread();
                thread.getUncaughtExceptionHandler().uncaughtException(thread, failure);
            }
        }
    }

    /** Whether nothing is written to this record any more. */
    boolean isDelivered() {
        return state == DELIVERED;
    }

    /** Starts the thread that calls the sink of a record whose grace period ran out. Replaced in tests. */
    static volatile Consumer<Runnable> starter = MetricsRecord::startDelivery;

    static void startDelivery(Runnable delivery) {
        Thread.ofVirtual().name("smithy-java-metrics-delivery").start(delivery);
    }

    /** Where deadlines are scheduled, if not on the {@link Deadlines#TIMER}. */
    private static volatile ScheduledExecutorService timer;

    /** For tests: schedules deadlines on {@code timer}, or on the library's own again if it is null. */
    static void timer(ScheduledExecutorService timer) {
        MetricsRecord.timer = timer;
    }

    /** The timer, made when a record first has to wait for a child. */
    private static final class Deadlines {
        static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, task -> {
            var thread = new Thread(task, "smithy-java-metrics");
            thread.setDaemon(true);
            return thread;
        });

        static {
            TIMER.setRemoveOnCancelPolicy(true);
        }
    }

    /** How many records are waiting for a child, for tests. */
    static int waiting() {
        return Deadlines.TIMER.getQueue().size();
    }

    /** The trackers of the children of a record that are watched for a close. Guarded by the record's monitor. */
    private static final class Trackers {
        private final ArrayList<LeakDetector.Tracker> trackers = new ArrayList<>(4);
        /** At this size, those whose leak has been counted are dropped: not at every addition, which is a scan. */
        private int cleanAt = 16;

        void add(LeakDetector.Tracker tracker) {
            if (trackers.size() >= cleanAt) {
                trackers.removeIf(old -> old.site == null);
                cleanAt = Math.max(16, trackers.size() * 2);
            }
            trackers.add(tracker);
        }

        void cancel(MetricsChild child) {
            // Newest first: children mostly close in the opposite order.
            for (int i = trackers.size() - 1; i >= 0; i--) {
                if (trackers.get(i).refersTo(child)) {
                    trackers.remove(i).cancel();
                    return;
                }
            }
        }

        List<Throwable> sites() {
            var sites = new ArrayList<Throwable>(trackers.size());
            for (LeakDetector.Tracker tracker : trackers) {
                // Read once: the detector's thread clears it.
                StackTraceElement[] site = tracker.site;
                if (site != null) {
                    sites.add(LeakDetector.creationSite(true, site));
                }
            }
            return List.copyOf(sites);
        }
    }

    /**
     * What a record has once a child has been made of it, or if it is watched for a close. Everything here is
     * guarded by the record's monitor; what a sink reads is written before the record's state becomes
     * {@link #DELIVERED}.
     */
    private static final class Parts implements Runnable {
        private static final MetricsRecord[] NONE = new MetricsRecord[0];

        private final MetricsRecord record;
        /** How many children are open. */
        int open;
        /** The groups other than the default, in the order they were first opened. Never changed, only replaced. */
        List<MetricsGroup> groups = List.of();
        /** For each group, the object that keeps its entries. It never leaves this class and its record. */
        MetricsRecord[] storage = NONE;
        /** Set while the owner has closed the record and children are open. */
        ScheduledFuture<?> deadline;
        /** How many children were open when the record was delivered. */
        int unclosed;
        /** The record's own tracker, if it is watched and its owner has not closed it. */
        LeakDetector.Tracker own;
        /** The trackers of the children that are watched; null until there is one. */
        Trackers trackers;
        /** Where the watched children that were open when the record was delivered were made. */
        List<Throwable> unclosedSites = List.of();

        Parts(MetricsRecord record) {
            this.record = record;
        }

        /** The storage of a group, made if this is the first child of the group. */
        MetricsRecord storage(MetricsGroup group) {
            int index = groups.indexOf(group);
            if (index >= 0) {
                return storage[index];
            }
            var made = new MetricsRecord(record.sink, null, STORAGE, MetricsLayout.EMPTY, 0, 0);
            var grown = new ArrayList<MetricsGroup>(groups.size() + 1);
            grown.addAll(groups);
            grown.add(group);
            MetricsRecord[] storage = Arrays.copyOf(this.storage, this.storage.length + 1);
            storage[storage.length - 1] = made;
            this.storage = storage;
            this.groups = List.copyOf(grown);
            return made;
        }

        /** Watches a child that nobody else has yet. If it cannot be, the child is as good without it. */
        void watch(MetricsChild child) {
            LeakDetector.Tracker tracker = null;
            try {
                tracker = LeakDetector.tracker(child, true, record.sink);
                if (trackers == null) {
                    trackers = new Trackers();
                }
                trackers.add(tracker);
                LeakDetector.watch(tracker);
                child.tracked = true;
            } catch (Throwable t) {
                if (tracker != null) {
                    tracker.cancel();
                }
            } finally {
                Reference.reachabilityFence(child);
            }
        }

        /**
         * The owner has closed the record and children are open.
         *
         * @return true if the record now waits for them; false if it is to be delivered at once, incomplete
         */
        boolean await() {
            long grace = record.layout.childGraceNanos;
            if (grace > 0) {
                try {
                    ScheduledExecutorService timer = MetricsRecord.timer;
                    deadline = (timer != null ? timer : Deadlines.TIMER).schedule(this, grace, TimeUnit.NANOSECONDS);
                    return true;
                } catch (Throwable t) {
                    // No deadline can be set. A record must not wait without one.
                }
            }
            incomplete();
            return false;
        }

        /** Notes which children are open, as the record is delivered without them. */
        void incomplete() {
            unclosed = open;
            if (trackers != null) {
                try {
                    unclosedSites = trackers.sites();
                } catch (Throwable t) {
                    // Out of memory, say. Where they were made must not cost the record its delivery.
                }
            }
        }

        /**
         * Stops writes that are under way in the groups, and lets them be read without locking. Called by the
         * thread that delivers, without the record's monitor. The monitor of a storage is held only by this
         * library, around a single write or read.
         */
        void freeze() {
            for (MetricsRecord entries : storage) {
                synchronized (entries) {
                    entries.state = DELIVERED;
                }
            }
        }

        /** The deadline. */
        @Override
        public void run() {
            record.expire();
        }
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

    /** The record this one was started from with {@link #newUnitOfWork()}, or null. It may be open or closed. */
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

    /**
     * The groups that children of this record were made with, other than {@link MetricsGroup#DEFAULT}, in the
     * order they were first used. The list cannot be changed and allocates nothing. The entries of a group are
     * read with {@link #forEach(MetricsGroup, MetricsVisitor)} or {@link #metrics(MetricsGroup)}; every other
     * method that reads this record reads the default group.
     */
    public List<MetricsGroup> groups() {
        if (sink == null) {
            return List.of();
        }
        if (state == DELIVERED) {
            return parts == null ? List.of() : parts.groups;
        }
        synchronized (this) {
            return parts == null ? List.of() : parts.groups;
        }
    }

    /**
     * Visits every entry of a group, in the order they were first written; with {@link MetricsGroup#DEFAULT},
     * as {@link #forEach(MetricsVisitor)} does. Nothing is visited for a group this record does not have.
     *
     * @throws IllegalStateException if the record has not been delivered and the calling thread holds its
     *         monitor
     */
    public void forEach(MetricsGroup group, MetricsVisitor visitor) {
        Objects.requireNonNull(visitor, "visitor");
        if (group.isDefault()) {
            forEach(visitor);
            return;
        }
        if (sink != null && state != DELIVERED) {
            requireMonitorNotHeld("visit a group of it");
        }
        MetricsRecord entries = storage(group);
        if (entries != null) {
            entries.forEach(visitor);
        }
    }

    /** A copy of the entries of a group, in the order {@link #forEach(MetricsGroup, MetricsVisitor)} visits them. */
    public List<Metric> metrics(MetricsGroup group) {
        if (group.isDefault()) {
            return metrics();
        }
        MetricsRecord entries = storage(group);
        return entries == null ? List.of() : entries.metrics();
    }

    /** What keeps the entries of a group, or null if no child was made with it. */
    private MetricsRecord storage(MetricsGroup group) {
        if (sink == null) {
            return null;
        }
        if (state == DELIVERED) {
            return storage(parts, group);
        }
        synchronized (this) {
            return storage(parts, group);
        }
    }

    private static MetricsRecord storage(Parts parts, MetricsGroup group) {
        if (parts == null) {
            return null;
        }
        int index = parts.groups.indexOf(group);
        return index < 0 ? null : parts.storage[index];
    }

    /**
     * Whether every child had been closed when the record was delivered. False if the record's owner closed it,
     * a child stayed open, and the record was delivered without it: when the grace period was over, or at once
     * if there is no grace period or no deadline could be set. The record then holds what had been written
     * until then.
     *
     * <p>This says how the record was when it was delivered, not how many children are open now. Until the
     * record has been delivered, whatever is open, this is true, {@link #unclosedChildren()} is zero and
     * {@link #unclosedChildSites()} is empty. Afterwards they say how it was then, and do not change when a
     * child is closed.
     */
    public boolean isComplete() {
        return unclosedChildren() == 0;
    }

    /** How many children were still open when the record was delivered. */
    public int unclosedChildren() {
        if (sink == null || state != DELIVERED) {
            return 0;
        }
        Parts parts = this.parts;
        return parts == null ? 0 : parts.unclosed;
    }

    /**
     * Where children that were still open when the record was delivered were made: one {@code Throwable} for each
     * child that was watched and whose place is still known. By default a sample is watched, so the list is mostly
     * empty. Run the JVM with
     * {@code -Dsmithy.java.metrics.leakSampling=all} to have every child; that costs each a stack trace, so it is
     * for finding the place, not for production. A child that was garbage collected before the record was
     * delivered may be missing: that is a leak of its own ({@link MetricsSink#leaked}).
     */
    public List<Throwable> unclosedChildSites() {
        if (sink == null || state != DELIVERED) {
            return List.of();
        }
        Parts parts = this.parts;
        return parts == null ? List.of() : parts.unclosedSites;
    }

    /** The wall-clock time at which the record was opened. */
    public Instant startTime() {
        return Instant.ofEpochMilli(startMillis);
    }

    /** {@link System#nanoTime()} as read when the record was opened, for timing against the same start. */
    public long startNanos() {
        return startNanos;
    }

    /**
     * From open until the record was delivered, or to now if it has not been. Zero for the disabled record.
     */
    public Duration duration() {
        if (sink == null) {
            return Duration.ZERO;
        }
        long end = state == DELIVERED ? endNanos : System.nanoTime();
        return Duration.ofNanos(end - startNanos);
    }

    /** The value of a property as text, or null if it was not set. */
    public String property(String name) {
        if (sink == null) {
            return null;
        }
        int hash = name.hashCode();
        int position = layout.find(PROPERTY, hash, name);
        if (state == DELIVERED) {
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
        if (state == DELIVERED) {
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
        if (state == DELIVERED) {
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
        if (state == DELIVERED) {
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
        if (state == DELIVERED) {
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
        if (state == DELIVERED) {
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
        if (state == DELIVERED) {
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
        if (state == DELIVERED) {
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
     * Visits every entry of the default group: first those of the record's {@link MetricsLayout}, if it was
     * opened by one, in the order of the layout, then the others in the order they were first written. The
     * entries of another group are visited with {@link #forEach(MetricsGroup, MetricsVisitor)}. A record that
     * has been delivered is walked as it is: the walk allocates nothing, except the text of a number recorded
     * as a property, the first time it is read. A record that has not been delivered, its owner having closed
     * it or not, is copied first, and the visitor sees the entries as they were at that moment.
     *
     * <p>The visitor is not called with the record's monitor held, so the caller must not hold it either. That
     * is checked until the record has been delivered; afterwards, where a sink does its walk, it is the
     * caller's to observe.
     *
     * @throws IllegalStateException if the record has not been delivered and the calling thread holds its
     *         monitor
     */
    public void forEach(MetricsVisitor visitor) {
        Objects.requireNonNull(visitor, "visitor");
        if (sink == null) {
            return;
        }
        if (state == DELIVERED) {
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
        if (state == DELIVERED) {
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
        var result = new StringBuilder("MetricsRecord[")
                .append(state == OPEN ? "open" : state == ENDED ? "ended" : "closed");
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
    void add(int kind, String name, long value, MetricUnit unit, int samples) {
        int hash = name.hashCode();
        int unitOrdinal = unit.ordinal();
        if (samples < 1) {
            throw new IllegalArgumentException("samples must be at least 1: " + samples);
        }
        int position = layout.find(kind, hash, name);
        long key = key(hash, kind);
        synchronized (this) {
            if (state == DELIVERED) {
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
    void add(MetricKey key, long value, int samples) {
        if (samples < 1) {
            throw new IllegalArgumentException("samples must be at least 1: " + samples);
        }
        int slot = layout.slot(key);
        synchronized (this) {
            if (state == DELIVERED) {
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
