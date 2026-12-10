/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.json.jackson;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.smithy.java.core.schema.PreludeSchemas;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.core.serde.ShapeDeserializer;
import software.amazon.smithy.java.json.JsonSettings;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.traits.DiscriminatedTrait;

/**
 * Shows which way the fields in front of a discriminator are read: re-read from the input bytes, which spends the
 * rescan budget, or captured as documents, which does not.
 */
final class DiscriminatedUnionRereadTest {

    // Event := @discriminated("type") union { record: Record }
    // Record := structure { s: String, i: Integer }
    private static final Schema EVENT;

    static {
        var record = Schema.structureBuilder(ShapeId.from("smithy.example#Record"));
        record.putMember("s", PreludeSchemas.STRING);
        record.putMember("i", PreludeSchemas.INTEGER);
        var event = Schema.unionBuilder(ShapeId.from("smithy.example#Event"), new DiscriminatedTrait("type"));
        event.putMember("record", record);
        EVENT = event.build();
    }

    private static final String LAST = "{\"s\":\"text\",\"i\":1,\"type\":\"record\"}";
    private static final String FIRST = "{\"type\":\"record\",\"s\":\"text\",\"i\":1}";

    @Test
    void fieldsInFrontOfTheDiscriminatorAreReReadFromTheInput() {
        var bytes = LAST.getBytes(StandardCharsets.UTF_8);
        var read = read(bytes);

        assertThat(read.values).isEqualTo(Map.of("s", "text", "i", 1));
        // The prefix is the two fields and the object's opening and closing braces.
        assertThat(read.remainingBudget).isEqualTo(bytes.length * 2 - "{\"s\":\"text\",\"i\":1}".length());
    }

    @Test
    void aDiscriminatorInFirstPositionNeedsNoBudget() {
        var read = read(FIRST.getBytes(StandardCharsets.UTF_8));

        assertThat(read.values).isEqualTo(Map.of("s", "text", "i", 1));
        assertThat(read.remainingBudget).isEqualTo(-1);
    }

    // Jackson reports no byte offsets for UTF-16 and UTF-32, so that input is converted to UTF-8 before it is read.
    @ParameterizedTest
    @MethodSource("encodings")
    void inputInAnotherEncodingIsConvertedAndReReadFromTheInput(String name, byte[] bytes) {
        var utf8Length = LAST.getBytes(StandardCharsets.UTF_8).length;
        var read = read(bytes);

        assertThat(read.values).isEqualTo(Map.of("s", "text", "i", 1));
        // The byte order mark of UTF-16 converts to the three bytes of the UTF-8 one. The decoder of UTF-32 drops it.
        int bom = name.startsWith("UTF-16") && name.endsWith("with BOM") ? 3 : 0;
        assertThat(read.remainingBudget)
                .isEqualTo((utf8Length + bom) * 2 - "{\"s\":\"text\",\"i\":1}".length());
    }

    static Stream<Arguments> encodings() {
        var json = LAST;
        return Stream.of(
                Arguments.of("UTF-16LE", json.getBytes(StandardCharsets.UTF_16LE)),
                Arguments.of("UTF-16BE", json.getBytes(StandardCharsets.UTF_16BE)),
                Arguments.of("UTF-16LE with BOM", withBom(json, StandardCharsets.UTF_16LE, new byte[] {-1, -2})),
                Arguments.of("UTF-16BE with BOM", withBom(json, StandardCharsets.UTF_16BE, new byte[] {-2, -1})),
                Arguments.of("UTF-32LE", json.getBytes(Charset.forName("UTF-32LE"))),
                Arguments.of("UTF-32BE", json.getBytes(Charset.forName("UTF-32BE"))),
                Arguments.of(
                        "UTF-32LE with BOM",
                        withBom(json, Charset.forName("UTF-32LE"), new byte[] {-1, -2, 0, 0})),
                Arguments.of(
                        "UTF-32BE with BOM",
                        withBom(json, Charset.forName("UTF-32BE"), new byte[] {0, 0, -2, -1})));
    }

    private static byte[] withBom(String json, Charset charset, byte[] bom) {
        var body = json.getBytes(charset);
        var result = new byte[bom.length + body.length];
        System.arraycopy(bom, 0, result, 0, bom.length);
        System.arraycopy(body, 0, result, bom.length, body.length);
        return result;
    }

    @Test
    void malformedUtf16IsRejected() {
        var bytes = "{\"s\":\"X\",\"type\":\"record\"}".getBytes(StandardCharsets.UTF_16LE);
        // Replace the X with a high surrogate that has no low surrogate after it.
        int x = 12;
        assertThat(bytes[x]).isEqualTo((byte) 'X');
        bytes[x] = 0x00;
        bytes[x + 1] = (byte) 0xD8;

        Assertions.assertThatThrownBy(() -> read(bytes))
                .isInstanceOf(SerializationException.class);
    }

    @Test
    void inputWithAByteOrderMarkIsReReadFromTheInput() {
        var utf8 = LAST.getBytes(StandardCharsets.UTF_8);
        var bytes = new byte[utf8.length + 3];
        bytes[0] = (byte) 0xEF;
        bytes[1] = (byte) 0xBB;
        bytes[2] = (byte) 0xBF;
        System.arraycopy(utf8, 0, bytes, 3, utf8.length);
        var read = read(bytes);

        assertThat(read.values).isEqualTo(Map.of("s", "text", "i", 1));
        assertThat(read.remainingBudget).isEqualTo(bytes.length * 2 - "{\"s\":\"text\",\"i\":1}".length());
    }

    private record Read(Map<String, Object> values, int remainingBudget) {}

    private static Read read(byte[] bytes) {
        var de = (JacksonJsonDeserializer) new JacksonJsonSerdeProvider()
                .newDeserializer(bytes, JsonSettings.builder().build());
        var values = new LinkedHashMap<String, Object>();
        de.readStruct(EVENT, values, (state, member, memberDe) -> {
            memberDe.readStruct(member, state, new ShapeDeserializer.StructMemberConsumer<Map<String, Object>>() {
                @Override
                public void accept(Map<String, Object> s, Schema m, ShapeDeserializer d) {
                    s.put(m.memberName(), m.memberName().equals("i") ? d.readInteger(m) : d.readString(m));
                }
            });
        });
        de.close();
        return new Read(values, de.remainingRescanBudget());
    }
}
