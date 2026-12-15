/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import software.amazon.smithy.java.codecs.commons.CompactStringAccess;

/**
 * A substring condition tested straight from the BDD loop: does the substring of a register equal an ASCII
 * literal exactly as long as the range, or is it empty.
 *
 * <p>Built when the BDD walk first reaches the condition, and held by its {@link BddLink}. Gives the same
 * answers as {@link EndpointUtils#substringEquals} and {@link EndpointUtils#substringIsEmpty}.
 */
final class SubstringTest {

    private final int register;
    private final int start;
    private final int end;
    private final boolean reverse;
    private final String expected;
    private final boolean empty;

    /**
     * Whether a {@code substringEquals} can be tested inline: the expected value is empty (a presence test),
     * or ASCII and exactly as long as the range, the only literals that can match.
     */
    static boolean inlinable(Expr.SubstringEquals s) {
        return inlinable(s.expected(), s.start(), s.end());
    }

    static boolean inlinable(String expected, int start, int end) {
        return expected.isEmpty() || (expected.length() == end - start && CompactStringAccess.isAscii(expected));
    }

    SubstringTest(int register, int start, int end, boolean reverse, String expected) {
        this.register = register;
        this.start = start;
        this.end = end;
        this.reverse = reverse;
        this.expected = expected;
        this.empty = expected.isEmpty();
    }

    boolean test(Object[] registers) {
        String value = (String) registers[register];
        if (empty) {
            return EndpointUtils.substringIsEmpty(value, start, end, reverse);
        }
        if (value == null) {
            return false;
        }
        // The literal is exactly as long as the range, so the range is non-empty and fits when end does.
        int length = value.length();
        if (length < end) {
            return false;
        }
        return value.regionMatches(reverse ? length - end : start, expected, 0, end - start);
    }
}
