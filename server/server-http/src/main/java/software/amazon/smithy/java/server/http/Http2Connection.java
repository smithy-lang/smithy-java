/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import software.amazon.smithy.java.http.api.HeaderName;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.ModifiableHttpHeaders;
import software.amazon.smithy.java.http.hpack.HpackDecoder;
import software.amazon.smithy.java.http.hpack.HpackEncoder;
import software.amazon.smithy.java.io.ByteBufferOutputStream;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.server.core.BodyGrowth;

/**
 * One HTTP/2 connection.
 *
 * <h2>Threads</h2>
 * <ul>
 *     <li>The connection's own virtual thread reads frames. It never waits for a stream: request data is queued on
 *     its stream, bounded by the stream's flow-control window, and a stream that is slow to take its data only
 *     stops its own window from reopening.</li>
 *     <li>Each request runs on its own virtual thread, which runs the pipeline and the handler and writes the
 *     response.</li>
 *     <li>Writes are serialised by a lock. Frames that are not part of a response (acknowledgements, window
 *     updates, resets, GOAWAY) are queued, and written by whichever response writer next holds the lock or by the
 *     connection's control writer, a second virtual thread that does nothing else. The reader, the server's
 *     sweeper and shutdown only queue: none of them ever writes to the socket, so a peer that stops reading
 *     cannot hold any of them up, and the sweeper stays free to time that write out.</li>
 * </ul>
 *
 * <h2>Memory</h2>
 * A stream buffers at most its receive window of request data, plus, for a non-streaming operation, the body being
 * assembled up to the server's body limit. Data that arrives in small frames faster than it is taken shares
 * buffers, so the bound holds for the memory retained and not only for the bytes counted. The number of streams is capped, as is the size of a header block and
 * the number of queued control frames.
 *
 * <h2>Abuse</h2>
 * Frames that cost the peer nothing and the server something (stream resets, pings, settings, empty data frames,
 * priority frames) are counted in a rolling window; a peer that sends too many is disconnected.
 */
final class Http2Connection {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(Http2Connection.class);

    static final int FRAME_HEADER = 9;
    static final int TYPE_DATA = 0x0;
    static final int TYPE_HEADERS = 0x1;
    static final int TYPE_PRIORITY = 0x2;
    static final int TYPE_RST_STREAM = 0x3;
    static final int TYPE_SETTINGS = 0x4;
    static final int TYPE_PUSH_PROMISE = 0x5;
    static final int TYPE_PING = 0x6;
    static final int TYPE_GOAWAY = 0x7;
    static final int TYPE_WINDOW_UPDATE = 0x8;
    static final int TYPE_CONTINUATION = 0x9;

    static final int FLAG_END_STREAM = 0x1;
    static final int FLAG_ACK = 0x1;
    static final int FLAG_END_HEADERS = 0x4;
    static final int FLAG_PADDED = 0x8;
    static final int FLAG_PRIORITY = 0x20;

    static final int NO_ERROR = 0x0;
    static final int PROTOCOL_ERROR = 0x1;
    static final int INTERNAL_ERROR = 0x2;
    static final int FLOW_CONTROL_ERROR = 0x3;
    static final int STREAM_CLOSED = 0x5;
    static final int FRAME_SIZE_ERROR = 0x6;
    static final int REFUSED_STREAM = 0x7;
    static final int CANCEL = 0x8;
    static final int COMPRESSION_ERROR = 0x9;
    static final int ENHANCE_YOUR_CALM = 0xb;

    private static final int SETTINGS_HEADER_TABLE_SIZE = 0x1;
    private static final int SETTINGS_ENABLE_PUSH = 0x2;
    private static final int SETTINGS_MAX_CONCURRENT_STREAMS = 0x3;
    private static final int SETTINGS_INITIAL_WINDOW_SIZE = 0x4;
    private static final int SETTINGS_MAX_FRAME_SIZE = 0x5;
    private static final int SETTINGS_MAX_HEADER_LIST_SIZE = 0x6;

    /** The largest frame payload this server accepts: the protocol's default and minimum. */
    static final int MAX_FRAME_SIZE = 16_384;
    static final int DEFAULT_WINDOW = 65_535;
    /** What a stream may send before the handler has taken any of it. */
    static final int STREAM_WINDOW = 1024 * 1024;
    /** What all streams together may send before the reader has seen it; the reader credits it as it arrives. */
    static final int CONNECTION_WINDOW = 16 * 1024 * 1024;
    static final int MAX_CONCURRENT_STREAMS = 100;
    private static final int MAX_QUEUED_CONTROL_FRAMES = 1_000;

    // Limits on frames that are cheap to send and not free to receive, per window of WINDOW_TICKS.
    private static final int WINDOW_TICKS = 30;
    private static final int MAX_RESETS = 200;
    private static final int MAX_PINGS = 200;
    private static final int MAX_SETTINGS = 100;
    private static final int MAX_EMPTY_DATA = 200;
    private static final int MAX_PRIORITY = 400;

    private static final long IDLE_CLAIMED = -1L;
    /** How many frames one header block may be spread over. Its bytes are bounded separately. */
    private static final int MAX_HEADER_FRAGMENTS = 64;

    final HttpServer server;
    final TimedIo io;
    final Connection owner;

