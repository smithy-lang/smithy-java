/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

import java.util.Arrays;

/** Bytes of JSON that are being written. Grows, and is reused. */
final class JsonBuffer {

    private static final byte[] HEX = {'0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'};
    static final char REPLACEMENT = '\uFFFD';
    private static final int LONGEST_LONG = 20;
    /** Up to here every whole number in a double is exact and is shorter as an integer. */
    private static final double EXACT = 0x1p53;

    byte[] bytes;
    int length;

    JsonBuffer(int capacity) {
        bytes = new byte[capacity];
    }

    private void require(long more) {
        if (more > bytes.length - length) {
            long needed = length + more;
            if (needed > Integer.MAX_VALUE - 8) {
                throw new IllegalStateException("The event is too large");
            }
            bytes = Arrays.copyOf(bytes, (int) Math.min(Integer.MAX_VALUE - 8L, Math.max(needed, bytes.length * 2L)));
        }
    }

    void write(byte b) {
        require(1);
        bytes[length++] = b;
    }

    void write(char ascii) {
        write((byte) ascii);
    }

    void write(byte[] source) {
        write(source, 0, source.length);
    }

    void write(JsonBuffer source) {
        write(source.bytes, 0, source.length);
    }

    void write(byte[] source, int offset, int count) {
        require(count);
        System.arraycopy(source, offset, bytes, length, count);
        length += count;
    }

    /**
     * A string with its quotes. Control characters are escaped, so there is never a newline in the output.
     *
     * @return false if half of a surrogate pair was replaced, so that another text can look the same
     */
    boolean writeString(String text) {
        boolean asGiven = true;
        int chars = text.length();
        // Each char is at most 6 bytes: an escape. Three are enough for most, but then each write needs a check.
        require(chars * 6L + 2);
        byte[] to = bytes;
        int at = length;
        to[at++] = '"';
        for (int i = 0; i < chars; i++) {
            char c = text.charAt(i);
            if (c < 0x80) {
                if (c == '"' || c == '\\') {
                    to[at++] = '\\';
                    to[at++] = (byte) c;
                } else if (c >= ' ') {
                    to[at++] = (byte) c;
                } else {
                    to[at++] = '\\';
                    to[at++] = 'u';
                    to[at++] = '0';
                    to[at++] = '0';
                    to[at++] = HEX[c >>> 4];
                    to[at++] = HEX[c & 0xF];
                }
            } else if (c < 0x800) {
                to[at++] = (byte) (0xC0 | c >>> 6);
                to[at++] = (byte) (0x80 | c & 0x3F);
            } else if (!Character.isSurrogate(c)) {
                at = threeBytes(to, at, c);
            } else if (Character.isHighSurrogate(c) && i + 1 < chars && Character.isLowSurrogate(text.charAt(i + 1))) {
                int point = Character.toCodePoint(c, text.charAt(++i));
                to[at++] = (byte) (0xF0 | point >>> 18);
                to[at++] = (byte) (0x80 | point >>> 12 & 0x3F);
                to[at++] = (byte) (0x80 | point >>> 6 & 0x3F);
                to[at++] = (byte) (0x80 | point & 0x3F);
            } else {
                // Half a character cannot be written in UTF-8.
                at = threeBytes(to, at, REPLACEMENT);
                asGiven = false;
            }
        }
        to[at++] = '"';
        length = at;
        return asGiven;
    }

    private static int threeBytes(byte[] to, int at, char c) {
        to[at] = (byte) (0xE0 | c >>> 12);
        to[at + 1] = (byte) (0x80 | c >>> 6 & 0x3F);
        to[at + 2] = (byte) (0x80 | c & 0x3F);
        return at + 3;
    }

    void writeLong(long value) {
        require(LONGEST_LONG);
        if (value < 0) {
            bytes[length++] = '-';
            if (value == Long.MIN_VALUE) {
                // Has no positive counterpart.
                bytes[length++] = '9';
                value = 223372036854775808L;
            } else {
                value = -value;
            }
        }
        int end = length + digits(value);
        length = end;
        do {
            bytes[--end] = (byte) ('0' + value % 10);
            value /= 10;
        } while (value != 0);
    }

    private static int digits(long value) {
        int digits = 1;
        for (long limit = 10; digits < 19 && value >= limit; limit *= 10) {
            digits++;
        }
        return digits;
    }

    /** A finite number. */
    void writeDouble(double value) {
        if (value == Math.rint(value) && Math.abs(value) <= EXACT) {
            writeLong((long) value);
            return;
        }
        // Digits, a sign, a point and an E: all legal in JSON, and all ASCII.
        String text = Double.toString(value);
        int chars = text.length();
        require(chars);
        for (int i = 0; i < chars; i++) {
            bytes[length++] = (byte) text.charAt(i);
        }
    }

    /** A finite number divided by a power of ten. */
    void writeScaled(double value, int decimals, long power) {
        if (value == Math.rint(value) && Math.abs(value) <= EXACT) {
            writeScaled((long) value, decimals, power);
        } else {
            writeDouble(value / power);
        }
    }

    /**
     * A whole number divided by a power of ten, exactly.
     *
     * @param decimals the power: 6 to write nanoseconds in milliseconds
     * @param power 10 to the power of {@code decimals}
     */
    void writeScaled(long value, int decimals, long power) {
        long whole = value / power;
        long fraction = Math.abs(value % power);
        require(LONGEST_LONG * 2);
        if (value < 0 && whole == 0) {
            bytes[length++] = '-';
        }
        writeLong(whole);
        if (fraction == 0) {
            return;
        }
        bytes[length++] = '.';
        while (fraction % 10 == 0) {
            fraction /= 10;
            decimals--;
        }
        for (int at = length + decimals - 1; at >= length; at--) {
            bytes[at] = (byte) ('0' + fraction % 10);
            fraction /= 10;
        }
        length += decimals;
    }
}
