/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.events;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import software.amazon.eventstream.Message;
import software.amazon.smithy.java.core.serde.event.EventStreamingProtocolException;
import software.amazon.smithy.java.core.serde.event.FrameDecoder;
import software.amazon.smithy.java.core.serde.event.FrameProcessor;

/**
 * Decodes bytes into {@link AwsEventFrame}.
 *
 * <p>The decoder holds an incomplete message only as it arrives: its buffer grows with the bytes received, never
 * with the length a message announces, and a message that announces more than the limit is refused before any of
 * it is stored. A complete message that arrives in one piece is decoded where it is, without being copied.
 */
public final class AwsFrameDecoder implements FrameDecoder<AwsEventFrame> {

    /** The largest message the event stream encoding allows: 16 MiB of payload and its headers. */
    public static final int DEFAULT_MAX_MESSAGE_BYTES = 24 * 1024 * 1024;

    /** Total length, headers length and the checksum of the two. */
    private static final int PRELUDE_LENGTH = 12;
    /** The prelude and the message checksum: a message with no headers and no payload. */
    private static final int MIN_MESSAGE_LENGTH = 16;
    private static final int INITIAL_BUFFER = 256;

    private final FrameProcessor<AwsEventFrame> frameProcessor;
    private final int maxMessageBytes;
    /** The bytes of a message that is not complete yet. */
    private byte[] partial;
    private int partialLength;
    /** The length the incomplete message announced, or -1 until its prelude is complete. */
    private int partialTotal = -1;

    public AwsFrameDecoder(FrameProcessor<AwsEventFrame> frameProcessor) {
        this(frameProcessor, DEFAULT_MAX_MESSAGE_BYTES);
    }

    /**
     * @param maxMessageBytes the largest message accepted, headers and framing included
     */
    public AwsFrameDecoder(FrameProcessor<AwsEventFrame> frameProcessor, int maxMessageBytes) {
        if (maxMessageBytes < MIN_MESSAGE_LENGTH) {
            throw new IllegalArgumentException("maxMessageBytes must be at least " + MIN_MESSAGE_LENGTH);
        }
        this.frameProcessor = frameProcessor;
        this.maxMessageBytes = maxMessageBytes;
    }

    @Override
    public List<AwsEventFrame> decode(ByteBuffer buffer) {
        var result = new ArrayList<AwsEventFrame>(2);
        while (buffer.hasRemaining()) {
            if (partialLength == 0) {
                // Nothing is held: a message that is all here is decoded in place.
                if (buffer.remaining() >= PRELUDE_LENGTH) {
                    int total = totalLength(buffer, buffer.position());
                    if (buffer.remaining() >= total) {
                        ByteBuffer message = buffer.slice(buffer.position(), total);
                        buffer.position(buffer.position() + total);
                        emit(message, result);
                        continue;
                    }
                }
                hold(buffer, Math.min(buffer.remaining(), PRELUDE_LENGTH));
            }
            if (partialTotal < 0) {
                if (partialLength < PRELUDE_LENGTH) {
                    hold(buffer, Math.min(buffer.remaining(), PRELUDE_LENGTH - partialLength));
                    if (partialLength < PRELUDE_LENGTH) {
                        break;
                    }
                }
                partialTotal = totalLength(ByteBuffer.wrap(partial, 0, PRELUDE_LENGTH), 0);
            }
            hold(buffer, Math.min(buffer.remaining(), partialTotal - partialLength));
            if (partialLength < partialTotal) {
                break;
            }
            // The message owns its array from here: the next one starts a new buffer.
            ByteBuffer message = ByteBuffer.wrap(partial, 0, partialTotal);
            partial = null;
            partialLength = 0;
            partialTotal = -1;
            emit(message, result);
        }
        return result;
    }

    /** Reads and checks a message's announced length from its prelude. Nothing is stored on its say-so before. */
    private int totalLength(ByteBuffer buffer, int at) {
        int total = buffer.getInt(at);
        var crc = new CRC32();
        crc.update(buffer.slice(at, 8));
        if ((int) crc.getValue() != buffer.getInt(at + 8)) {
            throw new EventStreamingProtocolException("Event stream prelude checksum mismatch");
        }
        if (total < MIN_MESSAGE_LENGTH || total > maxMessageBytes) {
            throw new EventStreamingProtocolException(
                    "Event stream message of " + Integer.toUnsignedString(total) + " bytes; the limit is "
                            + maxMessageBytes);
        }
        return total;
    }

    /** Moves {@code count} bytes into the partial message, growing its buffer by what has arrived. */
    private void hold(ByteBuffer buffer, int count) {
        if (count == 0) {
            return;
        }
        int needed = partialLength + count;
        if (partial == null) {
            partial = new byte[Math.max(INITIAL_BUFFER, needed)];
        } else if (partial.length < needed) {
            int limit = partialTotal < 0 ? Integer.MAX_VALUE : partialTotal;
            partial = Arrays.copyOf(partial, Math.max(needed, (int) Math.min(limit, partial.length * 2L)));
        }
        buffer.get(partial, partialLength, count);
        partialLength = needed;
    }

    private void emit(ByteBuffer message, List<AwsEventFrame> result) {
        Message decoded;
        try {
            decoded = Message.decode(message);
        } catch (RuntimeException e) {
            throw new EventStreamingProtocolException("Malformed event stream message: " + e.getMessage());
        }
        var transformed = frameProcessor.transformFrame(new AwsEventFrame(decoded));
        if (transformed != null) {
            result.add(transformed);
        }
    }
}
