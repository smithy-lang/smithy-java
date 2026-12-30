/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;

/**
 * The metrics that every record of some kind holds, and the handle of whoever opens those records. It is for code
 * that opens many records of the same shape, as a server does for requests; an application that only adds to a
 * record it was given does not need one.
 *
 * <pre>{@code
 * private static final MetricsLayout LAYOUT = MetricsLayout.of(REQUEST_ID, OPERATION, TIME, FAULT);
 *
 * MetricsRecord record = LAYOUT.open(sink);
 * record.addProperty(REQUEST_ID, id);
 * handler.handle(input, record);            // the handler adds its own metrics; it cannot close the record
 * record.addTimeNanos(TIME, System.nanoTime() - record.startNanos());
 * LAYOUT.close(record);
 * }</pre>
 *
 * <h2>A place for each key</h2>
 * A record opened by a layout has a place for each of the layout's keys from the start. Writing or reading one of
 * them, by key or by name, does not search the record, and the record needs no more memory than the layout says.
 * Entries of other keys and names work as in any record. {@link MetricsRecord#forEach} visits the layout's
 * entries first, in the order of the layout.
 *
 * <h2>The owner</h2>
 * Whoever holds the layout owns the records it opens. Such a record is on loan to everybody else: its
 * {@link MetricsRecord#close()} does nothing, and it ends with {@link #close(MetricsRecord)}. So keep the layout
 * private; its keys may be public.
 */
public final class MetricsLayout {

    /** How long a record waits for its children once its owner has closed it, unless a layout says otherwise. */
    static final long DEFAULT_CHILD_GRACE_NANOS = 5_000_000_000L;

    static final MetricsLayout EMPTY = new MetricsLayout(new MetricKey[0], DEFAULT_CHILD_GRACE_NANOS, 0, true);

    /** The keys in the order they were given, which is the order their entries are visited in. */
    final MetricKey[] keys;
    /** For each key in {@link #keys}, its slot among the properties or among the counts, times and levels. */
    final int[] slots;
    final int properties;
    final int measures;
    /** From a key's id to its slot, or -1. Keys made after the layout have ids beyond the array. */
    private final int[] slotById;
    /** From a name's hash to a position in {@link #keys} plus one: open addressing, 0 for an empty cell. */
    private final int[] table;
    private final int mask;
    /** {@link #childGrace} in nanoseconds; 0 for none. */
    final long childGraceNanos;
    /** The kinds whose individual calls a record keeps: a bit for each {@link MetricKind}. */
    final int calls;
    /** Whether {@link #open} asks the sink which calls to keep. False once the owner has said it. */
    private final boolean asks;
    /**
     * The layout with no keys that is otherwise the same, for the groups of a record and for the records started
     * from it.
     */
    final MetricsLayout empty;
    /**
     * This layout with other {@link #calls}, by that number; made when first needed. Written without
     * synchronization: a layout has only final fields, and any two for the same number are as good.
     */
    private final MetricsLayout[] variants = new MetricsLayout[1 << MetricKind.values().length];

    private MetricsLayout(MetricKey[] keys, long childGraceNanos, int calls, boolean asks) {
        this.keys = keys;
        this.childGraceNanos = childGraceNanos;
        this.calls = calls;
        this.asks = asks;
        this.empty = keys.length == 0 ? this : new MetricsLayout(new MetricKey[0], childGraceNanos, calls, asks);
        this.slots = new int[keys.length];
        int maxId = -1;
        for (MetricKey key : keys) {
            maxId = Math.max(maxId, Objects.requireNonNull(key, "key").id);
        }
        slotById = new int[maxId + 1];
        Arrays.fill(slotById, -1);
        int size = 2;
        while (size < keys.length * 2) {
            size <<= 1;
        }
        table = new int[size];
        mask = size - 1;
        int properties = 0;
        int measures = 0;
        for (int i = 0; i < keys.length; i++) {
            MetricKey key = keys[i];
            if (slotById[key.id] >= 0) {
                throw new IllegalArgumentException(key + " is in the layout twice");
            }
            int slot = key.kind == MetricKey.PROPERTY ? properties++ : measures++;
            slots[i] = slot;
            slotById[key.id] = slot;
            int cell = cell(key.hash);
            while (table[cell] != 0) {
                cell = (cell + 1) & mask;
            }
            table[cell] = i + 1;
        }
        this.properties = properties;
        this.measures = measures;
    }