    // ---- reader state (connection thread only)
    private byte[] in;
    private int pos;
    private int limit;
    private final HpackDecoder decoder;
    private byte[] headerBlock;
    private int headerBlockLength;
    private int headerBlockStream = -1;
    private int headerBlockFlags;
    private int headerBlockFragments;
    private int lastStreamId;
    /** Received and not yet returned to the peer's connection window. */
    private int connectionReceived;
    private int abuseWindowStart;
    private int resets;
    private int pings;
    private int settingsFrames;
    private int emptyData;
    private int priorities;
    private boolean prefaceSettingsSeen;

    // ---- stream table and flow control, guarded by lock
    final ReentrantLock lock = new ReentrantLock();
    private final Map<Integer, Http2Stream> streams = new HashMap<>();
    private long connectionSendWindow = DEFAULT_WINDOW;
    private int peerInitialWindow = DEFAULT_WINDOW;
    private final AtomicInteger activeStreams = new AtomicInteger();
    /** {@code (tick << 1) | 1} while no stream is open, 0 while one is, IDLE_CLAIMED once given up as idle. */
    private final AtomicLong idle;
    /** The tick at which a frame that is still incomplete began to arrive, or 0. Read by the sweeper. */
    private volatile int frameSince;
    private volatile boolean goingAway;
    private volatile boolean failed;

    // ---- writing, guarded by writeLock
    private final ReentrantLock writeLock = new ReentrantLock();
    private final HpackEncoder encoder = new HpackEncoder();
    private final ByteBufferOutputStream headerBuffer = new ByteBufferOutputStream(256);
    private byte[] out = new byte[8 * 1024];
    private volatile int peerMaxFrameSize = MAX_FRAME_SIZE;
    private final ConcurrentLinkedQueue<byte[]> control = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queuedControl = new AtomicInteger();
    /** Parked while nothing is queued. */
    private volatile Thread controlWriter;
    private volatile boolean readerDone;

    /**
     * @param buffer bytes already read from the connection
     * @param offset where the bytes after the connection preface begin
     * @param limit how many bytes of {@code buffer} are valid
     */
    Http2Connection(HttpServer server, TimedIo io, Connection owner, byte[] buffer, int offset, int limit) {
        this.server = server;
        this.io = io;
        this.owner = owner;
        this.in = buffer.length >= FRAME_HEADER + MAX_FRAME_SIZE + 256
                ? buffer
                : Arrays.copyOf(buffer, FRAME_HEADER + MAX_FRAME_SIZE + 4096);
        this.pos = offset;
        this.limit = limit;
        this.decoder = new HpackDecoder(4096, server.maxHeaderBytes);
        this.idle = new AtomicLong(idleWord(io.tick()));
    }

    private static long idleWord(int tick) {
        return ((long) tick << 1) | 1;
    }

    // ---------------------------------------------------------------- reader

    void run() {
        try {
            sendPreface();
            controlWriter = Thread.startVirtualThread(this::writeControl);
            while (true) {
                readFrame();
                if (goingAway && activeStreams.get() == 0) {
                    break;
                }
            }
            // Nothing is in flight. What is still queued (a GOAWAY, the last acknowledgements) goes out first.
            writeLock.lock();
            try {
                flushControlLocked();
            } finally {
                writeLock.unlock();
            }
        } catch (ConnectionError e) {
            LOGGER.debug("HTTP/2 connection error", e);
            goAway(e.code);
        } catch (IOException e) {
            LOGGER.debug("HTTP/2 connection closed", e);
        } finally {
            failAllStreams();
            readerDone = true;
            LockSupport.unpark(controlWriter);
        }
    }

    /** The control writer: sends queued frames whenever there are any and no response is being written. */
    private void writeControl() {
        try {
            while (true) {
                while (control.isEmpty()) {
                    if (readerDone) {
                        return;
                    }
                    LockSupport.park(this);
                }
                writeLock.lock();
                try {
                    flushControlLocked();
                } finally {
                    writeLock.unlock();
                }
            }
        } catch (IOException e) {
            LOGGER.debug("Could not write control frames", e);
            io.timeOut();
        }
    }

    private void sendPreface() throws IOException {
        byte[] settings = frame(TYPE_SETTINGS, 0, 0, 4 * 6);
        int p = FRAME_HEADER;
        p = setting(settings, p, SETTINGS_MAX_CONCURRENT_STREAMS, MAX_CONCURRENT_STREAMS);
        p = setting(settings, p, SETTINGS_INITIAL_WINDOW_SIZE, STREAM_WINDOW);
        p = setting(settings, p, SETTINGS_MAX_FRAME_SIZE, MAX_FRAME_SIZE);
        setting(settings, p, SETTINGS_MAX_HEADER_LIST_SIZE, server.maxHeaderBytes);
        byte[] window = windowUpdate(0, CONNECTION_WINDOW - DEFAULT_WINDOW);
        writeLock.lock();
        try {
            io.write(settings, 0, settings.length);
            io.write(window, 0, window.length);
        } finally {
            writeLock.unlock();
        }
    }

    private static int setting(byte[] frame, int p, int id, int value) {
        frame[p] = (byte) (id >>> 8);
        frame[p + 1] = (byte) id;
        putInt(frame, p + 2, value);
        return p + 6;
    }

