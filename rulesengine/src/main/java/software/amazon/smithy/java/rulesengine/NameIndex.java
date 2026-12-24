/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

/**
 * Register indexes by name, in two parallel arrays with open addressing. Cheaper to build than a
 * {@code HashMap<String, Integer>}, which allocates a node and a boxed value per name, and as cheap to read.
 *
 * <p>Not thread safe while being built. Once built and published with the program that holds it, it is only
 * read.
 */
final class NameIndex {
    private String[] keys;
    private int[] values;
    private int size;

    /**
     * @param expected how many names are expected; the index grows past this if needed.
     */
    NameIndex(int expected) {
        int capacity = 8;
        while (capacity < expected * 2) {
            capacity <<= 1;
        }
        keys = new String[capacity];
        values = new int[capacity];
    }

    /**
     * Gets the value of a name.
     *
     * @param name the name.
     * @return the value, or -1 if the name is absent.
     */
    int get(String name) {
        String[] keys = this.keys;
        int mask = keys.length - 1;
        int i = slot(name, mask);
        String key;
        while ((key = keys[i]) != null) {
            if (key.equals(name)) {
                return values[i];
            }
            i = (i + 1) & mask;
        }
        return -1;
    }

    /**
     * Adds a name unless it is present.
     *
     * @param name the name.
     * @param value its value, not negative.
     * @return the value already held for the name, or -1 if it was added.
     */
    int putIfAbsent(String name, int value) {
        int mask = keys.length - 1;
        int i = slot(name, mask);
        String key;
        while ((key = keys[i]) != null) {
            if (key.equals(name)) {
                return values[i];
            }
            i = (i + 1) & mask;
        }
        keys[i] = name;
        values[i] = value;
        if (++size * 2 > keys.length) {
            grow();
        }
        return -1;
    }

    int size() {
        return size;
    }

    private void grow() {
        String[] oldKeys = keys;
        int[] oldValues = values;
        keys = new String[oldKeys.length * 2];
        values = new int[oldKeys.length * 2];
        int mask = keys.length - 1;
        for (int j = 0; j < oldKeys.length; j++) {
            String key = oldKeys[j];
            if (key != null) {
                int i = slot(key, mask);
                while (keys[i] != null) {
                    i = (i + 1) & mask;
                }
                keys[i] = key;
                values[i] = oldValues[j];
            }
        }
    }

    private static int slot(String name, int mask) {
        int h = name.hashCode();
        return (h ^ (h >>> 16)) & mask;
    }
}
