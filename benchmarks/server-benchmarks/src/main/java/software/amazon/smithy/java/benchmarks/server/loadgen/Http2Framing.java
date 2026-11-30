/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import software.amazon.smithy.java.http.hpack.HpackDecoder;
import software.amazon.smithy.java.http.hpack.HpackEncoder;

/**
 * The client side of one HTTP/2 connection that carries one request at a time: it produces the bytes of each
 * request and reads the frames that come back.
 *
 * <p>The request is the benchmark's HTTP/1.1 request, said in HTTP/2. Its header block is encoded with this
 * connection's own compression state, as a client's would be: in full the first time, and by reference to the
 * table from then on. Once the encoding stops changing, the frames are kept and only their stream id is written
 * again for each request.
 *
 * <p>Frames that are not part of a response are handled here: the server's settings are acknowledged, a ping is
 * answered, and the connection's window is returned. What that needs sent goes out in front of the next request.
 * Not thread-safe.
 */
final class Http2Framing {

    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int FRAME_HEADER = 9;
    private static final int DATA = 0x0;
    private static final int HEADERS = 0x1;
    private static final int RST_STREAM = 0x3;
    private static final int SETTINGS = 0x4;
    private static final int PING = 0x6;
    private static final int GOAWAY = 0x7;
    private static final int WINDOW_UPDATE = 0x8;
    private static final int CONTINUATION = 0x9;
    private static final int END_STREAM = 0x1;
    private static final int ACK = 0x1;
    private static final int END_HEADERS = 0x4;
    private static final int PADDED = 0x8;
    private static final int PRIORITY = 0x20;
    private static final int SETTINGS_INITIAL_WINDOW_SIZE = 0x4;
    private static final int DEFAULT_WINDOW = 65_535;
    private static final int MAX_WINDOW = Integer.MAX_VALUE;
    /** The connection's receive window is returned once this much of it has been used. */
    private static final long RETURN_WINDOW_AFTER = 1L << 30;
    /** Room in front of the kept frames for the few control frames that go out with a request. */
    private static final int PREFIX = 96;
    private static final int MAX_CONTROL_PAYLOAD = 64 * 1024;

    /** The HTTP/1.1 request said as HTTP/2 fields and a body. Immutable, shared by every connection. */
    record Request(List<String> fields, byte[] body, boolean head) {

