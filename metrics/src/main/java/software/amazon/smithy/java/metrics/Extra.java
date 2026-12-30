/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * What most records never have, so that they have one field for all of it. Guarded by the monitor of the
 * {@link UnitRecord} it belongs to, and like the rest of that record it does not change once delivered.
 */
final class Extra {

    /** The number of samples of the layout's slots that have too many for a byte. */
    int[] moreSamples;
    /** For the layout's slots, the unit of the first write if that is not the key's: its ordinal plus one. */
    byte[] units;
    Calls calls;
    ArrayList<Metric.Observation> observations;
    /** The entries outside the layout by name, once there are many: see {@link NameIndex}. */
    char[] names;

    Extra(int[] moreSamples) {
        this.moreSamples = moreSamples;
    }

    /** A copy to visit without the monitor. The index of names is not needed for that. */
    Extra copy(boolean withCalls) {
        var copy = new Extra(moreSamples == null ? null : moreSamples.clone());
        copy.units = units == null ? null : units.clone();
        copy.calls = !withCalls || calls == null ? null : calls.copy();
        copy.observations = observations == null ? null : new ArrayList<>(observations);
        return copy;
    }

    /**
     * Individual calls: for each entry a linked list of them in the order they were made, all in the same arrays.
     * An entry has none here as long as its sum says it all, that is, until its second call.
     */
    static final class Calls {
        private static final int INITIAL_CAPACITY = 8;

        /** For each entry, its first and its last call, plus one; 0 if it has none. */
        private int[] first = new int[INITIAL_CAPACITY];
        private int[] last = new int[INITIAL_CAPACITY];
        private int size;
        /** The next call of the same entry, plus one; 0 for the last. */
        private int[] next = new int[INITIAL_CAPACITY];
        /** Nanoseconds for a time, the bits of a double for a count or a level. */
        private long[] values = new long[INITIAL_CAPACITY];
        private int[] samples = new int[INITIAL_CAPACITY];

        /** Makes room for two calls of an entry, so that {@link #add} cannot fail. */
        void reserve(int entry) {
            if (entry >= first.length) {
                int capacity = Math.max(entry + 1, first.length * 2);
                int[] first = Arrays.copyOf(this.first, capacity);
                last = Arrays.copyOf(last, capacity);
                this.first = first;
            }
            if (size + 2 > values.length) {
                int capacity = values.length * 2;
                int[] next = Arrays.copyOf(this.next, capacity);
                int[] samples = Arrays.copyOf(this.samples, capacity);
                values = Arrays.copyOf(values, capacity);
                this.next = next;
                this.samples = samples;
            }
        }

        void add(int entry, long value, int samples) {
            int call = size++;
            values[call] = value;
            this.samples[call] = samples;
            if (last[entry] == 0) {
                first[entry] = call + 1;
            } else {
                next[last[entry] - 1] = call + 1;
            }
            last[entry] = call + 1;
        }

        /** The first call of an entry, or -1. */
        int first(int entry) {
            return entry < first.length ? first[entry] - 1 : -1;
        }

        /** The call of the same entry after this one, or -1. */
        int next(int call) {
            return next[call] - 1;
        }

        long value(int call) {
            return values[call];
        }

        int samples(int call) {
            return samples[call];
        }

        Calls copy() {
            var copy = new Calls();
            copy.first = first.clone();
            copy.last = last.clone();
            copy.size = size;
            copy.next = next.clone();
            copy.values = values.clone();
            copy.samples = samples.clone();
            return copy;
        }
    }
}
