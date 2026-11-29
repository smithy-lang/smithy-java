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

    /**
     * Whether bytes are a valid authority for an absolute-form request target: {@code host [ ":" port ]} with no
     * userinfo. The host is a registered name, an IPv4 address or a bracketed IP literal, and must not be empty;
     * the port, if present, is up to five digits.
     */
    public static boolean isValidAuthority(byte[] b, int start, int end) {
        if (start >= end) {
            return false;
        }
        int hostEnd;
        if (b[start] == '[') {
            int close = start + 1;
            while (close < end && b[close] != ']') {
                close++;
            }
            if (close == end || !isIpv6Address(b, start + 1, close)) {
                return false;
            }
            hostEnd = close + 1;
        } else {
            hostEnd = start;
            while (hostEnd < end && b[hostEnd] != ':') {
                int c = b[hostEnd];
                if (c == '%') {
                    if (hostEnd + 2 >= end || hexDigit(b[hostEnd + 1]) < 0 || hexDigit(b[hostEnd + 2]) < 0) {
                        return false;
                    }
                    hostEnd += 3;
                    continue;
                }
                if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z'
                        || c >= '0' && c <= '9'
                        || c == '.'
                        || c == '-'
                        || c == '_'
                        || c == '~')) {
                    return false;
                }
                hostEnd++;
            }
            if (hostEnd == start) {
                return false;
            }
        }
        if (hostEnd == end) {
            return true;
        }
        if (b[hostEnd] != ':' || end - hostEnd - 1 > 5) {
            return false;
        }
        for (int i = hostEnd + 1; i < end; i++) {
            if (b[i] < '0' || b[i] > '9') {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether bytes are an IPv6 address as written inside brackets: groups of one to four hex digits separated
     * by colons, at most one {@code ::} standing for one or more zero groups, eight groups in all, optionally
     * ending in a dotted IPv4 address that takes the place of the last two groups.
     */
    static boolean isIpv6Address(byte[] b, int start, int end) {
        int groups = 0;
        boolean compressed = false;
        int i = start;
        if (i + 1 < end && b[i] == ':' && b[i + 1] == ':') {
            compressed = true;
            i += 2;
        }
        while (i < end) {
            int groupStart = i;
            while (i < end && hexDigit(b[i]) >= 0) {
                i++;
            }
            int length = i - groupStart;
            if (i < end && b[i] == '.') {
                // A trailing IPv4 address: it must run to the end.
                if (!isIpv4Address(b, groupStart, end)) {
                    return false;
                }
                groups += 2;
                i = end;
                break;
            }
            if (length == 0 || length > 4) {
                return false;
            }
            groups++;
            if (i == end) {
                break;
            }
            if (b[i] != ':') {
                return false;
            }
            i++;
            if (i < end && b[i] == ':') {
                if (compressed) {
                    return false;
                }
                compressed = true;
                i++;
            } else if (i == end) {
                // A single trailing colon.
                return false;
            }
        }
        return compressed ? groups < 8 : groups == 8;
    }

    private static boolean isIpv4Address(byte[] b, int start, int end) {
        int parts = 0;
        int i = start;
        while (i < end) {
            int value = 0;
            int digits = 0;
            int first = i;
            while (i < end && b[i] >= '0' && b[i] <= '9') {
                value = value * 10 + (b[i] - '0');
                if (++digits > 3) {
                    return false;
                }
                i++;
            }
            // No leading zeros: "01" could be read as octal by something downstream.
            if (digits == 0 || value > 255 || (digits > 1 && b[first] == '0')) {
                return false;
            }
            parts++;
            if (i == end) {
                break;
            }
            if (b[i] != '.' || i + 1 == end) {
                return false;
            }
            i++;
        }
        return parts == 4;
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
