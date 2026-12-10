/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.json.jackson;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import software.amazon.smithy.java.core.serde.SerializationException;

/**
 * Detects JSON input that is encoded as UTF-16 or UTF-32 and converts it to UTF-8.
 *
 * <p>Jackson reads all of these encodings, but only reports byte offsets into the input for UTF-8. The deserializer
 * re-reads parts of the input by offset, so it reads the converted bytes.
 *
 * <p>The encoding is detected as in RFC 4627 section 3: a byte order mark, or the pattern of zero bytes in the first
 * four bytes that results from the first two characters of the text being ASCII.
 */
final class JsonInputEncoding {

    private static final Charset UTF_32BE = Charset.forName("UTF-32BE");
    private static final Charset UTF_32LE = Charset.forName("UTF-32LE");

    private JsonInputEncoding() {}

    /**
     * Converts input to UTF-8 if it is not already.
     *
     * @param source the input
     * @param offset where the input starts in {@code source}
     * @param length the length of the input
     * @return the input as UTF-8, or null if it is UTF-8 or the encoding is not one that is converted
     * @throws SerializationException if the input is malformed in its encoding
     */
    static byte[] toUtf8(byte[] source, int offset, int length) {
        Charset charset = detect(source, offset, length);
        if (charset == null) {
            return null;
        }
        try {
            var decoder = charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            var chars = decoder.decode(ByteBuffer.wrap(source, offset, length));
            var utf8 = StandardCharsets.UTF_8.encode(chars);
            byte[] result = new byte[utf8.remaining()];
            utf8.get(result);
            return result;
        } catch (CharacterCodingException e) {
            throw new SerializationException("Invalid " + charset.name() + " input: " + e.getMessage(), e);
        }
    }

    // Returns null for UTF-8, which includes input too short to tell.
    private static Charset detect(byte[] source, int offset, int length) {
        if (length < 2) {
            return null;
        }
        int b0 = source[offset] & 0xFF;
        int b1 = source[offset + 1] & 0xFF;
        int b2 = length > 2 ? source[offset + 2] & 0xFF : -1;
        int b3 = length > 3 ? source[offset + 3] & 0xFF : -1;
        if (b0 == 0xFE && b1 == 0xFF) {
            return StandardCharsets.UTF_16BE;
        }
        if (b0 == 0xFF && b1 == 0xFE) {
            return b2 == 0 && b3 == 0 ? UTF_32LE : StandardCharsets.UTF_16LE;
        }
        if (b0 == 0) {
            // 00 00 FE FF is the byte order mark of UTF-32BE, and 00 00 00 xx is its ASCII pattern.
            return b1 == 0 ? UTF_32BE : StandardCharsets.UTF_16BE;
        }
        if (b1 == 0) {
            return b2 == 0 && b3 == 0 ? UTF_32LE : StandardCharsets.UTF_16LE;
        }
        return null;
    }
}
