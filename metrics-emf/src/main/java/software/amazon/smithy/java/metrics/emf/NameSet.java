/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

import java.util.Arrays;

/** The members an event has so far, each with a mark that says what it is. Open addressing, reused. */
final class NameSet {

    private static final int FIRST_CAPACITY = 64;

    private String[] names = new String[FIRST_CAPACITY];
    private byte[] marks = new byte[FIRST_CAPACITY];
    private int size;

    /** The mark of a name, or 0 if it is not there. */
    int get(String name) {
        int at = find(name);
        return names[at] == null ? 0 : marks[at];
    }

    /** Adds a name if it is not there. Returns the mark it had, or 0 if it was added. */
    int add(String name, int mark) {
        int at = find(name);
        if (names[at] != null) {
            return marks[at];
        }
        names[at] = name;
        marks[at] = (byte) mark;
        if (++size > names.length / 2) {
            grow();
        }
        return 0;
    }

    private int find(String name) {
        int mask = names.length - 1;
        int hash = name.hashCode();
        int at = (hash ^ hash >>> 16) & mask;
        while (names[at] != null && !names[at].equals(name)) {
            at = at + 1 & mask;
        }
        return at;
    }

    private void grow() {
        String[] oldNames = names;
        byte[] oldMarks = marks;
        names = new String[oldNames.length * 2];
        marks = new byte[oldNames.length * 2];
        for (int i = 0; i < oldNames.length; i++) {
            if (oldNames[i] != null) {
                int at = find(oldNames[i]);
                names[at] = oldNames[i];
                marks[at] = oldMarks[i];
            }
        }
    }

    void clear() {
        if (size != 0) {
            Arrays.fill(names, null);
            size = 0;
        }
    }

    int capacity() {
        return names.length;
    }
}
