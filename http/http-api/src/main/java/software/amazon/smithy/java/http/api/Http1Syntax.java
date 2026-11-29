/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.api;

import software.amazon.smithy.utils.SmithyInternalApi;

/**
 * Byte-level HTTP/1.1 syntax shared by the HTTP client and the server engine.
 *
 * <p>These are small static methods on the parsing hot path of both, written to be inlined.
 */
@SmithyInternalApi
public final class Http1Syntax {

    private static final boolean[] TOKEN = new boolean[256];

    static {
        for (int c = '0'; c <= '9'; c++) {
            TOKEN[c] = true;
        }
        for (int c = 'a'; c <= 'z'; c++) {
            TOKEN[c] = true;
            TOKEN[c - 32] = true;
        }
        for (char c : "!#$%&'*+-.^_`|~".toCharArray()) {
            TOKEN[c] = true;
        }
    }

    private Http1Syntax() {}

    /** Whether the byte is optional whitespace (OWS) per RFC 9110: SP or HTAB. */
    public static boolean isOws(byte b) {
        return b == ' ' || b == '\t';
    }

    /** Whether the byte is a {@code tchar} per RFC 9110: allowed in methods and header names. */
    public static boolean isTokenChar(int b) {
        return TOKEN[b & 0xFF];
    }

    /**
     * Compares bytes with an expected value, ignoring ASCII case.
     *
     * <p>Uses {@code | 0x20} instead of branching, so {@code expected} must consist of lowercase letters, digits
     * and {@code '-'} only, and the bytes must already be known to contain no control characters.
     */
    public static boolean equalsIgnoreCase(byte[] bytes, int start, int end, String expected) {
        if (end - start != expected.length()) {
            return false;
        }
        for (int i = 0; i < expected.length(); i++) {
            byte b = bytes[start + i];
            char c = expected.charAt(i);
            if ((b | 0x20) != c) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether a comma-separated header value contains a token, ignoring ASCII case. The token is subject to the
     * same restrictions as in {@link #equalsIgnoreCase}.
     */
    public static boolean containsToken(byte[] value, int start, int end, String token) {
        int tokenLength = token.length();
        int len = end - start;
        if (len < tokenLength) {
            return false;
        }

        // Fast path: exact match
        if (len == tokenLength && equalsIgnoreCase(value, start, end, token)) {
            return true;
        }

        int tokenStart = start;
        for (int i = start; i <= end; i++) {
            if (i == end || value[i] == ',') {
                int tokenEnd = i;
                while (tokenStart < tokenEnd && isOws(value[tokenStart])) {
                    tokenStart++;
                }
                while (tokenEnd > tokenStart && isOws(value[tokenEnd - 1])) {
                    tokenEnd--;
                }
                if (tokenEnd - tokenStart == tokenLength && equalsIgnoreCase(value, tokenStart, tokenEnd, token)) {
                    return true;
                }
                tokenStart = i + 1;
            }
        }

        return false;
    }

    /** The value of a hexadecimal digit, or -1 if the byte is not one. */
    public static int hexDigit(int b) {
        if (b >= '0' && b <= '9') {
            return b - '0';
        } else if (b >= 'a' && b <= 'f') {
            return 10 + (b - 'a');
        } else if (b >= 'A' && b <= 'F') {
            return 10 + (b - 'A');
        }
        return -1;
    }

    /** Whether a response with this status never has a body, per RFC 9110 Section 6.4.1. */
    public static boolean statusHasNoBody(int statusCode) {
        return statusCode == 204 || statusCode == 304 || (statusCode >= 100 && statusCode < 200);
    }
}
