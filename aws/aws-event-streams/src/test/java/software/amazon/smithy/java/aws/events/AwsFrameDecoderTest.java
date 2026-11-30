/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.events;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import software.amazon.eventstream.Message;
import software.amazon.smithy.java.core.serde.event.EventStreamingProtocolException;

public class AwsFrameDecoderTest {

    private static byte[] message(String payload) {
        var headers = HeadersBuilder.forEvent().eventType("e").build();
        ByteBuffer encoded = new Message(headers, payload.getBytes(StandardCharsets.UTF_8)).toByteBuffer();
        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        return bytes;
    }

    private static List<String> payloads(List<AwsEventFrame> frames) {
        var result = new ArrayList<String>();
        for (var frame : frames) {
            result.add(new String(frame.unwrap().getPayload(), StandardCharsets.UTF_8));
        }
        return result;
    }

    @Test
    public void decodesMessagesHoweverTheBytesAreSplit() {
        byte[] one = message("first");
        byte[] two = message("x".repeat(1000));
        byte[] three = message("");
        byte[] all = new byte[one.length + two.length + three.length];
        System.arraycopy(one, 0, all, 0, one.length);
        System.arraycopy(two, 0, all, one.length, two.length);
        System.arraycopy(three, 0, all, one.length + two.length, three.length);
        var expected = List.of("first", "x".repeat(1000), "");

        // All at once, and in pieces of every small size, which puts a split at every position of a prelude.
        for (int piece : new int[] {all.length, 1, 2, 3, 5, 7, 11, 13, 64, 1000}) {
            var decoder = new AwsFrameDecoder(frame -> frame);
            var decoded = new ArrayList<String>();
            for (int at = 0; at < all.length; at += piece) {
                int n = Math.min(piece, all.length - at);
                decoded.addAll(payloads(decoder.decode(ByteBuffer.wrap(all, at, n))));
            }
            assertEquals(expected, decoded, "piece size " + piece);
        }
    }

    @Test
    public void refusesAMessageLargerThanTheLimitFromItsPreludeAlone() {
        // A valid prelude that announces 24 MiB, and nothing else.
        ByteBuffer prelude = ByteBuffer.allocate(12);
        prelude.putInt(24 * 1024 * 1024).putInt(0);
        var crc = new CRC32();
        crc.update(prelude.array(), 0, 8);
        prelude.putInt((int) crc.getValue()).flip();

        var decoder = new AwsFrameDecoder(frame -> frame, 1024 * 1024);
        var error = assertThrows(EventStreamingProtocolException.class, () -> decoder.decode(prelude));
        assertTrue(error.getMessage().contains("limit"), error.getMessage());
    }

    @Test
    public void refusesAPreludeWhoseChecksumDoesNotMatch() {
        byte[] bytes = message("payload");
        bytes[9] ^= 0x55;
        var decoder = new AwsFrameDecoder(frame -> frame);
        assertThrows(EventStreamingProtocolException.class, () -> decoder.decode(ByteBuffer.wrap(bytes)));
    }

    @Test
    public void refusesAMessageWhoseChecksumDoesNotMatch() {
        byte[] bytes = message("payload");
        bytes[bytes.length - 1] ^= 0x55;
        var decoder = new AwsFrameDecoder(frame -> frame);
        assertThrows(EventStreamingProtocolException.class, () -> decoder.decode(ByteBuffer.wrap(bytes)));
    }

    @Test
    public void aMessageThatArrivesWholeKeepsItsPayload() {
        byte[] bytes = message("kept");
        var frames = new AwsFrameDecoder(frame -> frame).decode(ByteBuffer.wrap(bytes));
        // The caller reuses its buffer for the next read.
        Arrays.fill(bytes, (byte) 0);
        assertArrayEquals("kept".getBytes(StandardCharsets.UTF_8), frames.get(0).unwrap().getPayload());
    }
}