    /** Makes {@code n} bytes available at {@code pos}, reading as needed. */
    private void ensure(int n) throws IOException {
        while (limit - pos < n) {
            if (pos > 0 && (limit == pos || in.length - pos < n)) {
                System.arraycopy(in, pos, in, 0, limit - pos);
                limit -= pos;
                pos = 0;
            }
            if (limit > pos && frameSince == 0) {
                // A frame has begun to arrive and is not complete: from here it is on a deadline.
                frameSince = Math.max(1, io.tick());
            }
            int read = io.readUntimed(in, limit, in.length - limit);
            if (read < 0) {
                throw new IOException("Connection closed by peer");
            }
            limit += read;
        }
    }

    private void readFrame() throws IOException {
        ensure(FRAME_HEADER);
        byte[] b = in;
        int length = ((b[pos] & 0xFF) << 16) | ((b[pos + 1] & 0xFF) << 8) | (b[pos + 2] & 0xFF);
        int type = b[pos + 3] & 0xFF;
        int flags = b[pos + 4] & 0xFF;
        int streamId = getInt(b, pos + 5) & 0x7FFFFFFF;
        if (length > MAX_FRAME_SIZE) {
            throw new ConnectionError(FRAME_SIZE_ERROR, "Frame of " + length + " bytes");
        }
        ensure(FRAME_HEADER + length);
        if (headerBlockStream < 0) {
            // A header block that is still open keeps its deadline: complete frames do not extend it.
            frameSince = 0;
        }
        int payload = pos + FRAME_HEADER;
        pos = payload + length;

        if (!prefaceSettingsSeen) {
            if (type != TYPE_SETTINGS || (flags & FLAG_ACK) != 0) {
                throw new ConnectionError(PROTOCOL_ERROR, "The first frame must be SETTINGS");
            }
            prefaceSettingsSeen = true;
        }
        if (headerBlockStream >= 0 && type != TYPE_CONTINUATION) {
            throw new ConnectionError(PROTOCOL_ERROR, "Expected CONTINUATION");
        }
        switch (type) {
            case TYPE_DATA -> onData(streamId, flags, payload, length);
            case TYPE_HEADERS -> onHeaders(streamId, flags, payload, length);
            case TYPE_CONTINUATION -> onContinuation(streamId, flags, payload, length);
            case TYPE_SETTINGS -> onSettings(streamId, flags, payload, length);
            case TYPE_WINDOW_UPDATE -> onWindowUpdate(streamId, payload, length);
            case TYPE_RST_STREAM -> onReset(streamId, payload, length);
            case TYPE_PING -> onPing(streamId, flags, payload, length);
            case TYPE_GOAWAY -> onGoAway(streamId, length);
            case TYPE_PRIORITY -> onPriority(streamId, length);
            case TYPE_PUSH_PROMISE -> throw new ConnectionError(PROTOCOL_ERROR, "PUSH_PROMISE from a client");
            default -> {
                // Unknown frame types are ignored.
            }
        }
    }

    /** Counts a frame that is cheap to send, and disconnects a peer that sends too many of them. */
    private int counted(int count, int max, String what) throws ConnectionError {
        int tick = io.tick();
        if (tick - abuseWindowStart > WINDOW_TICKS) {
            abuseWindowStart = tick;
            resets = 0;
            pings = 0;
            settingsFrames = 0;
            emptyData = 0;
            priorities = 0;
            return 1;
        }
        if (count + 1 > max) {
            throw new ConnectionError(ENHANCE_YOUR_CALM, "Too many " + what + " frames");
        }
        return count + 1;
    }

