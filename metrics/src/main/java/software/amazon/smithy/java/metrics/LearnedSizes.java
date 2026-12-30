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
 * synchronization, and names that share a cell share a guess. It holds numbers and no names. Of the records that
 * a guess does not suit, one in {@value #LEARN_ONE_IN} changes it, so threads do not keep writing here when sizes
 * differ from record to record, and the guess suits most of them.
 */
final class LearnedSizes {

    /** What a record starts with if nothing is known. */
    static final int DEFAULT = 8;
    /** The largest guess, as a wrong one is paid for by others. A larger record grows from here. */
    static final int MAX = 256;
    static final int LEARN_ONE_IN = 64;

    /** Each cell a size in units of {@link #DEFAULT}, less one. */
    private static final byte[] SIZES = new byte[1024];

    private LearnedSizes() {}

    /** The capacity to start with for a record whose first entry is this. */
    static int of(long entry) {
        return capacity(SIZES[NameIndex.cell(SIZES.length, entry)]);
    }

    /**
     * Learns from a record that is done.
     *
     * @param first its first entry
     * @param size how many entries it had, at least one
     * @param chance any number that differs from record to record
     */
    static void learn(long first, int size, long chance) {
        int wanted = Math.min((size + DEFAULT - 1) & -DEFAULT, MAX);
        int cell = NameIndex.cell(SIZES.length, first);
        int learned = capacity(SIZES[cell]);
        // Too small, or less than half used.
        if ((wanted > learned || size * 2 < learned) && isChosen(chance)) {
            SIZES[cell] = (byte) (wanted / DEFAULT - 1);
        }
    }

    /** True for one number in {@value #LEARN_ONE_IN}. */
    private static boolean isChosen(long chance) {
        return (chance * 0x9E3779B97F4A7C15L) >>> 58 == 0;
    }

    private static int capacity(byte cell) {
        return ((cell & 0xFF) + 1) * DEFAULT;
    }
}
