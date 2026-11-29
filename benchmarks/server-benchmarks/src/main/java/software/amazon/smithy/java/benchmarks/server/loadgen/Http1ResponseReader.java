/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Frames HTTP/1.1 responses on one connection and discards or returns each response.
 * Supports Content-Length, chunked transfer encoding, connection closure, and interim 1xx responses.
 * HEAD, 204, and 304 responses have no body.
 */
public final class Http1ResponseReader {

    static final int MAX_HEAD_BYTES = Http1Head.MAX_BYTES;
    private static final int INITIAL_BUFFER = 16 * 1024;

    private final InputStream in;
    private byte[] buf = new byte[INITIAL_BUFFER];
    private int pos;
    private int limit;

    private final Http1Head head = new Http1Head();
    private long bodyBytes;

    public Http1ResponseReader(InputStream in) {
        this.in = in;
    }

    /**
     * Reads one response and discards it.
     *
     * @param headRequest true if the request was a HEAD, whose response has headers but no body
     * @return the status code
     * @throws IOException if the response is malformed, the connection closes early, or the body has no length
     */
    public int skip(boolean headRequest) throws IOException {
        readHead(null);
        readBody(headRequest, null);
        return head.status;
    }

    /** Reads one response and returns its status, headers and body. */
    public RawResponse read(boolean headRequest) throws IOException {
        List<Map.Entry<String, String>> headers = new ArrayList<>();
        readHead(headers);
        var body = new ByteArrayOutputStream();
        readBody(headRequest, body);
        return new RawResponse(head.status, List.copyOf(headers), body.toByteArray());
    }

    /** Number of header lines in the last response. */
    public int headerCount() {
        return head.headerCount;
    }

    /** Body bytes of the last response, after removing chunk framing. Zero for a response without a body. */
    public long bodyBytes() {
        return bodyBytes;
    }

    /**
     * True if bytes that belong to no response read so far are already buffered. Between a response and the next
     * request there should be none: anything there means the server sent more than it was asked for.
     */
    public boolean hasUnreadBytes() {
        return pos < limit;
    }

    /** True if the last response asked for the connection to be closed, so it cannot carry another request. */
    public boolean connectionClose() {
        return head.connectionClose;
    }

    private void readHead(List<Map.Entry<String, String>> headers) throws IOException {
        while (true) {
            int end = findHeadEnd();
            head.parse(buf, pos, end, headers);
            pos = end;
            // Interim responses precede the real one. 101 switches protocols and is final for HTTP/1.1 framing.
            if (head.isFinal()) {
                return;
            }
            if (headers != null) {
                headers.clear();
            }
        }
    }

    private int findHeadEnd() throws IOException {
        int scan = pos;
        while (true) {
            int end = Http1Head.findEnd(buf, scan, limit);
            if (end >= 0) {
                return end;
            }
            scan = Math.max(scan, limit - 3);
            int consumed = pos;
            fillHead();
            // fillHead may compact the buffer, which moves everything down by the old pos.
            scan -= consumed - pos;
        }
    }

    private void fillHead() throws IOException {
        if (limit == buf.length) {
            if (pos > 0) {
                System.arraycopy(buf, pos, buf, 0, limit - pos);
                limit -= pos;
                pos = 0;
            } else if (buf.length >= MAX_HEAD_BYTES) {
                throw new IOException("Response head exceeds " + MAX_HEAD_BYTES + " bytes");
            } else {
                byte[] bigger = new byte[Math.min(MAX_HEAD_BYTES, buf.length * 2)];
                System.arraycopy(buf, 0, bigger, 0, limit);
                buf = bigger;
            }
        }
        int n = in.read(buf, limit, buf.length - limit);
        if (n < 0) {
            throw new EOFException(limit == pos
                    ? "Connection closed before a response arrived"
                    : "Connection closed in the middle of a response head");
        }
        limit += n;
    }

    private void readBody(boolean headRequest, ByteArrayOutputStream sink) throws IOException {
        bodyBytes = 0;
        if (head.bodyless(headRequest)) {
            return;
        }
        if (head.chunked) {
            readChunked(sink);
        } else if (head.contentLength >= 0) {
            consume(head.contentLength, sink);
        } else if (sink != null) {
            // Delimited by connection close. Usable for a single checked exchange, never for replay.
            head.connectionClose = true;
            readToEnd(sink);
        } else {
            throw new IOException("Response has neither Content-Length nor chunked encoding, so the connection "
                    + "cannot be reused (status " + head.status + ")");
        }
    }

    private void readChunked(ByteArrayOutputStream sink) throws IOException {
        while (true) {
            long size = readChunkSize();
            if (size == 0) {
                skipTrailers();
                return;
            }
            consume(size, sink);
            if (next() != '\r' || next() != '\n') {
                throw new IOException("Chunk data is not followed by CRLF");
            }
        }
    }

    private long readChunkSize() throws IOException {
        long size = 0;
        int digits = 0;
        boolean extension = false;
        while (true) {
            int b = next();
            if (b == '\r') {
                // The line ends with CRLF and nothing else: a lone CR or LF would shift the framing.
                if (next() != '\n') {
                    throw new IOException("Malformed chunk size line");
                }
                break;
            }
            if (b == '\n') {
                throw new IOException("Malformed chunk size line");
            }
            if (extension) {
                continue;
            }
            if (b == ';' || b == ' ' || b == '\t') {
                extension = true;
                continue;
            }
            int digit = Character.digit(b, 16);
            if (digit < 0 || ++digits > 15) {
                throw new IOException("Malformed chunk size");
            }
            size = size * 16 + digit;
        }
        if (digits == 0) {
            throw new IOException("Empty chunk size");
        }
        return size;
    }

    private void skipTrailers() throws IOException {
        int lineLength = 0;
        while (true) {
            int b = next();
            if (b == '\n') {
                if (lineLength == 0) {
                    return;
                }
                lineLength = 0;
            } else if (b != '\r') {
                lineLength++;
            }
        }
    }

    private void consume(long count, ByteArrayOutputStream sink) throws IOException {
        long remaining = count;
        while (remaining > 0) {
            if (pos == limit) {
                fillBody();
            }
            int n = (int) Math.min(remaining, limit - pos);
            if (sink != null) {
                sink.write(buf, pos, n);
            }
            pos += n;
            remaining -= n;
        }
        bodyBytes += count;
    }

    private void readToEnd(ByteArrayOutputStream sink) throws IOException {
        bodyBytes += limit - pos;
        sink.write(buf, pos, limit - pos);
        pos = limit = 0;
        int n;
        while ((n = in.read(buf, 0, buf.length)) >= 0) {
            sink.write(buf, 0, n);
            bodyBytes += n;
        }
    }

    private int next() throws IOException {
        if (pos == limit) {
            fillBody();
        }
        return buf[pos++] & 0xff;
    }

    /** Body bytes need not stay contiguous, so an empty buffer can be refilled from its start. */
    private void fillBody() throws IOException {
        int n = in.read(buf, 0, buf.length);
        if (n < 0) {
            throw new EOFException("Connection closed in the middle of a response body");
        }
        pos = 0;
        limit = n;
    }

}
