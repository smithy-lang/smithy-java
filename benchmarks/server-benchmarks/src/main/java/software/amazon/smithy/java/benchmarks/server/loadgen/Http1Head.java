/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * The head of one HTTP/1.1 response: its status and what its header fields say about framing. Shared by the
 * blocking reader and the incremental parser, so both apply the same checks.
 */
final class Http1Head {

    static final int MAX_BYTES = 64 * 1024;

    int status;
    /** The Content-Length, or -1 if the response has none. */
    long contentLength;
    boolean chunked;
    boolean connectionClose;
    int headerCount;

    private byte[] buf;

    /** True for a head that ends the exchange: interim 1xx responses other than 101 precede the real one. */
    boolean isFinal() {
        return status >= 200 || status == 101;
    }

    /** True if a response with this head has no body, whatever its header fields say. */
    boolean bodyless(boolean headRequest) {
        return headRequest || status == 204 || status == 304 || status < 200;
    }

    /**
     * The index just after the blank line that ends a head, or -1 if {@code buf[from, limit)} does not hold one.
     */
    static int findEnd(byte[] buf, int from, int limit) {
        for (int scan = from; scan + 3 < limit; scan++) {
            if (buf[scan] == '\r' && buf[scan + 1] == '\n' && buf[scan + 2] == '\r' && buf[scan + 3] == '\n') {
                return scan + 4;
            }
        }
        return -1;
    }

    /**
     * Parses the head in {@code bytes[start, end)}, which ends with a blank line.
     *
     * @param headers if not null, receives every header field in order
     */
    void parse(byte[] bytes, int start, int end, List<Map.Entry<String, String>> headers) throws IOException {
        this.buf = bytes;
        try {
            parseHead(start, end, headers);
        } finally {
            this.buf = null;
        }
    }

    private void parseHead(int start, int end, List<Map.Entry<String, String>> headers) throws IOException {
        if (end - start < 14
                || buf[start] != 'H'
                || buf[start + 1] != 'T'
                || buf[start + 2] != 'T'
                || buf[start + 3] != 'P'
                || buf[start + 4] != '/'
                || buf[start + 5] != '1'
                || buf[start + 6] != '.'
                || (buf[start + 7] != '0' && buf[start + 7] != '1')
                || buf[start + 8] != ' '
                // Exactly three digits: a space or the end of the line must follow them.
                || (buf[start + 12] != ' ' && buf[start + 12] != '\r')) {
            throw new IOException("Not an HTTP/1.x status line: " + preview(start, end));
        }
        int code = 0;
        for (int i = start + 9; i < start + 12; i++) {
            int digit = buf[i] - '0';
            if (digit < 0 || digit > 9) {
                throw new IOException("Malformed status code: " + preview(start, end));
            }
            code = code * 10 + digit;
        }
        status = code;
        contentLength = -1;
        chunked = false;
        // Connection and Transfer-Encoding may each be repeated; their fields form one token list.
        boolean close = false;
        boolean keepAlive = false;
        boolean transferEncoding = false;
        boolean chunkedIsFinal = false;
        boolean otherCoding = false;

        headerCount = 0;
        int line = indexOfCrlf(start, end) + 2;
        while (line < end - 2) {
            headerCount++;
            int lineEnd = indexOfCrlf(line, end);
            int colon = line;
            while (colon < lineEnd && buf[colon] != ':') {
                colon++;
            }
            if (colon == lineEnd) {
                throw new IOException("Header line without a colon: " + preview(line, lineEnd));
            }
            // "Content-Length : 3" would otherwise not be recognised as a length and the body misframed.
            if (colon == line || buf[colon - 1] == ' ' || buf[colon - 1] == '\t') {
                throw new IOException("Malformed header name: " + preview(line, lineEnd));
            }
            int valueStart = colon + 1;
            while (valueStart < lineEnd && (buf[valueStart] == ' ' || buf[valueStart] == '\t')) {
                valueStart++;
            }
            int valueEnd = lineEnd;
            while (valueEnd > valueStart && (buf[valueEnd - 1] == ' ' || buf[valueEnd - 1] == '\t')) {
                valueEnd--;
            }
            if (nameIs(line, colon, "content-length")) {
                long length = parseLength(valueStart, valueEnd);
                if (contentLength >= 0 && contentLength != length) {
                    throw new IOException("Conflicting Content-Length headers");
                }
                contentLength = length;
            } else if (nameIs(line, colon, "transfer-encoding")) {
                // Present even if it lists no coding: such a field is rejected below, not ignored.
                transferEncoding = true;
                for (int token = valueStart; token < valueEnd;) {
                    int tokenEnd = tokenEnd(token, valueEnd);
                    int from = trimStart(token, tokenEnd);
                    int to = trimEnd(from, tokenEnd);
                    if (to > from) {
                        if (tokenIs(from, to, "chunked")) {
                            // A coding after chunked means chunked was not the final one.
                            otherCoding |= chunkedIsFinal;
                            chunkedIsFinal = true;
                        } else {
                            otherCoding = true;
                            chunkedIsFinal = false;
                        }
                    }
                    token = tokenEnd + 1;
                }
            } else if (nameIs(line, colon, "connection")) {
                for (int token = valueStart; token < valueEnd;) {
                    int tokenEnd = tokenEnd(token, valueEnd);
                    int from = trimStart(token, tokenEnd);
                    int to = trimEnd(from, tokenEnd);
                    close |= tokenIs(from, to, "close");
                    keepAlive |= tokenIs(from, to, "keep-alive");
                    token = tokenEnd + 1;
                }
            }
            if (headers != null) {
                headers.add(Map.entry(
                        new String(buf, line, colon - line, StandardCharsets.ISO_8859_1),
                        new String(buf, valueStart, valueEnd - valueStart, StandardCharsets.ISO_8859_1)));
            }
            line = lineEnd + 2;
        }
        // close wins over keep-alive wherever it appears. HTTP/1.0 closes unless it asks to stay open.
        connectionClose = close || (buf[start + 7] == '0' && !keepAlive);
        if (transferEncoding) {
            // Transfer coding decides framing. Anything but a lone chunked coding cannot be framed here, and
            // falling back to Content-Length would leave body bytes on the connection.
            if (otherCoding || !chunkedIsFinal) {
                throw new IOException("Unsupported Transfer-Encoding in response (status " + status + "): only "
                        + "chunked is understood");
            }
            if (contentLength >= 0) {
                throw new IOException("Response has both Transfer-Encoding and Content-Length (status " + status
                        + ")");
            }
            chunked = true;
        }
    }