    private void onData(int streamId, int flags, int payload, int length) throws IOException {
        if (streamId == 0) {
            throw new ConnectionError(PROTOCOL_ERROR, "DATA on stream 0");
        }
        // The whole frame counts against flow control, padding included.
        // The connection window is returned as soon as the reader has seen the bytes, so it never runs out and
        // holds nothing back: what bounds memory is each stream's window, which is enforced below, times the
        // number of streams.
        connectionReceived += length;
        if (connectionReceived >= CONNECTION_WINDOW / 2) {
            sendControl(windowUpdate(0, connectionReceived));
            connectionReceived = 0;
        }
        int dataStart = payload;
        int dataLength = length;
        if ((flags & FLAG_PADDED) != 0) {
            if (length < 1) {
                throw new ConnectionError(FRAME_SIZE_ERROR, "Padded DATA without a pad length");
            }
            int pad = in[payload] & 0xFF;
            if (pad >= length) {
                throw new ConnectionError(PROTOCOL_ERROR, "Padding longer than the frame");
            }
            dataStart = payload + 1;
            dataLength = length - 1 - pad;
        }
        boolean end = (flags & FLAG_END_STREAM) != 0;
        if (dataLength == 0 && !end) {
            emptyData = counted(emptyData, MAX_EMPTY_DATA, "empty DATA");
        }
        lock.lock();
        try {
            Http2Stream stream = streams.get(streamId);
            if (stream == null || stream.remoteClosed) {
                if (streamId > lastStreamId) {
                    throw new ConnectionError(PROTOCOL_ERROR, "DATA on an idle stream");
                }
                if (stream != null) {
                    resetLocked(stream, STREAM_CLOSED);
                }
                // A stream that is already finished: its data is dropped.
                return;
            }
            if (length > stream.receiveWindow) {
                resetLocked(stream, FLOW_CONTROL_ERROR);
                return;
            }
            stream.receiveWindow -= length;
            // Padding is consumed as soon as it is seen.
            stream.consumed(length - dataLength);
            if (dataLength > 0) {
                stream.append(in, dataStart, dataLength, end);
                stream.received += dataLength;
            }
            if (end) {
                if (stream.declaredLength >= 0 && stream.declaredLength != stream.received) {
                    resetLocked(stream, PROTOCOL_ERROR);
                    return;
                }
                stream.remoteClosed = true;
            }
            stream.changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void onHeaders(int streamId, int flags, int payload, int length) throws IOException {
        if (streamId == 0) {
            throw new ConnectionError(PROTOCOL_ERROR, "HEADERS on stream 0");
        }
        int start = payload;
        int end = payload + length;
        if ((flags & FLAG_PADDED) != 0) {
            if (length < 1) {
                throw new ConnectionError(FRAME_SIZE_ERROR, "Padded HEADERS without a pad length");
            }
            int pad = in[start] & 0xFF;
            start++;
            end -= pad;
        }
        if ((flags & FLAG_PRIORITY) != 0) {
            start += 5;
        }
        if (start > end) {
            throw new ConnectionError(PROTOCOL_ERROR, "Malformed HEADERS frame");
        }
        if ((flags & FLAG_END_HEADERS) != 0) {
            onHeaderBlock(streamId, flags, in, start, end - start);
        } else {
            headerBlockStream = streamId;
            headerBlockFlags = flags;
            headerBlockLength = 0;
            headerBlockFragments = 0;
            // The whole block is on one deadline from here, however many frames it takes: see readFrame.
            if (frameSince == 0) {
                frameSince = Math.max(1, io.tick());
            }
            appendHeaderBlock(start, end - start);
        }
    }

    private void onContinuation(int streamId, int flags, int payload, int length) throws IOException {
        if (headerBlockStream < 0 || streamId != headerBlockStream) {
            throw new ConnectionError(PROTOCOL_ERROR, "Unexpected CONTINUATION");
        }
        // Bounded in number as well as in bytes: an empty fragment adds no bytes.
        if (++headerBlockFragments > MAX_HEADER_FRAGMENTS) {
            throw new ConnectionError(ENHANCE_YOUR_CALM, "Header block in too many frames");
        }
        appendHeaderBlock(payload, length);
        if ((flags & FLAG_END_HEADERS) != 0) {
            int stream = headerBlockStream;
            headerBlockStream = -1;
            frameSince = 0;
            onHeaderBlock(stream, headerBlockFlags, headerBlock, 0, headerBlockLength);
        }
    }

    private void appendHeaderBlock(int offset, int length) throws ConnectionError {
        // A header block is bounded however many frames it is spread over.
        // In long: a header limit near the largest int must not wrap.
        long needed = (long) headerBlockLength + length;
        if (needed > Math.min(server.maxHeaderBytes, BodyGrowth.MAX_BUFFERED)) {
            throw new ConnectionError(ENHANCE_YOUR_CALM, "Header block too large");
        }
        if (headerBlock == null || headerBlock.length < needed) {
            headerBlock = Arrays.copyOf(
                    headerBlock == null ? new byte[0] : headerBlock,
                    (int) Math.min(BodyGrowth.MAX_BUFFERED, Math.max(1024, needed * 2)));
        }
        System.arraycopy(in, offset, headerBlock, headerBlockLength, length);
        headerBlockLength += length;
    }

    private void onHeaderBlock(int streamId, int flags, byte[] block, int offset, int length) throws IOException {
        if (length > server.maxHeaderBytes) {
            throw new ConnectionError(ENHANCE_YOUR_CALM, "Header block too large");
        }
        // Every block is decoded, even for a stream that will be refused: the compression state is shared.
        List<String> fields;
        try {
            fields = decoder.decode(block, offset, length);
        } catch (IOException e) {
            throw new ConnectionError(COMPRESSION_ERROR, "Invalid header block: " + e.getMessage());
        }
        boolean end = (flags & FLAG_END_STREAM) != 0;
        Http2Stream existing;
        lock.lock();
        try {
            existing = streams.get(streamId);
            if (existing != null) {
                // Trailers. They must end the stream and be well formed; their content is not used.
                if (!end || existing.remoteClosed || !Http2Stream.validTrailers(fields)) {
                    resetLocked(existing, PROTOCOL_ERROR);
                    return;
                }
                if (existing.declaredLength >= 0 && existing.declaredLength != existing.received) {
                    resetLocked(existing, PROTOCOL_ERROR);
                    return;
                }
                existing.remoteClosed = true;
                existing.changed.signalAll();
                return;
            }
        } finally {
            lock.unlock();
        }
        if (streamId <= lastStreamId) {
            // A stream that was already closed. Late trailers are ignored.
            return;
        }
        if ((streamId & 1) == 0) {
            throw new ConnectionError(PROTOCOL_ERROR, "Client stream with an even id");
        }
        lastStreamId = streamId;
        if (goingAway || server.draining) {
            sendControl(reset(streamId, REFUSED_STREAM));
            return;
        }
        Http2Stream stream = Http2Stream.create(this, streamId, fields, end);
        if (stream == null) {
            sendControl(reset(streamId, PROTOCOL_ERROR));
            return;
        }
        // Admission, the count of open streams and the idle word change together under the lock, as they do when
        // a stream finishes: the word is 0 exactly while a stream is open.
        lock.lock();
        try {
            if (streams.size() >= MAX_CONCURRENT_STREAMS) {
                sendControl(reset(streamId, REFUSED_STREAM));
                return;
            }
            if (activeStreams.get() == 0) {
                // The connection stops being idle here. If it was given up as idle in the meantime, nothing starts.
                long word = idle.get();
                if (word == IDLE_CLAIMED || !idle.compareAndSet(word, 0)) {
                    throw new IOException("Connection closed as idle");
                }
            }
            stream.sendWindow = peerInitialWindow;
            streams.put(streamId, stream);
            activeStreams.incrementAndGet();
        } finally {
            lock.unlock();
        }
        Thread.startVirtualThread(stream);
    }

    private void onSettings(int streamId, int flags, int payload, int length) throws IOException {
        if (streamId != 0) {
            throw new ConnectionError(PROTOCOL_ERROR, "SETTINGS on a stream");
        }
        if ((flags & FLAG_ACK) != 0) {
            if (length != 0) {
                throw new ConnectionError(FRAME_SIZE_ERROR, "SETTINGS acknowledgement with a payload");
            }
            return;
        }
        if (length % 6 != 0) {
            throw new ConnectionError(FRAME_SIZE_ERROR, "Malformed SETTINGS");
        }
        settingsFrames = counted(settingsFrames, MAX_SETTINGS, "SETTINGS");
        // The smallest and the last header table size this frame set, or -1: a frame may repeat the setting.
        int smallestTable = -1;
        int lastTable = -1;
        for (int p = payload; p < payload + length; p += 6) {
            int id = ((in[p] & 0xFF) << 8) | (in[p + 1] & 0xFF);
            int value = getInt(in, p + 2);
            switch (id) {
                case SETTINGS_HEADER_TABLE_SIZE -> {
                    if (value < 0) {
                        throw new ConnectionError(PROTOCOL_ERROR, "Invalid header table size");
                    }
                    lastTable = Math.min(value, 4096);
                    smallestTable = smallestTable < 0 ? lastTable : Math.min(smallestTable, lastTable);
                }
                case SETTINGS_ENABLE_PUSH -> {
                    if (value != 0 && value != 1) {
                        throw new ConnectionError(PROTOCOL_ERROR, "Invalid ENABLE_PUSH");
                    }
                }
                case SETTINGS_INITIAL_WINDOW_SIZE -> {
                    if (value < 0) {
                        throw new ConnectionError(FLOW_CONTROL_ERROR, "Initial window too large");
                    }
                    lock.lock();
                    try {
                        int delta = value - peerInitialWindow;
                        // Checked for every stream before any is changed. A window may go below zero.
                        for (Http2Stream stream : streams.values()) {
                            if (stream.sendWindow + delta > Integer.MAX_VALUE) {
                                throw new ConnectionError(FLOW_CONTROL_ERROR, "Stream window overflow");
                            }
                        }
                        peerInitialWindow = value;
                        for (Http2Stream stream : streams.values()) {
                            stream.sendWindow += delta;
                            stream.changed.signalAll();
                        }
                    } finally {
                        lock.unlock();
                    }
                }
                case SETTINGS_MAX_FRAME_SIZE -> {
                    if (value < MAX_FRAME_SIZE || value > 16_777_215) {
                        throw new ConnectionError(PROTOCOL_ERROR, "Invalid maximum frame size");
                    }
                    // Larger frames gain nothing here; responses are written in frames of at most 16 KB.
                    peerMaxFrameSize = MAX_FRAME_SIZE;
                }
                default -> {
                    // SETTINGS_MAX_CONCURRENT_STREAMS and SETTINGS_MAX_HEADER_LIST_SIZE do not constrain a server
                    // that pushes nothing and sends small header lists; unknown settings are ignored.
                }
            }
        }
        // The acknowledgement, followed by those two sizes if the frame set any: see flushControlLocked.
        byte[] ack = frame(TYPE_SETTINGS, FLAG_ACK, 0, 0);
        if (lastTable >= 0) {
            ack = Arrays.copyOf(ack, FRAME_HEADER + 8);
            putInt(ack, FRAME_HEADER, smallestTable);
            putInt(ack, FRAME_HEADER + 4, lastTable);
        }
        sendControl(ack);
    }

    private void onWindowUpdate(int streamId, int payload, int length) throws IOException {
        if (length != 4) {
            throw new ConnectionError(FRAME_SIZE_ERROR, "Malformed WINDOW_UPDATE");
        }
        int increment = getInt(in, payload) & 0x7FFFFFFF;
        lock.lock();
        try {
            if (streamId == 0) {
                if (increment == 0) {
                    throw new ConnectionError(PROTOCOL_ERROR, "WINDOW_UPDATE of 0");
                }
                connectionSendWindow += increment;
                if (connectionSendWindow > Integer.MAX_VALUE) {
                    throw new ConnectionError(FLOW_CONTROL_ERROR, "Connection window overflow");
                }
                for (Http2Stream stream : streams.values()) {
                    stream.changed.signalAll();
                }
                return;
            }
            Http2Stream stream = streams.get(streamId);
            if (stream == null) {
                if (streamId > lastStreamId) {
                    throw new ConnectionError(PROTOCOL_ERROR, "WINDOW_UPDATE on an idle stream");
                }
                return;
            }
            if (increment == 0 || stream.sendWindow + increment > Integer.MAX_VALUE) {
                resetLocked(stream, increment == 0 ? PROTOCOL_ERROR : FLOW_CONTROL_ERROR);
                return;
            }
            stream.sendWindow += increment;
            stream.changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void onReset(int streamId, int payload, int length) throws IOException {
        if (length != 4) {
            throw new ConnectionError(FRAME_SIZE_ERROR, "Malformed RST_STREAM");
        }
        if (streamId == 0 || streamId > lastStreamId) {
            throw new ConnectionError(PROTOCOL_ERROR, "RST_STREAM on an idle stream");
        }
        // Opening streams and resetting them at once makes the server work for nothing.
        resets = counted(resets, MAX_RESETS, "RST_STREAM");
        lock.lock();
        try {
            Http2Stream stream = streams.get(streamId);
            if (stream != null) {
                stream.peerReset = true;
                stream.cancelledLocked();
            }
        } finally {
            lock.unlock();
        }
    }

    private void onPing(int streamId, int flags, int payload, int length) throws IOException {
        if (streamId != 0) {
            throw new ConnectionError(PROTOCOL_ERROR, "PING on a stream");
        }
        if (length != 8) {
            throw new ConnectionError(FRAME_SIZE_ERROR, "Malformed PING");
        }
        if ((flags & FLAG_ACK) != 0) {
            return;
        }
        pings = counted(pings, MAX_PINGS, "PING");
        byte[] ack = frame(TYPE_PING, FLAG_ACK, 0, 8);
        System.arraycopy(in, payload, ack, FRAME_HEADER, 8);
        sendControl(ack);
    }

    private void onGoAway(int streamId, int length) throws IOException {
        if (streamId != 0 || length < 8) {
            throw new ConnectionError(PROTOCOL_ERROR, "Malformed GOAWAY");
        }
        // The peer will open no more streams. Finish the ones in flight, then close.
        goingAway = true;
    }

    private void onPriority(int streamId, int length) throws IOException {
        if (streamId == 0) {
            throw new ConnectionError(PROTOCOL_ERROR, "PRIORITY on stream 0");
        }
        if (length != 5) {
            throw new ConnectionError(FRAME_SIZE_ERROR, "Malformed PRIORITY");
        }
        priorities = counted(priorities, MAX_PRIORITY, "PRIORITY");
    }

    // ---------------------------------------------------------------- streams

    /** Resets a stream because of something the peer did. Caller holds {@link #lock}. */
    private void resetLocked(Http2Stream stream, int code) throws IOException {
        stream.failure = new IOException("Stream reset: HTTP/2 error " + code);
        stream.resetSent = true;
        // Before the reset is queued: see checkNotReset.
        stream.resetQueued = true;
        stream.cancelledLocked();
        sendControl(reset(stream.id, code));
    }

    /** Called by a stream's thread when its exchange is over. */
    void streamDone(Http2Stream stream) {
        boolean last;
        lock.lock();
        try {
            if (streams.remove(stream.id) == null) {
                return;
            }
            last = activeStreams.decrementAndGet() == 0;
            if (last) {
                idle.set(idleWord(io.tick()));
            }
        } finally {
            lock.unlock();
        }
        if (last && (goingAway || failed)) {
            // Nothing is in flight and no new stream will be accepted.
            io.close();
        }
    }

    private void failAllStreams() {
        failed = true;
        lock.lock();
        try {
            for (Http2Stream stream : streams.values()) {
                if (stream.failure == null) {
                    stream.failure = new IOException("Connection closed");
                }
                stream.cancelledLocked();
            }
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------- flow control for sending

    /**
     * Takes up to {@code want} bytes of send window for a stream, waiting while there is none.
     *
     * @param wait whether to wait; if false, 0 is returned when no window is available
     */
    int acquireSendWindow(Http2Stream stream, int want, boolean wait) throws IOException {
        lock.lock();
        try {
            while (true) {
                stream.checkOpenLocked();
                long available = Math.min(connectionSendWindow, stream.sendWindow);
                if (available > 0) {
                    int granted = (int) Math.min(want, available);
                    connectionSendWindow -= granted;
                    stream.sendWindow -= granted;
                    return granted;
                }
                if (!wait) {
                    return 0;
                }
                stream.awaitWindow();
            }
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------- writing

    /**
     * Queues a frame that is not part of a response. It is written by the response writer that next holds the
     * write lock, or by the control writer. Never writes and never waits: the reader, the sweeper and shutdown
     * call this, and none of them may be held up by a peer that is not reading.
     */
    void sendControl(byte[] frame) throws IOException {
        if (queuedControl.incrementAndGet() > MAX_QUEUED_CONTROL_FRAMES) {
            // The peer makes the server produce frames faster than it reads them.
            io.timeOut();
            throw new IOException("Too many frames waiting to be written");
        }
        control.add(frame);
        LockSupport.unpark(controlWriter);
    }

    private void flushControlLocked() throws IOException {
        byte[] frame;
        while ((frame = control.poll()) != null) {
            queuedControl.decrementAndGet();
            if (frame.length > FRAME_HEADER && frame[3] == TYPE_SETTINGS && (frame[4] & FLAG_ACK) != 0) {
                // An acknowledgement of settings that changed the header table size. The sizes ride behind the
                // frame so that the encoder takes them exactly when the acknowledgement is written, by the thread
                // that writes it: a size update can then neither go out before the acknowledgement, which the
                // peer would refuse, nor be missing from the first header block after it. The smallest size is
                // applied, then the last: the encoder evicts down to the first and tells the peer of both.
                io.write(frame, 0, FRAME_HEADER);
                for (int p = FRAME_HEADER; p < frame.length; p += 4) {
                    encoder.setMaxTableSize(getInt(frame, p));
                }
                continue;
            }
            io.write(frame, 0, frame.length);
        }
    }

    /**
     * Writes a response head and, if it fits in the window already taken for it, the whole body, in one write.
     *
     * @param body the first {@code bodyLength} bytes of the body to send with the head, or null
     * @param endStream whether this ends the response
     */
    void writeHeaders(
            Http2Stream stream,
            int status,
            HttpHeaders headers,
            long contentLength,
            byte[] body,
            int bodyOffset,
            int bodyLength,
            boolean endStream
    ) throws IOException {
        writeLock.lock();
        try {
            flushControlLocked();
            checkNotReset(stream, bodyLength);
            headerBuffer.reset();
            encoder.beginHeaderBlock(headerBuffer);
            encoder.encodeHeader(headerBuffer, ":status", statusText(status), false);
            headers.forEachEntry(this, HEADER_ENCODER);
            if (contentLength >= 0) {
                encoder.encodeHeader(headerBuffer, "content-length", Long.toString(contentLength), false);
            }
            byte[] block = headerBuffer.array();
            int blockLength = headerBuffer.size();
            int max = peerMaxFrameSize;
            int p = 0;
            int sent = 0;
            boolean first = true;
            do {
                int n = Math.min(max, blockLength - sent);
                boolean last = sent + n == blockLength;
                int flags =
                        (last ? FLAG_END_HEADERS : 0) | (first && endStream && bodyLength == 0 ? FLAG_END_STREAM : 0);
                p = ensureOut(p, FRAME_HEADER + n);
                putFrameHeader(out, p, n, first ? TYPE_HEADERS : TYPE_CONTINUATION, flags, stream.id);
                System.arraycopy(block, sent, out, p + FRAME_HEADER, n);
                p += FRAME_HEADER + n;
                sent += n;
                first = false;
            } while (sent < blockLength);
            int offset = bodyOffset;
            int remaining = bodyLength;
            while (remaining > 0) {
                int n = Math.min(max, remaining);
                boolean last = n == remaining;
                p = ensureOut(p, FRAME_HEADER + n);
                putFrameHeader(out, p, n, TYPE_DATA, last && endStream ? FLAG_END_STREAM : 0, stream.id);
                System.arraycopy(body, offset, out, p + FRAME_HEADER, n);
                p += FRAME_HEADER + n;
                offset += n;
                remaining -= n;
            }
            io.write(out, 0, p);
            flushControlLocked();
        } finally {
            writeLock.unlock();
        }
    }

    private static final HttpHeaders.HeaderWithValueConsumer<Http2Connection> HEADER_ENCODER =
            Http2Connection::encodeHeader;

    private void encodeHeader(String name, String value) {
        // Headers that describe an HTTP/1 connection have no meaning here and are forbidden; the length is set
        // by the engine, which knows it.
        switch (name) {
            case "connection", "transfer-encoding", "keep-alive", "upgrade", "proxy-connection", "content-length" -> {
                return;
            }
            default -> {
                try {
                    encoder.encodeHeader(headerBuffer, name, value, false);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
    }

    /** Writes body data for which send window has already been taken. */
    void writeData(Http2Stream stream, byte[] data, int offset, int length, boolean endStream) throws IOException {
        writeLock.lock();
        try {
            flushControlLocked();
            checkNotReset(stream, length);
            int max = peerMaxFrameSize;
            int p = 0;
            int remaining = length;
            do {
                int n = Math.min(max, remaining);
                boolean last = n == remaining;
                p = ensureOut(p, FRAME_HEADER + n);
                putFrameHeader(out, p, n, TYPE_DATA, last && endStream ? FLAG_END_STREAM : 0, stream.id);
                System.arraycopy(data, offset, out, p + FRAME_HEADER, n);
                p += FRAME_HEADER + n;
                offset += n;
                remaining -= n;
            } while (remaining > 0);
            io.write(out, 0, p);
            flushControlLocked();
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Refuses to write a response frame for a stream this server has reset. Called with the write lock held, after
     * the queued frames have been written: a reset is queued only after the stream is marked, so if the reset has
     * gone out the mark is visible here, and if it has not, it goes out after the frame about to be written. A
     * frame after the reset would be an error the peer may end the whole connection for.
     *
     * @param reserved send window taken for the frame, which is given back
     */
    private void checkNotReset(Http2Stream stream, int reserved) throws IOException {
        if (!stream.resetQueued) {
            return;
        }
        if (reserved > 0) {
            lock.lock();
            try {
                connectionSendWindow += reserved;
                for (Http2Stream other : streams.values()) {
                    other.changed.signalAll();
                }
            } finally {
                lock.unlock();
            }
        }
        throw new IOException("Stream reset");
    }

    private int ensureOut(int p, int extra) {
        if (p + extra > out.length) {
            out = Arrays.copyOf(out, Math.max(p + extra, out.length * 2));
        }
        return p;
    }

    private static final String[] STATUS_TEXT = new String[600];

    private static String statusText(int status) {
        if (status < 0 || status >= STATUS_TEXT.length) {
            return Integer.toString(status);
        }
        String text = STATUS_TEXT[status];
        if (text == null) {
            text = Integer.toString(status);
            STATUS_TEXT[status] = text;
        }
        return text;
    }

    // ---------------------------------------------------------------- shutdown and timeouts

    /** Tells the peer to open no more streams. Called when the server starts to shut down. */
    void drain() {
        if (goingAway) {
            return;
        }
        goingAway = true;
        // Only queued: shutdown must not wait on this peer. The connection closes when its last stream finishes,
        // or at once through closeIfIdle if none is open.
        try {
            sendControl(goAwayFrame(NO_ERROR));
        } catch (IOException e) {
            LOGGER.debug("Could not send GOAWAY", e);
        }
    }

    private void goAway(int code) {
        goingAway = true;
        try {
            writeLock.lock();
            try {
                flushControlLocked();
                byte[] frame = goAwayFrame(code);
                io.write(frame, 0, frame.length);
            } finally {
                writeLock.unlock();
            }
        } catch (IOException e) {
            LOGGER.debug("Could not send GOAWAY", e);
        }
    }

    private byte[] goAwayFrame(int code) {
        byte[] frame = frame(TYPE_GOAWAY, 0, 0, 8);
        putInt(frame, FRAME_HEADER, lastStreamId);
        putInt(frame, FRAME_HEADER + 4, code);
        return frame;
    }

    /**
     * Closes the connection if no stream is open, for shutdown.
     *
     * @return whether it was idle
     */
    boolean closeIfIdle() {
        long word = idle.get();
        if (word != 0 && word != IDLE_CLAIMED && idle.compareAndSet(word, IDLE_CLAIMED)) {
            io.timeOut();
            return true;
        }
        return word == IDLE_CLAIMED;
    }

    /** Called by the sweeper once per tick. */
    void sweep(int tick, int idleTicks, int readTicks) {
        // No stream open for too long.
        long word = idle.get();
        if (word != 0 && word != IDLE_CLAIMED
                && tick - (int) (word >> 1) > idleTicks
                && idle.compareAndSet(word, IDLE_CLAIMED)) {
            io.timeOut();
            return;
        }
        // A frame that began to arrive and never finished.
        int since = frameSince;
        if (since != 0 && tick - since > readTicks) {
            io.timeOut();
            return;
        }
        // A write the peer is not taking.
        io.sweepWrites(tick, readTicks);
        // The control writer is woken when a frame is queued; this costs nothing and covers a missed wake-up.
        if (!control.isEmpty()) {
            LockSupport.unpark(controlWriter);
        }
        // Streams waiting on the peer for request data or for send window.
        lock.lock();
        try {
            for (Http2Stream stream : streams.values()) {
                int reading = stream.readWaitingSince;
                int writing = stream.windowWaitingSince;
                if (stream.failure == null
                        && ((reading != 0 && tick - reading > readTicks)
                                || (writing != 0 && tick - writing > readTicks))) {
                    stream.failure = new IOException("Timed out waiting for the peer");
                    stream.cancelledLocked();
                }
            }
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------- frames

    static byte[] frame(int type, int flags, int streamId, int length) {
        byte[] frame = new byte[FRAME_HEADER + length];
        putFrameHeader(frame, 0, length, type, flags, streamId);
        return frame;
    }

    static byte[] reset(int streamId, int code) {
        byte[] frame = frame(TYPE_RST_STREAM, 0, streamId, 4);
        putInt(frame, FRAME_HEADER, code);
        return frame;
    }

    static byte[] windowUpdate(int streamId, int increment) {
        byte[] frame = frame(TYPE_WINDOW_UPDATE, 0, streamId, 4);
        putInt(frame, FRAME_HEADER, increment);
        return frame;
    }

    static void putFrameHeader(byte[] b, int p, int length, int type, int flags, int streamId) {
        b[p] = (byte) (length >>> 16);
        b[p + 1] = (byte) (length >>> 8);
        b[p + 2] = (byte) length;
        b[p + 3] = (byte) type;
        b[p + 4] = (byte) flags;
        putInt(b, p + 5, streamId);
    }

    static void putInt(byte[] b, int p, int value) {
        b[p] = (byte) (value >>> 24);
        b[p + 1] = (byte) (value >>> 16);
        b[p + 2] = (byte) (value >>> 8);
        b[p + 3] = (byte) value;
    }

    static int getInt(byte[] b, int p) {
        return ((b[p] & 0xFF) << 24) | ((b[p + 1] & 0xFF) << 16) | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
    }

    /** Builds request headers from a decoded field list, keeping the canonical names the decoder produced. */
    static ModifiableHttpHeaders newHeaders(int fields) {
        return HttpHeaders.ofModifiable(fields);
    }

    static final String HOST = HeaderName.HOST.name();

    /** A violation that ends the connection. */
    static final class ConnectionError extends IOException {
        final int code;

        ConnectionError(int code, String message) {
            super(message);
            this.code = code;
        }
    }
}
