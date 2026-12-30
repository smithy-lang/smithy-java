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
 * The record of a unit of work: what {@link MetricsRecord#open} gives. It keeps the entries, knows its children and
 * goes to the sink. The entries of a group are kept by another object of this class, which never leaves the record.
 */
final class UnitRecord extends MetricsRecord {

    static final UnitRecord DISABLED = new UnitRecord(null, null, null, MetricsLayout.EMPTY, 0, 0);
    /** The key of the object that keeps a group's entries: nobody else has it and nothing closes it. */
    private static final Object STORAGE = new Object();

    /** Made with this class, so that no write can be the first to need it. */
    static final LearnedSizes SIZES = new LearnedSizes();

    /** The owner's writer accepts writes. */
    private static final byte OPEN = 0;
    /** The owner has closed the record and children are still open: they write, the owner's writer does not. */
    private static final byte ENDED = 1;
    /** Nothing changes any more: the sink has been called, or is about to be. */
    private static final byte DELIVERED = 2;

    private static final int COUNT = MetricKey.COUNT;
    private static final int TIME = MetricKey.TIME;
    private static final int LEVEL = MetricKey.LEVEL;
    private static final int PROPERTY = MetricKey.PROPERTY;
    /** Not the kind of an entry, only of what {@link #findAll} looks for. */
    private static final int OBSERVATION = -1;

    // One long per entry outside the layout: 25 bits of the name's hash (a filter before String.equals), 31 bits
    // of samples, 2 of kind and 6 of unit.
    private static final int KIND_SHIFT = 6;
    private static final int SAMPLES_SHIFT = 8;
    static final int HASH_SHIFT = 39;
    private static final long UNIT_MASK = 0x3F;
    private static final long KIND_MASK = 0x3L << KIND_SHIFT;
    private static final long SAMPLES_MASK = (long) Integer.MAX_VALUE << SAMPLES_SHIFT;
    private static final long KEY_MASK = (-1L << HASH_SHIFT) | KIND_MASK;

    private static final MetricUnit[] UNITS = MetricUnit.values();
    /** In {@link #fixedSamples}: the number of samples is in {@link #moreSamples()}. */
    private static final int MANY_SAMPLES = 255;

    /** Null for the disabled record. */
    private final MetricsSink sink;
    private final UnitRecord parent;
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
    /**
     * What few records have. Null, or the number of samples of the slots that have 255 or more as an {@code int[]},
     * or, if there is anything else, an {@link Extra}.
     */
    private Object extra;

    // Every other entry, in the order it was first written. Guarded by the monitor.
    private int size;
    /** What each entry was first written with: its name, or its key. */
    private Object[] ids;
    /** The values of properties. Allocated with the first one. */
    private Object[] values;
    /**
     * Two for each entry. In the first half its kind, unit, samples and hash as described at {@link #KIND_SHIFT}, and
     * at the same place in the second half the total of a time in nanoseconds or the bits of the sum of a count or a
     * level. Not side by side: that makes adding to one entry again and again slower.
     */
    private long[] cells;
    /** The entries by name, if there is room for many: see {@link NameIndex}. */
    private char[] names;

    private UnitRecord(
            MetricsSink sink,
            UnitRecord parent,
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

    /** For {@link MetricsRecord#open}. */
    static UnitRecord openWatched(MetricsSink sink, Object key) {
        return watched(
                new UnitRecord(
                        sink,
                        null,
                        key,
                        MetricsLayout.EMPTY.variantFor(sink),
                        System.currentTimeMillis(),
                        System.nanoTime()));
    }

    /** A record that whoever opened it has to close: it may be one of those that are watched for a close. */
    private static UnitRecord watched(UnitRecord record) {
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
     * For {@link MetricsLayout#open}. Such a record is not watched for a close: its owner opens one for every unit
     * of work, and answers for closing it.
     *
     * @param layout the owner, or its variant that keeps the calls the sink wants
     * @param owner the layout that closes the record
     */
    static UnitRecord open(MetricsSink sink, MetricsLayout layout, MetricsLayout owner) {
        return new UnitRecord(sink, null, owner, layout, System.currentTimeMillis(), System.nanoTime());
    }

    @Override
    public boolean isEnabled() {
        return sink != null;
    }

    @Override
    public boolean isOpen() {
        return sink != null && state == OPEN;
    }

    @Override
    public boolean keepsCalls(MetricKind kind) {
        return (layout.calls >>> kind.ordinal() & 1) != 0;
    }

    // ---- counts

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

    @Override
    public void addCount(String name, double sum, MetricUnit unit, int samples) {
        if (sink != null && state == OPEN) {
            add(COUNT, name, Double.doubleToRawLongBits(sum), unit, samples);
        }
    }

    @Override
    public void addCount(CountKey key, double value) {
        if (sink != null && state == OPEN) {
            add(key, Double.doubleToRawLongBits(value), 1);
        }
    }

    @Override
    public void addCount(CountKey key, double sum, int samples) {
        if (sink != null && state == OPEN) {
            add(key, Double.doubleToRawLongBits(sum), samples);
        }
    }

    // ---- times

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

    @Override
    public void addTimeNanos(String name, long totalNanos, int samples) {
        if (sink != null && state == OPEN) {
            add(TIME, name, totalNanos, MetricUnit.NANOSECONDS, samples);
        }
    }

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

    @Override
    public void addTimeNanos(TimeKey key, long totalNanos, int samples) {
        if (sink != null && state == OPEN) {
            add(key, totalNanos, samples);
        }
    }

    @Override
    public void addTime(String name, double value, MetricUnit unit) {
        if (sink != null && state == OPEN) {
            add(TIME, name, unit.toNanos(value), unit, 1);
        }
    }

    @Override
    public void addTime(String name, double total, MetricUnit unit, int samples) {
        if (sink != null && state == OPEN) {
            add(TIME, name, unit.toNanos(total), unit, samples);
        }
    }

    @Override
    public void addTime(TimeKey key, double value, MetricUnit unit) {
        if (sink != null && state == OPEN) {
            add(key, unit.toNanos(value), unit, 1);
        }
    }

    @Override
    public void addTime(TimeKey key, double total, MetricUnit unit, int samples) {
        if (sink != null && state == OPEN) {
            add(key, unit.toNanos(total), unit, samples);
        }
    }

    @Override
    public MetricsTimer startTimer(String name) {
        if (sink == null || state != OPEN) {
            return MetricsTimer.NONE;
        }
        return new MetricsTimer(this, Objects.requireNonNull(name, "name"), System.nanoTime());
    }

    @Override
    public MetricsTimer startTimer(TimeKey key) {
        if (sink == null || state != OPEN) {
            return MetricsTimer.NONE;
        }
        return new MetricsTimer(this, Objects.requireNonNull(key, "key"), System.nanoTime());
    }

    // ---- levels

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

    @Override
    public void addLevel(String name, double sum, MetricUnit unit, int samples) {
        if (sink != null && state == OPEN) {
            add(LEVEL, name, Double.doubleToRawLongBits(sum), unit, samples);
        }
    }

    @Override
    public void addLevel(LevelKey key, double value) {
        if (sink != null && state == OPEN) {
            add(key, Double.doubleToRawLongBits(value), 1);
        }
    }

    @Override
    public void addLevel(LevelKey key, double sum, int samples) {
        if (sink != null && state == OPEN) {
            add(key, Double.doubleToRawLongBits(sum), samples);
        }
    }

    // ---- observations

    @Override
    public void addObservation(String name, double value, MetricUnit unit, MetricsDimension... dimensions) {
        if (sink != null && state == OPEN) {
            add(new Metric.Observation(name, value, 1, unit, List.of(dimensions)));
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
        if (sink != null && state == OPEN) {
            add(new Metric.Observation(name, value, samples, unit, List.of(dimensions)));
        }
    }

    void add(Metric.Observation observation) {
        synchronized (this) {
            if (state == DELIVERED) {
                return;
            }
            Extra extra = extra();
            if (extra.observations == null) {
                extra.observations = new ArrayList<>();
            }
            extra.observations.add(observation);
        }
    }

    // ---- properties

    @Override
    public void addProperty(String name, Object value) {
        if (sink == null || state != OPEN || value == null) {
            return;
        }
        value = storable(value);
        int hash = name.hashCode();
        int position = layout.find(PROPERTY, hash, name);
        synchronized (this) {
            // Not only delivered: it may have been closed while the text was made.
            if (state != OPEN) {
                return;
            }
            if (position >= 0) {
                fixedValues[layout.slots[position]] = value;
                return;
            }
            long key = key(hash, PROPERTY);
            int index = indexOf(key, name);
            if (index < 0) {
                appendProperty(name, key, value);
            } else {
                values[index] = value;
            }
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
                appendProperty(name, key, value);
            } else {
                values[index] = value;
            }
        }
    }

    @Override
    public void addProperty(PropertyKey key, Object value) {
        if (sink == null || state != OPEN || value == null) {
            return;
        }
        value = storable(value);
        int slot = layout.slot(key);
        synchronized (this) {
            // Not only delivered: it may have been closed while the text was made.
            if (state != OPEN) {
                return;
            }
            if (slot >= 0) {
                fixedValues[slot] = value;
                return;
            }
            int index = indexOf(key);
            if (index < 0) {
                appendProperty(key, key.entry, value);
            } else {
                values[index] = value;
            }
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
                appendProperty(key, key.entry, value);
            } else {
                values[index] = value;
            }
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

    @Override
    public MetricsRecord newChild() {
        return sink == null ? this : child(MetricsGroup.DEFAULT, null);
    }

    @Override
    public MetricsRecord newChild(MetricsGroup group) {
        return sink == null ? this : child(group, null);
    }

    @Override
    public MetricsRecord newUnitOfWork() {
        if (sink == null) {
            return this;
        }
        return watched(
                new UnitRecord(sink, this, null, layout.empty, System.currentTimeMillis(), System.nanoTime()));
    }

    /**
     * Makes a child.
     *
     * @param from the child that asks, or null for the owner's writer
     */
    MetricsRecord child(MetricsGroup group, ChildRecord from) {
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
            var child = new ChildRecord(this, group.isDefault() ? this : parts.storage(group));
            if (LeakDetector.sample()) {
                parts.watch(child);
            }
            parts.open++;
            return child;
        }
    }

    @Override
    public void close() {
        if (sink != null && key == null && state == OPEN) {
            deliver(true);
        }
    }

    @Override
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
            learn(endNanos);
            // Last: whoever reads this sees everything else written.
            state = DELIVERED;
        }
        if (parts != null) {
            parts.freeze();
        }
        sink.accept(this);
    }

    /** A child's close. The last one, of a record whose owner has closed it, delivers the record. */
    void closeChild(ChildRecord child) {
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
            learn(endNanos);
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
            learn(endNanos);
            state = DELIVERED;
        }
        // From here this thread owns the delivery. The sink is application code and may block, so it runs
        // on a thread of its own; if there cannot be one, it runs here, and the record is not lost.
        parts.freeze();
        try {
            starter.accept(() -> sink.accept(this));
        } catch (Throwable t) {
            try {
                sink.accept(this);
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
    static volatile Consumer<Runnable> starter = UnitRecord::startDelivery;

    static void startDelivery(Runnable delivery) {
        Thread.ofVirtual().name("smithy-java-metrics-delivery").start(delivery);
    }

    /** Where deadlines are scheduled, if not on the {@link Deadlines#TIMER}. */
    private static volatile ScheduledExecutorService timer;

    /** For tests: schedules deadlines on {@code timer}, or on the library's own again if it is null. */
    static void timer(ScheduledExecutorService timer) {
        UnitRecord.timer = timer;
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

        void cancel(ChildRecord child) {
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
        private static final UnitRecord[] NONE = new UnitRecord[0];

        private final UnitRecord record;
        /** How many children are open. */
        int open;
        /** The groups other than the default, in the order they were first opened. Never changed, only replaced. */
        List<MetricsGroup> groups = List.of();
        /** For each group, the object that keeps its entries. It never leaves this class and its record. */
        UnitRecord[] storage = NONE;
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

        Parts(UnitRecord record) {
            this.record = record;
        }

        /** The storage of a group, made if this is the first child of the group. */
        UnitRecord storage(MetricsGroup group) {
            int index = groups.indexOf(group);
            if (index >= 0) {
                return storage[index];
            }
            var made = new UnitRecord(record.sink, null, STORAGE, record.layout.empty, 0, 0);
            var grown = new ArrayList<MetricsGroup>(groups.size() + 1);
            grown.addAll(groups);
            grown.add(group);
            UnitRecord[] storage = Arrays.copyOf(this.storage, this.storage.length + 1);
            storage[storage.length - 1] = made;
            List<MetricsGroup> groups = List.copyOf(grown);
            // Both or neither, if there is no memory: a group and its storage are found by the same index.
            this.storage = storage;
            this.groups = groups;
            return made;
        }

        /** Watches a child that nobody else has yet. If it cannot be, the child is as good without it. */
        void watch(ChildRecord child) {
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
                    ScheduledExecutorService timer = UnitRecord.timer;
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
            for (UnitRecord entries : storage) {
                synchronized (entries) {
                    entries.learn(record.endNanos);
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

    @Override
    public MetricsRecord parent() {
        return parent;
    }

    @Override
    public MetricsRecord root() {
        UnitRecord record = this;
        while (record.parent != null) {
            record = record.parent;
        }
        return record;
    }

    @Override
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

    @Override
    public void forEach(MetricsGroup group, MetricsVisitor visitor) {
        Objects.requireNonNull(visitor, "visitor");
        if (group.isDefault()) {
            forEach(visitor);
            return;
        }
        UnitRecord entries = storage(group);
        if (entries != null) {
            visit(entries, visitor);
        } else if (sink != null && state != DELIVERED) {
            requireMonitorNotHeld("visit a group of it");
        }
    }

    @Override
    public List<Metric> metrics(MetricsGroup group) {
        if (group.isDefault()) {
            return metrics();
        }
        UnitRecord entries = storage(group);
        return entries == null ? List.of() : entries.metrics();
    }

    /** Visits what this record or one of its groups holds. */
    void visit(UnitRecord entries, MetricsVisitor visitor) {
        // By the state of what is visited: a group can still be open for a moment after the record is delivered.
        if (entries != this && entries.state != DELIVERED) {
            requireMonitorNotHeld("visit a group of it");
        }
        entries.forEach(visitor);
    }

    /** What keeps the entries of a group, or null if no child was made with it. */
    private UnitRecord storage(MetricsGroup group) {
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

    private static UnitRecord storage(Parts parts, MetricsGroup group) {
        if (parts == null) {
            return null;
        }
        int index = parts.groups.indexOf(group);
        return index < 0 ? null : parts.storage[index];
    }

    @Override
    public boolean isComplete() {
        return unclosedChildren() == 0;
    }

    @Override
    public int unclosedChildren() {
        if (sink == null || state != DELIVERED) {
            return 0;
        }
        Parts parts = this.parts;
        return parts == null ? 0 : parts.unclosed;
    }

    @Override
    public List<Throwable> unclosedChildSites() {
        if (sink == null || state != DELIVERED) {
            return List.of();
        }
        Parts parts = this.parts;
        return parts == null ? List.of() : parts.unclosedSites;
    }

    @Override
    public Instant startTime() {
        return Instant.ofEpochMilli(startMillis);
    }

    @Override
    public long startNanos() {
        return startNanos;
    }

    @Override
    public Duration duration() {
        if (sink == null) {
            return Duration.ZERO;
        }
        long end = state == DELIVERED ? endNanos : System.nanoTime();
        return Duration.ofNanos(end - startNanos);
    }

    @Override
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

    @Override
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

    @Override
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

    @Override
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
        return index < 0 ? null : Duration.ofNanos(cells[sumOf(cells, index)]);
    }

    private Duration timeAt(int slot, TimeKey key) {
        if (slot >= 0) {
            return fixedSamples[slot] == 0 ? null : Duration.ofNanos(fixedSums[slot]);
        }
        int index = lookup(key);
        return index < 0 ? null : Duration.ofNanos(cells[sumOf(cells, index)]);
    }

    @Override
    public long timeNanos(String name) {
        return sink == null ? 0 : total(TIME, name);
    }

    @Override
    public long timeNanos(TimeKey key) {
        return sink == null ? 0 : total(key);
    }

    @Override
    public double count(String name) {
        return sink == null ? 0 : Double.longBitsToDouble(total(COUNT, name));
    }

    @Override
    public double count(CountKey key) {
        return sink == null ? 0 : Double.longBitsToDouble(total(key));
    }

    /**
     * The total of a count or a time by name, in the unit of its first write, or 0 if there is none: no nanoseconds, and
     * the bits of 0.0.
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
            int slot = layout.slots[position];
            long sum = fixedSums[slot];
            return kind == TIME ? sum : inFirstUnit(slot, layout.keys[position], sum, extra);
        }
        int index = indexOf(key(hash, kind), name);
        return index < 0 ? 0 : cells[sumOf(cells, index)];
    }

    /** The total of a count or a time by key, in the unit of the key, or 0 if there is none. */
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
        if (index < 0) {
            return 0;
        }
        if (key.kind == TIME) {
            return cells[sumOf(cells, index)];
        }
        MetricUnit unit = unit(cells[index]);
        return unit == key.unit ? cells[sumOf(cells, index)]
                : convert(key.kind, key.name, cells[sumOf(cells, index)], unit, key.unit);
    }

    @Override
    public <M extends Metric> M find(Class<M> kind, String name) {
        Objects.requireNonNull(name, "name");
        int k = kindOf(kind);
        if (k == OBSERVATION) {
            throw new IllegalArgumentException("There may be many observations of one name: use findAll");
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

    private static int kindOf(Class<? extends Metric> kind) {
        if (kind == Metric.Count.class) {
            return COUNT;
        } else if (kind == Metric.Time.class) {
            return TIME;
        } else if (kind == Metric.Level.class) {
            return LEVEL;
        } else if (kind == Metric.Property.class) {
            return PROPERTY;
        } else if (kind == Metric.Observation.class) {
            return OBSERVATION;
        }
        throw new IllegalArgumentException("Not a kind of metric: " + kind);
    }

    @Override
    public <M extends Metric> List<M> findAll(Class<M> kind, String name) {
        Objects.requireNonNull(name, "name");
        int k = kindOf(kind);
        if (sink == null) {
            return List.of();
        }
        var found = new ArrayList<M>();
        if (state == DELIVERED) {
            findAll(kind, k, name, found);
        } else {
            synchronized (this) {
                findAll(kind, k, name, found);
            }
        }
        return List.copyOf(found);
    }

    private <M extends Metric> void findAll(Class<M> type, int kind, String name, List<M> found) {
        Extra extra = this.extra instanceof Extra e ? e : null;
        if (kind == OBSERVATION) {
            if (extra != null && extra.observations != null) {
                for (Metric.Observation observation : extra.observations) {
                    if (observation.name().equals(name)) {
                        found.add(type.cast(observation));
                    }
                }
            }
            return;
        }
        int hash = name.hashCode();
        int position = layout.find(kind, hash, name);
        Metric whole = metricAt(position, kind, hash, name);
        if (whole == null) {
            return;
        }
        if (kind != PROPERTY && extra != null && extra.calls != null) {
            Extra.Calls calls = extra.calls;
            int entry = position >= 0 ? layout.slots[position] : layout.measures + indexOf(key(hash, kind), name);
            int call = calls.first(entry);
            if (call >= 0) {
                MetricUnit unit = position >= 0
                        ? firstUnit(layout.slots[position], layout.keys[position], extra)
                        : unit(cells[entry - layout.measures]);
                for (; call >= 0; call = calls.next(call)) {
                    found.add(type.cast(measure(kind, name, calls.value(call), calls.samples(call), unit)));
                }
                return;
            }
        }
        found.add(type.cast(whole));
    }

    private Metric metricAt(int position, int kind, int hash, String name) {
        if (position >= 0) {
            return fixedMetric(layout.keys[position], layout.slots[position]);
        }
        int index = indexOf(key(hash, kind), name);
        return index < 0 ? null : metric(index);
    }

    @Override
    public Metric.Count find(CountKey key) {
        return (Metric.Count) find((MetricKey) key);
    }

    @Override
    public Metric.Time find(TimeKey key) {
        return (Metric.Time) find((MetricKey) key);
    }

    @Override
    public Metric.Level find(LevelKey key) {
        return (Metric.Level) find((MetricKey) key);
    }

    @Override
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

    @Override
    public void forEach(MetricsVisitor visitor) {
        Objects.requireNonNull(visitor, "visitor");
        if (sink == null) {
            return;
        }
        if (state == DELIVERED) {
            // Nothing changes these any more, except a lazy value being replaced by its text.
            visit(visitor,
                    wantedCalls(visitor),
                    fixedValues,
                    fixedSums,
                    fixedSamples,
                    extra,
                    size,
                    ids,
                    values,
                    cells);
            return;
        }
        requireMonitorNotHeld("visit it");
        int wanted = wantedCalls(visitor);
        Object[] fixedValues;
        long[] fixedSums;
        byte[] fixedSamples;
        Object extra;
        int n;
        Object[] ids = null;
        Object[] values = null;
        long[] cells = null;
        synchronized (this) {
            fixedValues = this.fixedValues == null ? null : this.fixedValues.clone();
            fixedSums = this.fixedSums == null ? null : this.fixedSums.clone();
            fixedSamples = this.fixedSamples == null ? null : this.fixedSamples.clone();
            extra = switch (this.extra) {
                case null -> null;
                case Extra e -> e.copy(wanted != 0);
                case Object moreSamples -> ((int[]) moreSamples).clone();
            };
            n = size;
            if (n != 0) {
                ids = Arrays.copyOf(this.ids, n);
                values = this.values == null ? null : Arrays.copyOf(this.values, n);
                cells = copyOfCells(n);
            }
        }
        visit(visitor, wanted, fixedValues, fixedSums, fixedSamples, extra, n, ids, values, cells);
    }

    /** The kinds of which the visitor is given each call. The visitor's code runs here: never under the monitor. */
    private int wantedCalls(MetricsVisitor visitor) {
        return layout.calls == 0 ? 0 : layout.calls & MetricKind.mask(visitor.wantsCalls());
    }

    private void visit(
            MetricsVisitor visitor,
            int wanted,
            Object[] fixedValues,
            long[] fixedSums,
            byte[] fixedSamples,
            Object extra,
            int n,
            Object[] ids,
            Object[] values,
            long[] cells
    ) {
        Extra.Calls calls = wanted != 0 && extra instanceof Extra e ? e.calls : null;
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
                samples = moreSamples(extra)[slot];
            }
            long sum = fixedSums[slot];
            MetricUnit unit = key.unit;
            if (extra != null) {
                unit = firstUnit(slot, key, extra);
                if (calls != null && visitCalls(visitor, wanted, calls, slot, key.kind, key.name, unit)) {
                    continue;
                }
                sum = inFirstUnit(slot, key, sum, extra);
            }
            switch (key.kind) {
                case COUNT -> visitor.count(key.name, Double.longBitsToDouble(sum), samples, unit);
                case TIME -> visitor.time(key.name, sum, samples, unit);
                default -> visitor.level(key.name, Double.longBitsToDouble(sum), samples, unit);
            }
        }
        for (int i = 0; i < n; i++) {
            long e = cells[i];
            String name = name(ids[i]);
            if (calls != null && visitCalls(visitor, wanted, calls, layout.measures + i, kind(e), name, unit(e))) {
                continue;
            }
            switch (kind(e)) {
                case COUNT -> visitor.count(name, Double.longBitsToDouble(cells[sumOf(cells, i)]), samples(e), unit(e));
                case TIME -> visitor.time(name, cells[sumOf(cells, i)], samples(e), unit(e));
                case LEVEL -> visitor.level(name, Double.longBitsToDouble(cells[sumOf(cells, i)]), samples(e), unit(e));
                default -> visitor.property(name, text(values, i));
            }
        }
        if (extra instanceof Extra e && e.observations != null) {
            for (Metric.Observation o : e.observations) {
                visitor.observation(o.name(), o.value(), o.samples(), o.unit(), o.dimensions());
            }
        }
    }

    /** Visits the calls of an entry, if the visitor wants those of its kind and there are more than the sum says. */
    private static boolean visitCalls(
            MetricsVisitor visitor,
            int wanted,
            Extra.Calls calls,
            int entry,
            int kind,
            String name,
            MetricUnit unit
    ) {
        int call = (wanted >>> kind & 1) == 0 ? -1 : calls.first(entry);
        if (call < 0) {
            return false;
        }
        for (; call >= 0; call = calls.next(call)) {
            long value = calls.value(call);
            int samples = calls.samples(call);
            switch (kind) {
                case COUNT -> visitor.count(name, Double.longBitsToDouble(value), samples, unit);
                case TIME -> visitor.time(name, value, samples, unit);
                default -> visitor.level(name, Double.longBitsToDouble(value), samples, unit);
            }
        }
        return true;
    }

    @Override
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
        if (extra instanceof Extra e && e.observations != null) {
            result.addAll(e.observations);
        }
        return List.copyOf(result);
    }

    @Override
    public String toString() {
        if (sink == null) {
            return "MetricsRecord[disabled]";
        }
        return toString(state == OPEN ? "open" : state == ENDED ? "ended" : "closed");
    }

    /** The entries as text, for the record or for a child that writes to them. */
    String toString(String handle) {
        var result = new StringBuilder("MetricsRecord[").append(handle);
        for (Metric metric : metrics()) {
            result.append(", ").append(metric.name()).append('=');
            switch (metric) {
                case Metric.Property property -> result.append(property.value());
                case Metric.Time time -> result.append(time.total().toNanos()).append("ns");
                case Metric.Count count -> result.append(count.sum());
                case Metric.Level level -> result.append(level.sum());
                case Metric.Observation observation -> result.append(observation.value());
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
                if (fixed.unit == unit) {
                    addFixed(layout.slots[position], fixed, value, samples);
                } else {
                    addFixed(layout.slots[position], fixed, value, unit, samples);
                }
                return;
            }
            int index = indexOf(key, name);
            if (index < 0) {
                if (unit == MetricUnit.RATIO) {
                    throw ratio(name);
                }
                append(name, key | (long) samples << SAMPLES_SHIFT | unitOrdinal, sum(kind, 0, value));
            } else if ((cells[index] & UNIT_MASK) == unitOrdinal && layout.calls == 0) {
                accumulate(index, kind, name, value, samples);
            } else {
                accumulate(index, kind, name, value, unit, samples);
            }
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
                append(key, key.entry | (long) samples << SAMPLES_SHIFT, sum(key.kind, 0, value));
            } else if ((cells[index] & UNIT_MASK) == (key.entry & UNIT_MASK) && layout.calls == 0) {
                accumulate(index, key.kind, key.name, value, samples);
            } else {
                // Its calls are kept, or it was made by name in another unit.
                accumulate(index, key.kind, key.name, value, key.unit, samples);
            }
        }
    }

    /** Adds to a time by key, given in a unit. */
    void add(TimeKey key, long nanos, MetricUnit unit, int samples) {
        if (samples < 1) {
            throw new IllegalArgumentException("samples must be at least 1: " + samples);
        }
        int slot = layout.slot(key);
        synchronized (this) {
            if (state == DELIVERED) {
                return;
            }
            if (slot >= 0) {
                addFixed(slot, key, nanos, unit, samples);
                return;
            }
            int index = indexOf(key);
            if (index < 0) {
                append(key, (key.entry & ~UNIT_MASK) | (long) samples << SAMPLES_SHIFT | unit.ordinal(), nanos);
            } else {
                accumulate(index, TIME, key.name, nanos, unit, samples);
            }
        }
    }

    private static IllegalArgumentException ratio(String name) {
        return new IllegalArgumentException(name + " cannot be recorded in RATIO: ratios are not added up. "
                + "Use addObservation");
    }

    /** A value of an entry in another unit. The number that stands for a time is nanoseconds in any unit. */
    private static long convert(int kind, String name, long value, MetricUnit from, MetricUnit to) {
        if (from == to || kind == TIME) {
            return value;
        }
        if (!from.isCompatibleWith(to)) {
            throw new IllegalArgumentException(name + " is recorded in " + to + ", which " + from
                    + " cannot be converted to");
        }
        return Double.doubleToRawLongBits(from.convert(Double.longBitsToDouble(value), to));
    }

    /** Adds to an entry outside the layout. */
    private void accumulate(int index, int kind, String name, long value, int samples) {
        // Nothing is changed unless both the sum and the number of samples can be: one without the other
        // would be a different mean.
        long e = cells[index];
        long total = (long) samples(e) + samples;
        if (total > Integer.MAX_VALUE) {
            throw new ArithmeticException(name + " has too many samples");
        }
        cells[sumOf(cells, index)] = sum(kind, cells[sumOf(cells, index)], value);
        cells[index] = (e & ~SAMPLES_MASK) | (total << SAMPLES_SHIFT);
    }

    /** Adds to an entry outside the layout that has a call already, in whatever unit, and keeps the call if it is to be kept. */
    private void accumulate(int index, int kind, String name, long value, MetricUnit unit, int samples) {
        long e = cells[index];
        value = convert(kind, name, value, unit, unit(e));
        int before = samples(e);
        long total = (long) before + samples;
        if (total > Integer.MAX_VALUE) {
            throw new ArithmeticException(name + " has too many samples");
        }
        long sum = sum(kind, cells[sumOf(cells, index)], value);
        if ((layout.calls >>> kind & 1) != 0) {
            keep(layout.measures + index, cells[sumOf(cells, index)], before, value, samples);
        }
        cells[sumOf(cells, index)] = sum;
        cells[index] = (e & ~SAMPLES_MASK) | (total << SAMPLES_SHIFT);
    }

    /**
     * Adds to an entry of the layout in whatever unit, and keeps the call if it is to be kept. The slot is summed
     * in the unit of the key; the unit of the first write is noted if it is another.
     */
    private void addFixed(int slot, MetricKey key, long value, MetricUnit unit, int samples) {
        int kind = key.kind;
        long inKeyUnit = convert(kind, key.name, value, unit, key.unit);
        int before = fixedSamples[slot] & 0xFF;
        if (before == MANY_SAMPLES) {
            before = moreSamples(extra)[slot];
        }
        long total = (long) before + samples;
        if (total > Integer.MAX_VALUE) {
            throw new ArithmeticException(key.name + " has too many samples");
        }
        long sum = sum(kind, fixedSums[slot], inKeyUnit);
        if (total >= MANY_SAMPLES) {
            makeRoomForSamples();
        }
        if (before == 0) {
            if (unit != key.unit) {
                Extra extra = extra();
                if (extra.units == null) {
                    extra.units = new byte[fixedSamples.length];
                }
                if (kind != TIME && (layout.calls >>> kind & 1) != 0) {
                    // The sum is not this value but a conversion of it, which may be rounded.
                    keep(slot, 0, 0, value, samples);
                }
                extra.units[slot] = (byte) (unit.ordinal() + 1);
            }
        } else if ((layout.calls >>> kind & 1) != 0) {
            MetricUnit first = firstUnit(slot, key, extra);
            // If the units differ the first call is in the list already, and the sum is not looked at.
            keep(slot, fixedSums[slot], before, convert(kind, key.name, value, unit, first), samples);
        }
        fixedSums[slot] = sum;
        setSamples(slot, (int) total);
    }

    /**
     * Keeps a call, and the one before it if that is still only in the sum. Changes nothing if there is no memory.
     *
     * @param before how many samples the entry has: if there are any but no call, they are one call
     */
    private void keep(int entry, long sum, int before, long value, int samples) {
        Extra extra = extra();
        Extra.Calls calls = extra.calls;
        if (calls == null) {
            calls = extra.calls = new Extra.Calls();
        }
        calls.reserve(entry);
        if (before != 0 && calls.first(entry) < 0) {
            calls.add(entry, sum, before);
        }
        calls.add(entry, value, samples);
    }

    /** The place of what few records have, made if there is none. */
    private Extra extra() {
        if (extra instanceof Extra e) {
            return e;
        }
        var made = new Extra((int[]) extra);
        extra = made;
        return made;
    }

    private static int[] moreSamples(Object extra) {
        return extra instanceof Extra e ? e.moreSamples : (int[]) extra;
    }

    private void makeRoomForSamples() {
        if (extra == null) {
            extra = new int[fixedSamples.length];
        } else if (extra instanceof Extra e && e.moreSamples == null) {
            e.moreSamples = new int[fixedSamples.length];
        }
    }

    private void setSamples(int slot, int total) {
        if (total < MANY_SAMPLES) {
            fixedSamples[slot] = (byte) total;
        } else {
            moreSamples(extra)[slot] = total;
            fixedSamples[slot] = (byte) MANY_SAMPLES;
        }
    }

    /** The unit of the first write to a slot of the layout. */
    private static MetricUnit firstUnit(int slot, MetricKey key, Object extra) {
        return extra instanceof Extra e && e.units != null && e.units[slot] != 0
                ? UNITS[e.units[slot] - 1]
                : key.unit;
    }

    /** The sum of a slot, which is in the unit of its key, in the unit of the first write. */
    private static long inFirstUnit(int slot, MetricKey key, long sum, Object extra) {
        return extra == null ? sum : convert(key.kind, key.name, sum, key.unit, firstUnit(slot, key, extra));
    }

    /** Adds to an entry of the layout, in the unit of its key. Changes only that entry's own elements. */
    private void addFixed(int slot, MetricKey key, long value, int samples) {
        int count = fixedSamples[slot] & 0xFF;
        long total = (long) count + samples;
        // A first write has nothing to keep beside the sum, so it does not ask.
        if (count != 0 && layout.calls != 0) {
            addFixed(slot, key, value, key.unit, samples);
        } else if (total >= MANY_SAMPLES) {
            addMany(slot, key, value, samples, count);
        } else {
            fixedSums[slot] = sum(key.kind, fixedSums[slot], value);
            fixedSamples[slot] = (byte) total;
        }
    }

    /** The same where the number of samples does not fit a byte. */
    private void addMany(int slot, MetricKey key, long value, int samples, int count) {
        long total = (count == MANY_SAMPLES ? (long) moreSamples(extra)[slot] : count) + samples;
        if (total > Integer.MAX_VALUE) {
            throw new ArithmeticException(key.name + " has too many samples");
        }
        long sum = sum(key.kind, fixedSums[slot], value);
        // Only now that nothing refuses the write.
        makeRoomForSamples();
        fixedSums[slot] = sum;
        setSamples(slot, (int) total);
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
        char[] names = this.names;
        return names != null ? indexed(names, key, name, null) : scan(key, name);
    }

    private int scan(long key, String name) {
        long[] cells = this.cells;
        Object[] ids = this.ids;
        for (int i = 0, n = size; i < n; i++) {
            if ((cells[i] & KEY_MASK) == key && name(ids[i]).equals(name)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * The entry of this kind and name in a table of them, or -1.
     *
     * @param id a key that the entry may hold, whose name then need not be compared, or null
     */
    private int indexed(char[] names, long key, String name, MetricKey id) {
        int cell = NameIndex.cell(names, key);
        for (int position; (position = names[cell]) != 0; cell = NameIndex.next(names, cell)) {
            int i = position - 1;
            if (ids[i] == id || (cells[i] & KEY_MASK) == key && name(ids[i]).equals(name)) {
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
        char[] names = this.names;
        if (names != null) {
            int index = indexed(names, key.entry & KEY_MASK, key.name, key);
            if (index >= 0) {
                ids[index] = key;
            }
            return index;
        }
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
        char[] names = this.names;
        if (names != null) {
            return indexed(names, key.entry & KEY_MASK, key.name, key);
        }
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
     * @param entry what goes to {@link #cells}: with the samples of the first write; a property has none
     * @param sum the sum after the first write
     */
    private int append(Object id, long entry, long sum) {
        int index = size;
        if (ids == null || index == ids.length) {
            makeRoomForEntry(entry);
        }
        ids[index] = id;
        cells[sumOf(cells, index)] = sum;
        cells[index] = entry;
        char[] names = this.names;
        if (names != null) {
            NameIndex.add(names, entry, index);
        }
        size = index + 1;
        return index;
    }

    /** Appends a property. Everything it needs is there before the entry is: a property always has a value. */
    private void appendProperty(Object id, long entry, Object value) {
        if (ids == null || size == ids.length) {
            makeRoomForEntry(entry);
        }
        if (values == null) {
            values = new Object[ids.length];
        }
        values[append(id, entry, 0L)] = value;
    }

    /** Remembers for later records how many entries this one had outside the layout. */
    private void learn(long chance) {
        if (size != 0) {
            SIZES.learn(cells[0], size, chance);
        }
    }

    private void makeRoomForEntry(long entry) {
        if (ids == null) {
            int capacity = SIZES.of(entry);
            Object[] ids = new Object[capacity];
            long[] cells = new long[2 * capacity];
            names = capacity > NameIndex.SCANNED ? NameIndex.of(cells, 0, capacity) : null;
            this.cells = cells;
            this.ids = ids;
        } else {
            grow(LearnedSizes.after(size));
        }
    }

    /** Gives the entries outside the layout longer arrays: all of them, or none if there is no memory. */
    private void grow(int capacity) {
        Object[] ids = Arrays.copyOf(this.ids, capacity);
        long[] cells = copyOfCells(capacity);
        Object[] values = this.values == null ? null : Arrays.copyOf(this.values, capacity);
        if (names == null || !NameIndex.fits(names, capacity)) {
            names = capacity > NameIndex.SCANNED ? NameIndex.of(cells, size, capacity) : null;
        }
        this.ids = ids;
        this.cells = cells;
        this.values = values;
    }

    /** {@link #cells} with room for this many entries, which are at least those there are. */
    private long[] copyOfCells(int capacity) {
        long[] copy = new long[2 * capacity];
        System.arraycopy(cells, 0, copy, 0, size);
        System.arraycopy(cells, sumOf(cells, 0), copy, capacity, size);
        return copy;
    }

    /** Where the sum of an entry is in {@link #cells}. */
    private static int sumOf(long[] cells, int index) {
        return (cells.length >> 1) + index;
    }

    static int kind(long entry) {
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
        long e = cells[index];
        String name = name(ids[index]);
        return kind(e) == PROPERTY
                ? new Metric.Property(name, text(values, index))
                : measure(kind(e), name, cells[sumOf(cells, index)], samples(e), unit(e));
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
            samples = moreSamples(extra)[slot];
        }
        long sum = inFirstUnit(slot, key, fixedSums[slot], extra);
        return measure(key.kind, key.name, sum, samples, firstUnit(slot, key, extra));
    }

    private static Metric measure(int kind, String name, long value, int samples, MetricUnit unit) {
        return switch (kind) {
            case COUNT -> new Metric.Count(name, Double.longBitsToDouble(value), samples, unit);
            case TIME -> new Metric.Time(name, Duration.ofNanos(value), samples, unit);
            default -> new Metric.Level(name, Double.longBitsToDouble(value), samples, unit);
        };
    }
}