    /** The same places in the same tables, for records that keep other calls. */
    private MetricsLayout(MetricsLayout from, int calls) {
        this.keys = from.keys;
        this.slots = from.slots;
        this.properties = from.properties;
        this.measures = from.measures;
        this.slotById = from.slotById;
        this.table = from.table;
        this.mask = from.mask;
        this.childGraceNanos = from.childGraceNanos;
        this.calls = calls;
        this.asks = false;
        this.empty = from.empty == from ? this : from.empty.variant(calls);
    }

    private MetricsLayout variant(int calls) {
        if (calls == this.calls) {
            return this;
        }
        MetricsLayout variant = variants[calls];
        if (variant == null) {
            variant = new MetricsLayout(this, calls);
            variants[calls] = variant;
        }
        return variant;
    }

    /** This layout as the records of {@code sink} need it. */
    MetricsLayout variantFor(MetricsSink sink) {
        return asks ? variant(MetricKind.mask(sink.wantsCalls())) : this;
    }

    /**
     * A layout with a place for each of these keys.
     *
     * @throws IllegalArgumentException if a key is given twice
     */
    public static MetricsLayout of(MetricKey... keys) {
        return new MetricsLayout(keys.clone(), DEFAULT_CHILD_GRACE_NANOS, 0, true);
    }

    /**
     * A layout with the same keys whose records wait this long for their children. A record goes to its sink
     * when its owner and every child have closed it. If the owner has and a child has not, the record waits,
     * and when this time has passed since the owner's close its delivery is started, as it is, with
     * {@link MetricsRecord#isComplete()} false. Zero means not to wait at all. The default is five seconds.
     *
     * <p>The new layout is another owner: it does not close the records of this one.
     *
     * @throws IllegalArgumentException if the duration is negative
     */
    public MetricsLayout childGrace(Duration grace) {
        return new MetricsLayout(keys, graceNanos(grace), calls, asks);
    }

    /**
     * A layout with the same keys whose records keep the individual calls that any of these sinks wants
     * ({@link MetricsSink#wantsCalls()}), and those that this one's keep if it was made with this method. The sinks are asked here, once, and {@link #open} on the new layout asks
     * nobody. For an owner that knows its sinks from the start, and for one whose sink hands each record on to
     * several others. Without this, each {@code open} asks the sink it is given.
     *
     * <p>The new layout is another owner: it does not close the records of this one.
     */
    public MetricsLayout keepCallsFor(MetricsSink... sinks) {
        int calls = this.calls;
        for (MetricsSink sink : sinks) {
            calls |= MetricKind.mask(sink.wantsCalls());
        }
        return new MetricsLayout(keys, childGraceNanos, calls, false);
    }

    /** A grace period in nanoseconds: what does not fit is the longest time there is. */
    static long graceNanos(Duration grace) {
        if (grace.isNegative()) {
            throw new IllegalArgumentException("The grace period must not be negative: " + grace);
        }
        try {
            return grace.toNanos();
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * Opens a record that has a place for each of this layout's keys and that only this layout can close: with
     * {@link #close(MetricsRecord)}. Reads the clocks.
     */
    public MetricsRecord open(MetricsSink sink) {
        return UnitRecord.open(Objects.requireNonNull(sink, "sink"), variantFor(sink), this);
    }

    /**
     * Ends a record this layout opened, for its owner. If no child of it is open, that hands it to its sink, on
     * the calling thread; otherwise the record waits for its children ({@link #childGrace}). Only the first
     * call does anything, and nothing happens for a record this layout did not open.
     *
     * <p>The caller must not hold the record's monitor: the sink is not to run under it. Unlike
     * {@link MetricsRecord#close()}, this method does not check, because the check costs more than the rest of
     * closing a record.
     */
    public void close(MetricsRecord record) {
        if (record instanceof UnitRecord unit) {
            unit.close(this);
        }
    }

    // ---- lookups, for UnitRecord

    /** The slot of a key among those of its kind, or -1 if the layout does not have it. */
    int slot(MetricKey key) {
        int id = key.id;
        int[] slotById = this.slotById;
        return id < slotById.length ? slotById[id] : -1;
    }

    /** The position in {@link #keys} of the key of this kind and name, or -1. */
    int find(int kind, int hash, String name) {
        int[] table = this.table;
        int cell = cell(hash);
        for (int position; (position = table[cell]) != 0; cell = (cell + 1) & mask) {
            MetricKey key = keys[position - 1];
            if (key.hash == hash && key.kind == kind && key.name.equals(name)) {
                return position - 1;
            }
        }
        return -1;
    }

    private int cell(int hash) {
        return (hash ^ (hash >>> 16)) & mask;
    }
}
