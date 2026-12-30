/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

/**
 * Finds the entries of a record that has many outside its layout. Up to {@link #SCANNED} entries, looking at each
 * is as fast as this and needs no memory.
 *
 * <p>A table is an array of chars, each the position of an entry plus one or 0 for an empty cell: open addressing,
 * at most half full. An entry's cell comes from its kind and the bits of its name's hash that the record keeps.
 */
final class NameIndex {

    /** The most entries that are looked at one by one. */
    static final int SCANNED = 32;
    /** The most entries a table is made for: a position plus one has to fit a char. */
    static final int MAX_ENTRIES = Character.MAX_VALUE;

    private NameIndex() {}

    /**
     * A table for {@code capacity} entries that has the first {@code size}, or null if that is too many.
     *
     * @param cells the entries from the start of the array, as {@link UnitRecord} keeps them
     */
    static char[] of(long[] cells, int size, int capacity) {
        if (capacity > MAX_ENTRIES) {
            return null;
        }
        char[] table = new char[Integer.highestOneBit(capacity * 2 - 1) << 1];
        for (int i = 0; i < size; i++) {
            add(table, cells[i], i);
        }
        return table;
    }

    /** Whether a table is large enough for {@code capacity} entries. */
    static boolean fits(char[] table, int capacity) {
        return capacity <= Math.min(table.length / 2, MAX_ENTRIES);
    }

    static void add(char[] table, long entry, int position) {
        int cell = cell(table, entry);
        while (table[cell] != 0) {
            cell = next(table, cell);
        }
        table[cell] = (char) (position + 1);
    }

    /** The cell to look at first for an entry. */
    static int cell(char[] table, long entry) {
        return cell(table.length, entry);
    }

    /** The same for any table whose size is a power of two. */
    static int cell(int length, long entry) {
        int hash = (int) (entry >>> UnitRecord.HASH_SHIFT) << 2 | UnitRecord.kind(entry);
        return (hash * 0x9E3779B9) >>> (Integer.numberOfLeadingZeros(length) + 1);
    }

    static int next(char[] table, int cell) {
        return (cell + 1) & (table.length - 1);
    }
}