    private int tokenEnd(int from, int end) {
        int i = from;
        while (i < end && buf[i] != ',') {
            i++;
        }
        return i;
    }

    private int trimStart(int from, int to) {
        while (from < to && (buf[from] == ' ' || buf[from] == '\t')) {
            from++;
        }
        return from;
    }

    private int trimEnd(int from, int to) {
        while (to > from && (buf[to - 1] == ' ' || buf[to - 1] == '\t')) {
            to--;
        }
        return to;
    }

    private boolean tokenIs(int from, int to, String lowerToken) {
        return to - from == lowerToken.length() && regionIs(from, lowerToken);
    }

    private int indexOfCrlf(int from, int end) {
        for (int i = from; i + 1 < end; i++) {
            if (buf[i] == '\r' && buf[i + 1] == '\n') {
                return i;
            }
        }
        return end;
    }

    private boolean nameIs(int start, int end, String lowerName) {
        if (end - start != lowerName.length()) {
            return false;
        }
        for (int i = 0; i < lowerName.length(); i++) {
            if (lower(buf[start + i]) != lowerName.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private boolean regionIs(int start, String lower) {
        for (int i = 0; i < lower.length(); i++) {
            if (lower(buf[start + i]) != lower.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static int lower(byte b) {
        return b >= 'A' && b <= 'Z' ? b + 32 : b;
    }

    private long parseLength(int start, int end) throws IOException {
        if (start == end || end - start > 18) {
            throw new IOException("Invalid Content-Length: " + preview(start, end));
        }
        long value = 0;
        for (int i = start; i < end; i++) {
            int digit = buf[i] - '0';
            if (digit < 0 || digit > 9) {
                throw new IOException("Invalid Content-Length: " + preview(start, end));
            }
            value = value * 10 + digit;
        }
        return value;
    }

    private String preview(int start, int end) {
        return '"' + new String(buf, start, Math.min(end - start, 80), StandardCharsets.ISO_8859_1).strip() + '"';
    }
}
