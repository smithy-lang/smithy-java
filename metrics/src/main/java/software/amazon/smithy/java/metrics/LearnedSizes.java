/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

/**
 * How many entries outside their layout records had that began with the same name, so that the next one starts with
 * arrays of that size. The first name tells the kinds of work apart that share a sink.
 *
 * <p>A size is only a guess: a wrong one costs memory or a copy and nothing else. So this is a small table without
 * synchronization, and names that share a cell share a guess. It holds numbers and no names.
 *
 * <p>The first record that needs less than half of a guess lowers it, and only one in {@value #RAISE_ONE_IN} of
 * those that need more raises it. So small records seldom pay for large ones that begin with the same name, and as
 * a guess has to be raised before it can be lowered again, threads do not keep writing here when sizes differ from
 * record to record.
 */
final class LearnedSizes {

    /** What a record starts with if nothing is known, and the least there is. */
    static final int DEFAULT = 8;
    /** The largest guess, as a wrong one is paid for by others. A larger record grows from here. */
    static final int MAX = 256;
    /** A power of two. */
    static final int RAISE_ONE_IN = 32;

    /** Each cell a size in units of {@link #DEFAULT}, less one. */
    private final byte[] sizes = new byte[1024];

    /** The capacity to start with for a record whose first entry is this. */
    int of(long entry) {
        return capacity(sizes[NameIndex.cell(sizes.length, entry)]);
    }

    /**
     * Learns from a record that is done.
     *
     * @param first its first entry
     * @param size how many entries it had, at least one
     * @param chance any number that differs from record to record
     */
    void learn(long first, int size, long chance) {
        int wanted = Math.min((size + DEFAULT - 1) & -DEFAULT, MAX);
        int cell = NameIndex.cell(sizes.length, first);
        int guess = capacity(sizes[cell]);
        if (wanted > guess ? isChosen(chance) : wanted < guess && size * 2 < guess) {
            sizes[cell] = (byte) (wanted / DEFAULT - 1);
        }
    }

    /** True for one number in {@value #RAISE_ONE_IN}. */
    static boolean isChosen(long chance) {
        return ((chance * 0x9E3779B97F4A7C15L) >>> 32 & (RAISE_ONE_IN - 1)) == 0;
    }

    private static int capacity(byte cell) {
        return ((cell & 0xFF) + 1) * DEFAULT;
    }
}
