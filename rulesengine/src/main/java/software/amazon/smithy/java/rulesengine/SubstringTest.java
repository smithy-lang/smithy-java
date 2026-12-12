/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

/**
 * A substring condition tested straight from the BDD loop: does the substring of a register equal an ASCII
 * literal exactly as long as the range, or is it empty.
 *
 * <p>One object per condition keeps the operands together, so a test reads one array slot rather than one in
 * each of five parallel tables. Gives the same answers as {@link EndpointUtils#substringEquals} and
 * {@link EndpointUtils#substringIsEmpty}.
 */
final class SubstringTest {

    private final int register;
    private final int start;
    private final int end;
    private final boolean reverse;
    private final String expected;
    private final boolean empty;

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
