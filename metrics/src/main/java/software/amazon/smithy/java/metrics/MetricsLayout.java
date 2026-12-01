/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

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

    static final MetricsLayout EMPTY = new MetricsLayout(new MetricKey[0]);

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

    private MetricsLayout(MetricKey[] keys) {
        this.keys = keys;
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

    /**
     * A layout with a place for each of these keys.
     *
     * @throws IllegalArgumentException if a key is given twice
     */
    public static MetricsLayout of(MetricKey... keys) {
        return new MetricsLayout(keys.clone());
    }

    /**
     * Opens a record that has a place for each of this layout's keys and that only this layout can close: with
     * {@link #close(MetricsRecord)}. Reads the clocks.
     */
    public MetricsRecord open(MetricsSink sink) {
        return MetricsRecord.open(Objects.requireNonNull(sink, "sink"), this);
    }

    /**
     * Ends a record this layout opened and hands it to its sink, on the calling thread. Only the first call does
     * anything, and nothing happens for a record this layout did not open.
     *
     * <p>The caller must not hold the record's monitor: the sink is not to run under it. Unlike
     * {@link MetricsRecord#close()}, this method does not check, because the check costs more than the rest of
     * closing a record.
     */
    public void close(MetricsRecord record) {
        record.close(this);
    }

    // ---- lookups, for MetricsRecord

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
