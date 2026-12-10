/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.api;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.List;
import software.amazon.smithy.java.codecs.commons.CompactStringAccess;

/**
 * HTTP header utilities.
 */
public final class HeaderUtils {
    private static final VarHandle LONGS = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    // Header name lookup table: 0=invalid, 1=valid lower, 2=valid upper.
    private static final byte[] HEADER_NAME_TABLE = new byte[128];

    static {
        for (char c = 'a'; c <= 'z'; c++) {
            HEADER_NAME_TABLE[c] = 1;
        }
        for (char c = 'A'; c <= 'Z'; c++) {
            HEADER_NAME_TABLE[c] = 2;
        }
        String validChars = "!#$%&'*+-.0123456789^_`|~";
        for (int i = 0; i < validChars.length(); i++) {
            HEADER_NAME_TABLE[validChars.charAt(i)] = 1;
        }
    }

    private HeaderUtils() {}

    /**
     * Parses the values of a Content-Length header (RFC 9110 Section 8.6).
     *
     * <p>Each value may be a comma-separated list, as when repeated headers are combined. Every element must be
     * {@code 1*DIGIT}, optionally surrounded by SP or HTAB, and all elements must be the same number. Leading zeros
     * are allowed.
     *
     * @param values the Content-Length header values
     * @return the length, or -1 if there are no values, or any element is empty, not a number, larger than
     *         {@link Long#MAX_VALUE}, or different from another element
     */
    public static long parseContentLength(List<String> values) {
        long result = -1;
        for (String value : values) {
            int start = 0;
            while (true) {
                int comma = value.indexOf(',', start);
                int end = comma < 0 ? value.length() : comma;
                long parsed = parseContentLengthElement(value, start, end);
                if (parsed < 0 || (result >= 0 && parsed != result)) {
                    return -1;
                }
                result = parsed;
                if (comma < 0) {
                    break;
                }
                start = comma + 1;
            }
        }
        return result;
    }

    /**
     * Whether a response with this status, to a request with this method, can contain content.
     *
     * <p>RFC 9110 forbids content in 1xx (Section 15.2), 204 (15.3.5), 205 (15.3.6) and 304 (15.4.5) responses, in
     * responses to HEAD (9.3.2), and in 2xx responses to CONNECT (9.3.6). Methods are case-sensitive (9.1).
     *
     * @param status the response status code
     * @param method the request method
     * @return true if the response can contain content
     */
    public static boolean canContainContent(int status, String method) {
        return status >= 200
                && status != 204
                && status != 205
                && status != 304
                && !"HEAD".equals(method)
                && !isSuccessfulConnect(status, method);
    }

    /**
     * The Content-Length to send on a response, following RFC 9110.
     *
     * <ul>
     *     <li>1xx, 204, and 2xx responses to CONNECT: none, since it's forbidden (Section 8.6).</li>
     *     <li>205: 0, for its empty content (Section 15.3.6).</li>
     *     <li>304 and responses to HEAD: the representation length (Sections 8.6, 9.3.2, 15.4.5), which is the
     *     declared length if there is one, or else the body's length if the body isn't empty. An empty or unknown
     *     body doesn't say what the representation length is, so none is sent.</li>
     *     <li>Otherwise: the body's length, which is authoritative. For a body of unknown length, the declared length
     *     is kept, or none is sent and the transport frames the body.</li>
     * </ul>
     *
     * @param status the response status code
     * @param method the request method
     * @param declared the Content-Length already set on the response, or -1 if absent or invalid
     * @param bodyLength the length of the body, or -1 if unknown
     * @return the Content-Length to send, or -1 to send none
     */
    public static long responseContentLength(int status, String method, long declared, long bodyLength) {
        if (status < 200 || status == 204 || isSuccessfulConnect(status, method)) {
            return -1;
        } else if (status == 205) {
            return 0;
        } else if (status == 304 || "HEAD".equals(method)) {
            return declared >= 0 ? declared : bodyLength > 0 ? bodyLength : -1;
        }
        return bodyLength >= 0 ? bodyLength : declared;
    }

    private static boolean isSuccessfulConnect(int status, String method) {
        return status >= 200 && status < 300 && "CONNECT".equals(method);
    }