        /**
         * @param http1 a complete HTTP/1.1 request, head and body
         * @param tls whether the connection is over TLS, for the {@code :scheme}
         */
        static Request of(byte[] http1, boolean tls) {
            int end = -1;
            for (int i = 0; i + 3 < http1.length; i++) {
                if (http1[i] == '\r' && http1[i + 1] == '\n' && http1[i + 2] == '\r' && http1[i + 3] == '\n') {
                    end = i;
                    break;
                }
            }
            if (end < 0) {
                throw new IllegalArgumentException("The request has no end of headers");
            }
            String[] lines = new String(http1, 0, end, StandardCharsets.ISO_8859_1).split("\r\n");
            String[] requestLine = lines[0].split(" ");
            if (requestLine.length != 3) {
                throw new IllegalArgumentException("Malformed request line: " + lines[0]);
            }
            String authority = null;
            List<String> regular = new ArrayList<>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon <= 0) {
                    throw new IllegalArgumentException("Malformed header line: " + lines[i]);
                }
                String name = lines[i].substring(0, colon).toLowerCase(Locale.ROOT);
                String value = lines[i].substring(colon + 1).trim();
                switch (name) {
                    case "host" -> authority = value;
                    // These describe an HTTP/1.1 connection and are not allowed in HTTP/2.
                    case "connection", "keep-alive", "transfer-encoding", "upgrade", "proxy-connection" -> {
                    }
                    default -> {
                        regular.add(name);
                        regular.add(value);
                    }
                }
            }
            List<String> fields = new ArrayList<>();
            fields.add(":method");
            fields.add(requestLine[0]);
            fields.add(":scheme");
            fields.add(tls ? "https" : "http");
            if (authority != null) {
                fields.add(":authority");
                fields.add(authority);
            }
            fields.add(":path");
            fields.add(requestLine[1]);
            fields.addAll(regular);
            return new Request(
                    List.copyOf(fields),
                    Arrays.copyOfRange(http1, end + 4, http1.length),
                    requestLine[0].equals("HEAD"));
        }
    }

    private final HpackEncoder encoder = new HpackEncoder();
    private final HpackDecoder decoder = new HpackDecoder();
    private final ByteArrayOutputStream blockOut = new ByteArrayOutputStream(256);

    // ---- sending
    private Request request;
    /** How many times the current request's header block has been encoded on this connection. */
    private int encodings;
    private byte[] lastBlock;
    /** The frames of the current request once their encoding has settled, behind {@link #PREFIX} spare bytes. */
    private ByteBuffer kept;
    private int[] keptStreamIds;
    private final byte[] control = new byte[PREFIX];
    private int controlLength;
    private boolean prefaceSent;
    private int nextStreamId = 1;
    private long sendWindow = DEFAULT_WINDOW;
    private int peerStreamWindow = DEFAULT_WINDOW;
    /** The largest frame sent: the protocol's default, which every server accepts. */
    private final int peerMaxFrame = 16_384;
    private boolean settingsReceived;

    // ---- receiving
    private final byte[] head = new byte[FRAME_HEADER];
    private int headFilled;
    private int type;
    private int flags;
    private int frameStream;
    private int frameRemaining;
    private boolean inFrame;
    private byte[] payload = new byte[256];
    private int payloadLength;
    private byte[] block = new byte[256];
    private int blockLength;
    private boolean blockEndsStream;
    private int blockStream = -1;
    private long connectionReceived;
    /** The header block of the last response if it was references only, with what it decoded to. */
    private byte[] settledBlock = new byte[64];
    private int settledBlockLength = -1;
    private int lastStatus;
    private int lastHeaderCount;

    // ---- the response being read
    /** The stream a response is awaited on, or 0. */
    private int stream;
    private int status;
    private int headerCount;
    private long bodyBytes;
    private boolean capture;
    private List<Map.Entry<String, String>> capturedHeaders;
    private ByteArrayOutputStream capturedBody;

    /**
     * The connection preface and this client's settings. Sent once, before anything else. The windows it sets
     * are as large as they can be, so the server is never held back by the generator's flow control.
     */
    ByteBuffer preface() {
        if (prefaceSent) {
            throw new IllegalStateException("The preface was already sent");
        }
        prefaceSent = true;
        ByteBuffer out = ByteBuffer.allocate(PREFACE.length + FRAME_HEADER + 12 + FRAME_HEADER + 4);
        out.put(PREFACE);
        putFrameHeader(out, 12, SETTINGS, 0, 0);
        out.putShort((short) 0x2).putInt(0);
        out.putShort((short) SETTINGS_INITIAL_WINDOW_SIZE).putInt(MAX_WINDOW);
        putFrameHeader(out, 4, WINDOW_UPDATE, 0, 0);
        out.putInt(MAX_WINDOW - DEFAULT_WINDOW);
        return out.flip();
    }

    /** Whether the server's settings have arrived: requests may be sent from then on. */
    boolean ready() {
        return settingsReceived;
    }

    /** Whether a response is awaited. */
    boolean awaiting() {
        return stream != 0;
    }

    /** Keeps the headers and body of the responses that follow, for {@link #response()}. */
    void capture(boolean capture) {
        this.capture = capture;
    }

    /**
     * Starts a request and returns its bytes, ready to be written. The response to it is then awaited.
     *
     * @throws IOException if the request does not fit the windows the server has given: the generator sends a
     *         request whole and does not wait for window in the middle of one
     */
    ByteBuffer request(Request next) throws IOException {
        if (!prefaceSent || !settingsReceived) {
            throw new IllegalStateException("The connection is not set up");
        }
        if (stream != 0) {
            throw new IllegalStateException("A response is still awaited");
        }
        if (nextStreamId < 0) {
            throw new IOException("The connection has used all its stream ids");
        }
        if (next != request) {
            request = next;
            encodings = 0;
            lastBlock = null;
            kept = null;
        }
        int length = request.body.length;
        if (length > peerStreamWindow || length > sendWindow) {
            throw new IOException("A request body of " + length + " bytes does not fit the server's flow-control "
                    + "windows (stream " + peerStreamWindow + ", connection " + sendWindow + ")");
        }
        sendWindow -= length;
        stream = nextStreamId;
        nextStreamId += 2;
        status = 0;
        headerCount = 0;
        bodyBytes = 0;
        if (capture) {
            capturedHeaders = new ArrayList<>();
            capturedBody = new ByteArrayOutputStream();
        }
        if (kept == null) {
            return encode();
        }
        for (int at : keptStreamIds) {
            kept.putInt(at, stream);
        }
        int start = PREFIX - controlLength;
        kept.put(start, control, 0, controlLength);
        controlLength = 0;
        return kept.limit(kept.capacity()).position(start);
    }

    /** Encodes the request's frames. From the encoding at which the header block stops changing, they are kept. */
    private ByteBuffer encode() throws IOException {
        blockOut.reset();
        encoder.beginHeaderBlock(blockOut);
        List<String> fields = request.fields;
        for (int i = 0; i < fields.size(); i += 2) {
            encoder.encodeHeader(blockOut, fields.get(i), fields.get(i + 1), false);
        }
        byte[] encoded = blockOut.toByteArray();
        if (encoded.length > peerMaxFrame) {
            throw new IOException("A header block of " + encoded.length + " bytes needs more than one frame");
        }
        byte[] body = request.body;
        int dataFrames = (body.length + peerMaxFrame - 1) / peerMaxFrame;
        ByteBuffer out = ByteBuffer.allocate(
                PREFIX + FRAME_HEADER + encoded.length + dataFrames * FRAME_HEADER + body.length);
        int[] ids = new int[1 + dataFrames];
        out.position(PREFIX);
        ids[0] = out.position() + 5;
        putFrameHeader(out, encoded.length, HEADERS, END_HEADERS | (body.length == 0 ? END_STREAM : 0), stream);
        out.put(encoded);
        for (int i = 0, at = 0; i < dataFrames; i++) {
            int n = Math.min(peerMaxFrame, body.length - at);
            ids[1 + i] = out.position() + 5;
            putFrameHeader(out, n, DATA, at + n == body.length ? END_STREAM : 0, stream);
            out.put(body, at, n);
            at += n;
        }
        encodings++;
        // The first encoding adds to the table; a later one that repeats the one before it has settled.
        if (encodings > 1 && Arrays.equals(encoded, lastBlock)) {
            kept = out;
            keptStreamIds = ids;
        }
        lastBlock = encoded;
        int start = PREFIX - controlLength;
        out.put(start, control, 0, controlLength);
        controlLength = 0;
        return out.limit(out.capacity()).position(start);
    }

    private static void putFrameHeader(ByteBuffer out, int length, int type, int flags, int stream) {
        out.put((byte) (length >>> 16)).put((byte) (length >>> 8)).put((byte) length);
        out.put((byte) type).put((byte) flags).putInt(stream);
    }

    /** Queues a control frame to go out in front of the next request. */
    private void queueControl(int type, int flags, byte[] body, int length) throws IOException {
        if (controlLength + FRAME_HEADER + length > control.length) {
            throw new IOException("The server sent more frames that need an answer than one request can carry");
        }
        ByteBuffer out = ByteBuffer.wrap(control, controlLength, FRAME_HEADER + length);
        putFrameHeader(out, length, type, flags, 0);
        out.put(body, 0, length);
        controlLength += FRAME_HEADER + length;
    }

    /**
     * Control frames waiting to be sent, when no request is about to carry them: used while the connection is
     * being set up. Returns null if there are none.
     */
    ByteBuffer pendingControl() {
        if (controlLength == 0) {
            return null;
        }
        ByteBuffer out = ByteBuffer.wrap(Arrays.copyOf(control, controlLength));
        controlLength = 0;
        return out;
    }

    /**
     * Takes frames from {@code in}. Returns as soon as the awaited response has been read to its end, which may
     * leave bytes in {@code in}: frames that follow it, for another call. A frame may be split anywhere between
     * calls.
     *
     * @return true if the awaited response has just ended
     * @throws IOException if the server sent something that is not valid here, reset the stream, or is going away
     */
    boolean feed(ByteBuffer in) throws IOException {
        while (in.hasRemaining()) {
            if (!inFrame) {
                int n = Math.min(FRAME_HEADER - headFilled, in.remaining());
                in.get(head, headFilled, n);
                headFilled += n;
                if (headFilled < FRAME_HEADER) {
                    return false;
                }
                headFilled = 0;
                frameRemaining = ((head[0] & 0xFF) << 16) | ((head[1] & 0xFF) << 8) | (head[2] & 0xFF);
                type = head[3] & 0xFF;
                flags = head[4] & 0xFF;
                frameStream = ((head[5] & 0x7F) << 24) | ((head[6] & 0xFF) << 16)
                        | ((head[7] & 0xFF) << 8)
                        | (head[8] & 0xFF);
                inFrame = true;
                payloadLength = 0;
                startFrame();
            }
            if (type == DATA) {
                int n = Math.min(frameRemaining, in.remaining());
                if (capture) {
                    byte[] bytes = new byte[n];
                    in.get(bytes);
                    capturedBody.write(bytes, 0, n);
                } else {
                    in.position(in.position() + n);
                }
                frameRemaining -= n;
                bodyBytes += n;
            } else {
                int n = Math.min(frameRemaining, in.remaining());
                if (payloadLength + n > payload.length) {
                    payload = Arrays.copyOf(payload, Math.max(payloadLength + n, payload.length * 2));
                }
                in.get(payload, payloadLength, n);
                payloadLength += n;
                frameRemaining -= n;
            }
            if (frameRemaining == 0) {
                inFrame = false;
                if (endFrame()) {
                    return true;
                }
            }
        }
        return false;
    }

    private void startFrame() throws IOException {
        if (blockStream >= 0 && type != CONTINUATION) {
            throw new IOException("Expected a CONTINUATION frame");
        }
        switch (type) {
            case DATA -> {
                if (frameStream != stream || stream == 0 || status == 0) {
                    throw new IOException("DATA on stream " + frameStream + " answers no request");
                }
                if ((flags & PADDED) != 0) {
                    throw new IOException("Padded DATA frames are not supported by the load generator");
                }
                connectionReceived += frameRemaining;
                if (connectionReceived >= RETURN_WINDOW_AFTER) {
                    byte[] increment = ByteBuffer.allocate(4).putInt((int) connectionReceived).array();
                    queueControl(WINDOW_UPDATE, 0, increment, 4);
                    connectionReceived = 0;
                }
            }
            case HEADERS, CONTINUATION -> {
                if (frameStream != stream || stream == 0) {
                    throw new IOException("Headers on stream " + frameStream + " answer no request");
                }
                if ((flags & (PADDED | PRIORITY)) != 0 && type == HEADERS) {
                    throw new IOException("Padded or prioritized HEADERS frames are not supported");
                }
            }
            default -> {
                if (frameRemaining > MAX_CONTROL_PAYLOAD) {
                    throw new IOException("A frame of type " + type + " with " + frameRemaining + " bytes");
                }
            }
        }
    }

    /** Acts on a complete frame. Returns true if it ended the awaited response. */
    private boolean endFrame() throws IOException {
        switch (type) {
            case DATA -> {
                return (flags & END_STREAM) != 0 && endResponse();
            }
            case HEADERS -> {
                blockLength = 0;
                blockEndsStream = (flags & END_STREAM) != 0;
                blockStream = frameStream;
                return appendBlock();
            }
            case CONTINUATION -> {
                if (blockStream != frameStream) {
                    throw new IOException("Unexpected CONTINUATION frame");
                }
                return appendBlock();
            }
            case SETTINGS -> {
                if ((flags & ACK) == 0) {
                    if (payloadLength % 6 != 0) {
                        throw new IOException("Malformed SETTINGS frame");
                    }
                    for (int p = 0; p < payloadLength; p += 6) {
                        int id = ((payload[p] & 0xFF) << 8) | (payload[p + 1] & 0xFF);
                        int value = ByteBuffer.wrap(payload, p + 2, 4).getInt();
                        if (id == SETTINGS_INITIAL_WINDOW_SIZE) {
                            peerStreamWindow = value < 0 ? MAX_WINDOW : value;
                        }
                        // A larger SETTINGS_MAX_FRAME_SIZE allows larger frames and does not require them.
                    }
                    settingsReceived = true;
                    queueControl(SETTINGS, ACK, payload, 0);
                }
            }
            case PING -> {
                if ((flags & ACK) == 0) {
                    queueControl(PING, ACK, payload, Math.min(8, payloadLength));
                }
            }
            case WINDOW_UPDATE -> {
                if (payloadLength != 4) {
                    throw new IOException("Malformed WINDOW_UPDATE frame");
                }
                if (frameStream == 0) {
                    sendWindow += ByteBuffer.wrap(payload, 0, 4).getInt() & 0x7FFFFFFF;
                }
            }
            case RST_STREAM -> throw new IOException("The server reset stream " + frameStream + " with error "
                    + (payloadLength >= 4 ? ByteBuffer.wrap(payload, 0, 4).getInt() : -1));
            case GOAWAY -> throw new IOException("The server is closing the connection: GOAWAY with error "
                    + (payloadLength >= 8 ? ByteBuffer.wrap(payload, 4, 4).getInt() : -1));
            default -> {
                // Frames of other types are ignored.
            }
        }
        return false;
    }

    private boolean appendBlock() throws IOException {
        if (blockLength + payloadLength > block.length) {
            block = Arrays.copyOf(block, Math.max(blockLength + payloadLength, block.length * 2));
        }
        System.arraycopy(payload, 0, block, blockLength, payloadLength);
        blockLength += payloadLength;
        if ((flags & END_HEADERS) == 0) {
            return false;
        }
        blockStream = -1;
        if (status == 0 && !capture && repeatsLastBlock()) {
            // The same references to the same table as the response before: the same fields, and nothing to
            // decode. A server's responses to one request settle into this, and the generator then reads
            // them without allocating anything, which keeps its collector out of the measured window.
            status = lastStatus;
            headerCount = lastHeaderCount;
            return blockEndsStream && endResponse();
        }
        // Otherwise every block is decoded, in order: the compression state belongs to the connection.
        List<String> fields = decoder.decode(block, 0, blockLength);
        boolean responseHead = status == 0;
        if (status == 0) {
            for (int i = 0; i + 1 < fields.size(); i += 2) {
                String name = fields.get(i);
                if (name.equals(":status")) {
                    status = Integer.parseInt(fields.get(i + 1));
                } else if (!name.startsWith(":")) {
                    headerCount++;
                    if (capture) {
                        capturedHeaders.add(new AbstractMap.SimpleImmutableEntry<>(name, fields.get(i + 1)));
                    }
                }
            }
            if (status == 0) {
                throw new IOException("A response without a :status");
            }
            if (status < 200) {
                // An interim response: the real one follows.
                status = 0;
                headerCount = 0;
                settledBlockLength = -1;
                return false;
            }
        }
        rememberBlock(responseHead);
        // Otherwise trailers, which add nothing that is counted.
        return blockEndsStream && endResponse();
    }

    /**
     * Whether the block just read is the last response's block again, and that block only referred to the table.
     * A block of references changes nothing in the table, so the same bytes mean the same fields.
     */
    private boolean repeatsLastBlock() {
        return settledBlockLength == blockLength
                && Arrays.equals(block, 0, blockLength, settledBlock, 0, settledBlockLength);
    }

    /** Keeps a response's header block for {@link #repeatsLastBlock} if it is made of references only. */
    private void rememberBlock(boolean responseHead) {
        settledBlockLength = -1;
        if (!responseHead) {
            return;
        }
        for (int i = 0; i < blockLength; i++) {
            // An indexed field in one byte: the high bit set, and an index that needs no continuation.
            if ((block[i] & 0x80) == 0 || (block[i] & 0x7F) == 0x7F) {
                return;
            }
        }
        if (settledBlock.length < blockLength) {
            settledBlock = new byte[blockLength];
        }
        System.arraycopy(block, 0, settledBlock, 0, blockLength);
        settledBlockLength = blockLength;
        lastStatus = status;
        lastHeaderCount = headerCount;
    }

    private boolean endResponse() {
        stream = 0;
        return true;
    }

    /** The status of the response that has just ended. */
    int status() {
        return status;
    }

    /** The number of header fields of the response that has just ended, not counting {@code :status}. */
    int headerCount() {
        return headerCount;
    }

    /** The number of body bytes of the response that has just ended. */
    long bodyBytes() {
        return bodyBytes;
    }

    /** The response that has just ended, if it was captured. */
    RawResponse response() {
        return new RawResponse(status, List.copyOf(capturedHeaders), capturedBody.toByteArray());
    }
}
