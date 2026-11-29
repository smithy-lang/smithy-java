/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Frames HTTP/1.1 responses from bytes as they arrive, for a non-blocking connection. It applies the checks of
 * {@link Http1ResponseReader} and discards the body, keeping only its length.
 *
 * <p>{@link #feed} consumes bytes up to the end of one response and no further, so whatever is left in the buffer
 * after it reports a complete response was sent by the server without being asked for. A response delimited by
 * closing the connection is rejected: the connection could not carry another request.
 */
final class Http1ResponseParser {

    private static final int HEAD = 0;
    private static final int BODY = 1;
    private static final int CHUNK_SIZE = 2;
    private static final int CHUNK_SIZE_LF = 3;
    private static final int CHUNK_DATA = 4;
    private static final int CHUNK_DATA_CR = 5;
    private static final int CHUNK_DATA_LF = 6;
    private static final int TRAILERS = 7;
    private static final int DONE = 8;

    private static final int INITIAL_HEAD = 1024;

    private final Http1Head head = new Http1Head();
    private byte[] headBytes = new byte[INITIAL_HEAD];
    private int headLength;
    /** Where the search for the end of the head resumes. */
    private int headScanned;

    private int state = HEAD;
    private boolean headRequest;
    private long remaining;
    private long bodyBytes;
    private long chunkSize;
    private int chunkDigits;
    private boolean chunkExtension;
    private int trailerLineLength;

    /**
     * Starts a new response.
     *
     * @param headRequest true if the request was a HEAD, whose response has headers but no body
     */
    void reset(boolean headRequest) {
        this.headRequest = headRequest;
        state = HEAD;
        headLength = 0;
        headScanned = 0;
        bodyBytes = 0;
    }

    /** True if no byte of the current response has been consumed. */
    boolean atStart() {
        return state == HEAD && headLength == 0;
    }

    int status() {
        return head.status;
    }

    int headerCount() {
        return head.headerCount;
    }

    /** Body bytes of the response, after removing chunk framing. */
    long bodyBytes() {
        return bodyBytes;
    }

    boolean connectionClose() {
        return head.connectionClose;
    }

    /**
     * Consumes bytes of the current response.
     *
     * @return true when the response is complete; the buffer's position is then just after its last byte
     * @throws IOException if the response is malformed or cannot be framed on a connection that stays open
     */
    boolean feed(ByteBuffer in) throws IOException {
        while (in.hasRemaining()) {
            switch (state) {
                case HEAD -> {
                    if (!feedHead(in)) {
                        return false;
                    }
                }
                case BODY, CHUNK_DATA -> {
                    int n = (int) Math.min(remaining, in.remaining());
                    in.position(in.position() + n);
                    remaining -= n;
                    if (remaining == 0) {
                        state = state == BODY ? DONE : CHUNK_DATA_CR;
                    }
                }
                case CHUNK_SIZE -> chunkSizeByte(in.get() & 0xff);
                case CHUNK_SIZE_LF -> {
                    // The line ends with CRLF and nothing else: a lone CR or LF would shift the framing.
                    if (in.get() != '\n') {
                        throw new IOException("Malformed chunk size line");
                    }
                    if (chunkDigits == 0) {
                        throw new IOException("Empty chunk size");
                    }
                    if (chunkSize == 0) {
                        trailerLineLength = 0;
                        state = TRAILERS;
                    } else {
                        remaining = chunkSize;
                        bodyBytes += chunkSize;
                        state = CHUNK_DATA;
                    }
                }
                case CHUNK_DATA_CR -> {
                    if (in.get() != '\r') {
                        throw new IOException("Chunk data is not followed by CRLF");
                    }
                    state = CHUNK_DATA_LF;
                }
                case CHUNK_DATA_LF -> {
                    if (in.get() != '\n') {
                        throw new IOException("Chunk data is not followed by CRLF");
                    }
                    startChunkSize();
                }
                case TRAILERS -> {
                    int b = in.get();
                    if (b == '\n') {
                        if (trailerLineLength == 0) {
                            state = DONE;
                        }
                        trailerLineLength = 0;
                    } else if (b != '\r') {
                        trailerLineLength++;
                    }
                }
                default -> throw new IllegalStateException("feed after a complete response; call reset");
            }
            if (state == DONE) {
                return true;
            }
        }
        return state == DONE;
    }

    /** Returns false if the head is not complete yet; otherwise leaves the state at what follows the head. */
    private boolean feedHead(ByteBuffer in) throws IOException {
        if (headLength == headBytes.length) {
            if (headBytes.length >= Http1Head.MAX_BYTES) {
                throw new IOException("Response head exceeds " + Http1Head.MAX_BYTES + " bytes");
            }
            byte[] bigger = new byte[Math.min(Http1Head.MAX_BYTES, headBytes.length * 2)];
            System.arraycopy(headBytes, 0, bigger, 0, headLength);
            headBytes = bigger;
        }
        int n = Math.min(in.remaining(), headBytes.length - headLength);
        in.get(headBytes, headLength, n);
        int filled = headLength + n;
        int end = Http1Head.findEnd(headBytes, headScanned, filled);
        if (end < 0) {
            headLength = filled;
            headScanned = Math.max(0, filled - 3);
            return false;
        }
        // Bytes after the head were copied too. Give them back.
        in.position(in.position() - (filled - end));
        head.parse(headBytes, 0, end, null);
        headLength = 0;
        headScanned = 0;
        if (!head.isFinal()) {
            // An interim response. The real one follows.
            return true;
        }
        if (head.bodyless(headRequest)) {
            state = DONE;
        } else if (head.chunked) {
            startChunkSize();
        } else if (head.contentLength > 0) {
            remaining = head.contentLength;
            bodyBytes = head.contentLength;
            state = BODY;
        } else if (head.contentLength == 0) {
            state = DONE;
        } else {
            throw new IOException("Response has neither Content-Length nor chunked encoding, so the connection "
                    + "cannot be reused (status " + head.status + ")");
        }
        return true;
    }

    private void startChunkSize() {
        chunkSize = 0;
        chunkDigits = 0;
        chunkExtension = false;
        state = CHUNK_SIZE;
    }

    private void chunkSizeByte(int b) throws IOException {
        if (b == '\r') {
            state = CHUNK_SIZE_LF;
        } else if (b == '\n') {
            throw new IOException("Malformed chunk size line");
        } else if (chunkExtension) {
            return;
        } else if (b == ';' || b == ' ' || b == '\t') {
            chunkExtension = true;
        } else {
            int digit = Character.digit(b, 16);
            if (digit < 0 || ++chunkDigits > 15) {
                throw new IOException("Malformed chunk size");
            }
            chunkSize = chunkSize * 16 + digit;
        }
    }
}