    private static long parseContentLengthElement(String value, int start, int end) {
        while (start < end && isOws(value.charAt(start))) {
            start++;
        }
        while (end > start && isOws(value.charAt(end - 1))) {
            end--;
        }
        if (start == end) {
            return -1;
        }
        long result = 0;
        for (int i = start; i < end; i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9' || result > (Long.MAX_VALUE - (c - '0')) / 10) {
                return -1;
            }
            result = result * 10 + (c - '0');
        }
        return result;
    }

    private static boolean isOws(char c) {
        return c == ' ' || c == '\t';
    }

    /**
     * Normalizes an HTTP header name by trimming OWS (SP/HTAB), converting ASCII uppercase to lowercase, and
     * validating per RFC 7230 token rules.
     *
     * @param name the header name to normalize
     * @return the normalized header name, or the original instance if already normalized
     * @throws IllegalArgumentException if the name is empty, whitespace-only, or contains invalid characters
     */
    static String normalizeName(String name) {
        // Simulate String.trim(), but we only want to trim leading and trailing ' ' and '\t'.
        int len = name.length();
        int end = len - 1;
        int start = trimStart(name, end);
        end = trimEnd(name, start);
        if (start > end) {
            throw new IllegalArgumentException("Header name is empty or whitespace-only");
        }

        // Ensure each character is valid and see if any are uppercase.
        boolean needsLower = false;
        for (int i = start; i <= end; i++) {
            char c = name.charAt(i);
            if (c >= 128) {
                throw invalidHeaderNameChar(name);
            }
            byte b = HEADER_NAME_TABLE[c];
            if (b == 0) {
                throw invalidHeaderNameChar(name);
            } else if (b == 2) {
                needsLower = true;
            }
        }

        // No lower casing needed means trim or return as-is.
        if (!needsLower) {
            return start == 0 && end == len - 1
                    ? name
                    : name.substring(start, end + 1);
        }

        // needs lowercasing and possible trimming.
        char[] chars = new char[end - start + 1];
        for (int src = start, dst = 0; src <= end; src++, dst++) {
            char c = name.charAt(src);
            chars[dst] = HEADER_NAME_TABLE[c] == 2 ? (char) (c + 32) : c;
        }

        return new String(chars);
    }

    /**
     * Normalizes an HTTP header value by trimming leading/trailing OWS (SP/HTAB) and validating per RFC 7230
     * field-content rules.
     *
     * <p>Interior SP/HTAB are allowed. CR, LF, and other control characters are rejected. Empty values are permitted
     * per RFC 7230.
     *
     * @param value the header value to normalize
     * @return the normalized header value, or the original instance if already normalized
     * @throws IllegalArgumentException if the value contains invalid characters
     */
    public static String normalizeValue(String value) {
        byte[] latin1 = CompactStringAccess.latin1Bytes(value);
        return latin1 == null ? normalizeUtf16Value(value) : normalizeLatin1Value(value, latin1);
    }

    private static String normalizeLatin1Value(String value, byte[] latin1) {
        int length = latin1.length;
        if (length == 0) {
            return value;
        }

        // Detect bytes below 0x20 or equal to 0x7F. Check flagged words byte by byte to allow tabs.
        int i = 0;
        for (; i + 8 <= length; i += 8) {
            long x = (long) LONGS.get(latin1, i);
            long below = (x - 0x2020202020202020L) & ~x;
            long xorDel = x ^ 0x7F7F7F7F7F7F7F7FL;
            long isDel = (xorDel - 0x0101010101010101L) & ~xorDel;
            if (((below | isDel) & 0x8080808080808080L) != 0L) {
                checkLatin1Chars(value, latin1, i, i + 8);
            }
        }
        checkLatin1Chars(value, latin1, i, length);

        int start = 0;
        while (start < length && (latin1[start] == ' ' || latin1[start] == '\t')) {
            start++;
        }
        if (start == length) {
            return "";
        }
        int end = length - 1;
        while (end > start && (latin1[end] == ' ' || latin1[end] == '\t')) {
            end--;
        }
        return start == 0 && end == length - 1 ? value : value.substring(start, end + 1);
    }

    private static void checkLatin1Chars(String value, byte[] latin1, int from, int to) {
        for (int i = from; i < to; i++) {
            int c = latin1[i] & 0xff;
            if ((c < 0x20 && c != '\t') || c == 0x7f) {
                throw invalidHeaderValueChar(value);
            }
        }
    }

    private static String normalizeUtf16Value(String value) {
        int len = value.length();
        if (len == 0) {
            return value;
        }

        // Peek at the boundaries to detect whether trimming is needed.
        char first = value.charAt(0);
        char last = value.charAt(len - 1);
        boolean trimNeeded = first == ' ' || first == '\t' || last == ' ' || last == '\t';

        // Ensure valid chars match obs-text
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c > 0xFF || (c < 0x20 && c != '\t') || c == 0x7F) {
                throw invalidHeaderValueChar(value);
            }
        }

        if (!trimNeeded) {
            return value;
        }

        int end = len - 1;
        int start = trimStart(value, end);
        end = trimEnd(value, start);
        if (start > end) {
            return "";
        }

        return value.substring(start, end + 1);
    }

    private static int trimStart(String s, int end) {
        for (int start = 0; start <= end; start++) {
            char c = s.charAt(start);
            if (c != ' ' && c != '\t') {
                return start;
            }
        }
        return end + 1;
    }

    private static int trimEnd(String s, int start) {
        for (int end = s.length() - 1; end >= start; end--) {
            char c = s.charAt(end);
            if (c != ' ' && c != '\t') {
                return end;
            }
        }
        return start - 1;
    }

    private static IllegalArgumentException invalidHeaderNameChar(String value) {
        return new IllegalArgumentException("Invalid header name: " + value);
    }

    private static IllegalArgumentException invalidHeaderValueChar(String value) {
        return new IllegalArgumentException("Invalid header value: " + value);
    }
}
