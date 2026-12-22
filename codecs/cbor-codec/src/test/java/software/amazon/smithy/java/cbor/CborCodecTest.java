/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.cbor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.smithy.java.codecs.commons.OutputBuffers;
import software.amazon.smithy.java.core.schema.PreludeSchemas;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.BigNumbers;
import software.amazon.smithy.java.core.serde.MapSerializer;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.core.serde.ShapeDeserializer;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.java.io.ByteBufferOutputStream;
import software.amazon.smithy.java.io.ByteBufferUtils;
import software.amazon.smithy.java.io.datastream.PooledDataStream;
import software.amazon.smithy.model.shapes.ShapeId;

class CborCodecTest {

    @Test
    void idleSerializersDoNotPinACodecsPool() throws Exception {
        WeakReference<OutputBuffers> pool = serializeWithADedicatedPoolThenDropIt();
        for (int i = 0; i < 50 && pool.get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }
        Assertions.assertNull(pool.get(),
                "a codec's pool must be collectible once the codec is gone");
    }

    private static WeakReference<OutputBuffers> serializeWithADedicatedPoolThenDropIt() {
        var pool = OutputBuffers.create();
        var bird = new SerializableStruct() {
            @Override
            public Schema schema() {
                return CborTestData.BIRD;
            }

            @Override
            public void serializeMembers(ShapeSerializer serializer) {
                serializer.writeString(CborTestData.BIRD_NAME, "tweety");
            }

            @Override
            public <T> T getMemberValue(Schema member) {
                return null;
            }
        };
        try (var codec = Rpcv2CborCodec.builder().outputBuffers(pool).build()) {
            ((PooledDataStream) codec.serializeToDataStream(bird, "application/cbor")).release();
            codec.serialize(bird);
        }
        return new WeakReference<>(pool);
    }

    private static final CborSettings SETTINGS = CborSettings.defaultSettings();
    private static final DefaultCborSerdeProvider CODEC = new DefaultCborSerdeProvider();

    private static ByteBuffer roundTrip(SerializableStruct shape) {
        return CODEC.serialize(shape, SETTINGS);
    }

    @Nested
    class SerializerPoolTest {
        @Test
        void acquireAndReleaseReturnsToPool() {
            var s1 = CborSerializer.acquire(OutputBuffers.shared());
            CborSerializer.release(s1, false);

            var s2 = CborSerializer.acquire(OutputBuffers.shared());
            // Pool may or may not return the same instance depending on thread,
            // but it should not throw.
            assertNotNull(s2);
            CborSerializer.release(s2, false);
        }

        @Test
        void acquireProducesCleanState() {
            var s = CborSerializer.acquire(OutputBuffers.shared());
            assertEquals(0, s.pos);
            CborSerializer.release(s, false);
        }

        @Test
        void releaseReturnsTheWorkingBufferToTheSerializersPool() {
            var pool = OutputBuffers.create();
            var s = CborSerializer.acquire(pool);
            s.writeString(PreludeSchemas.STRING, "x".repeat(100_000));
            byte[] buf = s.buf;
            assertNotNull(buf);
            assertTrue(buf.length >= 100_000);

            CborSerializer.release(s, false);

            assertNull(s.buf);
            assertSame(buf, pool.acquire(buf.length));
        }

        @Test
        void streamingSerializerNotPooled() {
            var s = new CborSerializer(OutputStream.nullOutputStream(), OutputBuffers.shared());
            CborSerializer.release(s, false);
            // Should not throw, and the streaming serializer should not be returned from acquire
            var s2 = CborSerializer.acquire(OutputBuffers.shared());
            assertNotSame(s, s2);
            CborSerializer.release(s2, false);
        }
    }

    @Nested
    class Utf8EncodingTest {
        @ParameterizedTest
        @ValueSource(strings = {
                "hello",
                "ASCII only 12345!@#",
                "",
                "a"
        })
        void asciiStrings(String input) {
            var result = serializeString(input);
            var de = CODEC.newDeserializer(result, SETTINGS);
            assertEquals(input, de.readString(PreludeSchemas.STRING));
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "é", // e-acute (2-byte UTF-8)
                "üö", // u-umlaut, o-umlaut
                "世界", // Chinese: "world"
                "café", // mixed ASCII + 2-byte
                "😀", // emoji (surrogate pair, 4-byte UTF-8)
                "a😀z", // ASCII + emoji + ASCII
        })
        void nonAsciiStrings(String input) {
            var result = serializeString(input);
            var de = CODEC.newDeserializer(result, SETTINGS);
            assertEquals(input, de.readString(PreludeSchemas.STRING));
        }

        @Test
        void unpairedHighSurrogate() {
            String broken = "a\uD800b";
            var result = serializeString(broken);
            var de = CODEC.newDeserializer(result, SETTINGS);
            String decoded = de.readString(PreludeSchemas.STRING);
            assertEquals("a�b", decoded);
        }

        @Test
        void unpairedLowSurrogate() {
            String broken = "a\uDC00b";
            var result = serializeString(broken);
            var de = CODEC.newDeserializer(result, SETTINGS);
            String decoded = de.readString(PreludeSchemas.STRING);
            assertEquals("a�b", decoded);
        }

        private byte[] serializeString(String value) {
            var s = CborSerializer.acquire(OutputBuffers.shared());
            try {
                s.writeString(PreludeSchemas.STRING, value);
                return Arrays.copyOf(s.buf, s.pos);
            } finally {
                CborSerializer.release(s, false);
            }
        }
    }

    @Nested
    class CollectionDepthTest {
        @Test
        void deeplyNestedCollections() {
            int depth = 100;
            var s = CborSerializer.acquire(OutputBuffers.shared());
            try {
                for (int i = 0; i < depth; i++) {
                    s.writeList(PreludeSchemas.DOCUMENT, null, -1, ($, inner) -> {});
                }
            } finally {
                CborSerializer.release(s, false);
            }
        }

        @Test
        void collectionDepthExceeds64() {
            int depth = 70;
            var s = CborSerializer.acquire(OutputBuffers.shared());
            try {
                for (int i = 0; i < depth; i++) {
                    boolean indefinite = i % 2 == 0;
                    s.writeList(PreludeSchemas.DOCUMENT,
                            null,
                            indefinite ? -1 : 1,
                            ($, inner) -> {});
                }
            } finally {
                CborSerializer.release(s, false);
            }
        }
    }

    @Nested
    class MemberLookupTest {
        private static final ShapeId STRUCT_ID = ShapeId.from("smithy.test#TestStruct");
        private static final Schema STRUCT = Schema.structureBuilder(STRUCT_ID)
                .putMember("alpha", PreludeSchemas.STRING)
                .putMember("beta", PreludeSchemas.INTEGER)
                .putMember("gamma", PreludeSchemas.BOOLEAN)
                .build();

        @Test
        void lookupInDefinitionOrder() {
            var lookup = new CborMemberLookup(STRUCT.members());
            byte[] alpha = "alpha".getBytes(StandardCharsets.UTF_8);
            byte[] beta = "beta".getBytes(StandardCharsets.UTF_8);
            byte[] gamma = "gamma".getBytes(StandardCharsets.UTF_8);

            Schema found = lookup.lookup(alpha, 0, alpha.length, 0);
            assertEquals("alpha", found.memberName());

            found = lookup.lookup(beta, 0, beta.length, 1);
            assertEquals("beta", found.memberName());

            found = lookup.lookup(gamma, 0, gamma.length, 2);
            assertEquals("gamma", found.memberName());
        }

        @Test
        void lookupOutOfOrder() {
            var lookup = new CborMemberLookup(STRUCT.members());
            byte[] gamma = "gamma".getBytes(StandardCharsets.UTF_8);

            Schema found = lookup.lookup(gamma, 0, gamma.length, 0);
            assertEquals("gamma", found.memberName());
        }

        @Test
        void lookupDisabledSpeculative() {
            var lookup = new CborMemberLookup(STRUCT.members());
            byte[] beta = "beta".getBytes(StandardCharsets.UTF_8);

            Schema found = lookup.lookup(beta, 0, beta.length, -1);
            assertEquals("beta", found.memberName());
        }

        @Test
        void lookupUnknownMemberReturnsNull() {
            var lookup = new CborMemberLookup(STRUCT.members());
            byte[] unknown = "unknown".getBytes(StandardCharsets.UTF_8);

            Schema found = lookup.lookup(unknown, 0, unknown.length, 0);
            assertNull(found);
        }

        @Test
        void lookupWithOffset() {
            var lookup = new CborMemberLookup(STRUCT.members());
            byte[] padded = "XXalphaYY".getBytes(StandardCharsets.UTF_8);

            Schema found = lookup.lookup(padded, 2, 7, -1);
            assertEquals("alpha", found.memberName());
        }

        @Test
        void emptyMemberList() {
            var lookup = new CborMemberLookup(List.of());
            byte[] any = "any".getBytes(StandardCharsets.UTF_8);

            Schema found = lookup.lookup(any, 0, any.length, -1);
            assertNull(found);
        }
    }

    @Nested
    class SchemaExtensionsTest {
        private static final ShapeId STRUCT_ID = ShapeId.from("smithy.test#ExtStruct");
        private static final Schema STRUCT = Schema.structureBuilder(STRUCT_ID)
                .putMember("foo", PreludeSchemas.STRING)
                .putMember("bar", PreludeSchemas.INTEGER)
                .build();

        @Test
        void memberExtensionHasEncodedNameBytes() {
            var provider = new CborSchemaExtensions();
            var ext = provider.provide(STRUCT.member("foo"));

            assertNotNull(ext);
            assertNotNull(ext.memberNameBytes());
            assertNull(ext.memberLookup());
            assertNull(ext.fieldNameTable());

            byte[] expected = CborSerializer.encodeMemberName("foo");
            assertArrayEquals(expected, ext.memberNameBytes());
        }

        @Test
        void structExtensionHasLookupAndFieldNameTable() {
            var provider = new CborSchemaExtensions();
            var ext = provider.provide(STRUCT);

            assertNotNull(ext);
            assertNull(ext.memberNameBytes());
            assertNotNull(ext.memberLookup());
            assertNotNull(ext.fieldNameTable());

            assertEquals(2, ext.fieldNameTable().length);
            assertNotNull(ext.fieldNameTable()[0]);
            assertNotNull(ext.fieldNameTable()[1]);
        }

        @Test
        void nonStructNonMemberReturnsNull() {
            var provider = new CborSchemaExtensions();
            var ext = provider.provide(PreludeSchemas.STRING);
            assertNull(ext);
        }

        @Test
        void emptyStructReturnsEmptyExtension() {
            Schema emptyStruct = Schema.structureBuilder(ShapeId.from("smithy.test#Empty")).build();
            var provider = new CborSchemaExtensions();
            var ext = provider.provide(emptyStruct);

            assertNotNull(ext);
            assertNull(ext.memberNameBytes());
            assertNull(ext.memberLookup());
            assertNull(ext.fieldNameTable());
        }
    }

    @Nested
    class EncodeMemberNameTest {
        @Test
        void shortName() {
            byte[] result = CborSerializer.encodeMemberName("id");
            // CBOR text string header for length 2: 0x62, then 'i', 'd'
            assertEquals(3, result.length);
            assertEquals(0x62, result[0] & 0xFF);
            assertEquals('i', result[1]);
            assertEquals('d', result[2]);
        }

        @Test
        void longerName() {
            String name = "a".repeat(200);
            byte[] result = CborSerializer.encodeMemberName(name);
            // Length 200 needs 1-byte arg: header = 0x78 (text string, 1-byte length), 0xC8 (200)
            assertEquals(202, result.length);
            assertEquals(0x78, result[0] & 0xFF);
            assertEquals(200, result[1] & 0xFF);
        }
    }

    @Nested
    class StructRoundTripTest {
        @Test
        void serializeDeserializeInOrder() {
            var bird = new CborTestData.BirdBuilder()
                    .name("falcon")
                    .flightRange(BigInteger.valueOf(42))
                    .build();

            var ser = roundTrip(bird);
            var de = new CborTestData.BirdBuilder()
                    .deserialize(CODEC.newDeserializer(ser, SETTINGS))
                    .build();

            assertEquals("falcon", de.name);
            assertEquals(BigInteger.valueOf(42), de.flightRange);
        }

        @Test
        void serializeDeserializeAllFields() {
            var bird = new CborTestData.BirdBuilder()
                    .name("hawk")
                    .bytes(ByteBuffer.wrap(new byte[] {1, 2, 3}))
                    .lastSquawkAt(Instant.ofEpochSecond(1000))
                    .flightRange(BigInteger.TEN)
                    .wingspan(new BigDecimal("3.14"))
                    .build();

            var ser = roundTrip(bird);
            var de = new CborTestData.BirdBuilder()
                    .deserialize(CODEC.newDeserializer(ser, SETTINGS))
                    .build();

            assertEquals("hawk", de.name);
            assertEquals(Instant.ofEpochSecond(1000), de.lastSquawkAt);
            assertEquals(BigInteger.TEN, de.flightRange);
            assertEquals(new BigDecimal("3.14"), de.wingspan);
        }

        // Regression: the original readTimestamp passed the tagged token (EPOCH_IPOS=16) to readLong,
        // which rejected any token > NEG_INT(1), so integer epoch timestamps always threw.
        @Test
        void timestampIntegerEpoch() {
            // tag(1) + uint8(100) - simplest valid integer epoch
            byte[] payload = new byte[] {(byte) 0xC1, 0x18, 0x64};
            ShapeDeserializer de = CODEC.newDeserializer(payload, SETTINGS);
            assertEquals(Instant.ofEpochSecond(100), de.readTimestamp(PreludeSchemas.TIMESTAMP));
        }

        @Test
        void timestampNegativeIntegerEpoch() {
            // tag(1) + negint8(99) = -1 - 99 = -100 seconds
            byte[] payload = new byte[] {(byte) 0xC1, 0x38, 0x63};
            ShapeDeserializer de = CODEC.newDeserializer(payload, SETTINGS);
            assertEquals(Instant.ofEpochSecond(-100), de.readTimestamp(PreludeSchemas.TIMESTAMP));
        }

        @Test
        void timestampWholeSeconds() {
            Instant wholeSecond = Instant.ofEpochSecond(1700000000);
            var bird = new CborTestData.BirdBuilder()
                    .lastSquawkAt(wholeSecond)
                    .build();

            var ser = roundTrip(bird);
            var de = new CborTestData.BirdBuilder()
                    .deserialize(CODEC.newDeserializer(ser, SETTINGS))
                    .build();

            assertEquals(wholeSecond, de.lastSquawkAt);
        }

        @Test
        void timestampWithMillis() {
            Instant withMillis = Instant.ofEpochMilli(1700000000123L);
            var bird = new CborTestData.BirdBuilder()
                    .lastSquawkAt(withMillis)
                    .build();

            var ser = roundTrip(bird);
            var de = new CborTestData.BirdBuilder()
                    .deserialize(CODEC.newDeserializer(ser, SETTINGS))
                    .build();

            assertEquals(withMillis, de.lastSquawkAt);
        }

        // Regression: close() required the FINISHED token, which reads never reach, so it threw after
        // every successful read.
        @ParameterizedTest
        @ValueSource(strings = {
                "", // empty payload
                "a0", // {}
                "bfff", // {} with indefinite length
                "a1646e616d656161", // {"name": "a"}
                "80", // []
                "820102", // [1, 2]
                "9f0102ff", // [1, 2] with indefinite length
                "01", // 1
                "1864", // 100
                "6161", // "a"
                "7f61616162ff", // "ab" with indefinite length
                "f5", // true
                "c101", // epoch timestamp
                "c2410a", // bignum
                "c48221196ab3", // decimal
                "a261618201a06162c48221196ab3" // nested containers ending with a decimal
        })
        void closeSucceedsAfterReadingTheRootValue(String hex) {
            ShapeDeserializer de = CODEC.newDeserializer(HexFormat.of().parseHex(hex), SETTINGS);
            if (!hex.isEmpty()) {
                de.readDocument();
            }

            de.close();
            // close() doesn't move the parser, so a second call gives the same answer.
            de.close();
        }

        @Test
        void closeSucceedsAfterReadingAStruct() {
            var bird = new CborTestData.BirdBuilder().name("falcon").flightRange(BigInteger.TEN).build();
            var builder = new CborTestData.BirdBuilder();

            try (ShapeDeserializer de = CODEC.newDeserializer(roundTrip(bird), SETTINGS)) {
                builder.deserialize(de);
            }

            assertEquals("falcon", builder.build().name);
        }

        @Test
        void closeUsesTheBoundsOfTheByteBuffer() {
            // {"name": "a"} in the middle of a larger array. The bytes around it aren't trailing content.
            byte[] backing = HexFormat.of().parseHex("ffffa1646e616d6561610000");
            ShapeDeserializer de = CODEC.newDeserializer(ByteBuffer.wrap(backing, 2, 8), SETTINGS);
            new CborTestData.BirdBuilder().deserialize(de);

            de.close();
        }

        @Test
        void deserializeShapeAcceptsACompletePayload() {
            var codec = Rpcv2CborCodec.builder().build();
            byte[] payload = HexFormat.of().parseHex("a1646e616d656161");

            assertEquals("a", codec.deserializeShape(payload, new CborTestData.BirdBuilder()).name);
            assertEquals("a", codec.deserializeShape(ByteBuffer.wrap(payload), new CborTestData.BirdBuilder()).name);
        }
    }

    // Regression: readDouble rejected any non-FLOAT token, so a whole-valued double/float written as a
    // CBOR integer (e.g. 1.0 -> major-type-0 int 1) threw instead of coercing. Other encoders commonly
    // emit whole doubles as integers; the fix coerces an integer token to the floating-point value.
    @Nested
    class IntegerEncodedFloatingPointTest {
        // CBOR major type 0 (unsigned int) value 1 -> 0x01.
        private static final byte[] POS_INT_ONE = new byte[] {0x01};
        // CBOR major type 0 value 0 -> 0x00.
        private static final byte[] POS_INT_ZERO = new byte[] {0x00};
        // CBOR major type 1 (negative int) value -1 -> 0x20.
        private static final byte[] NEG_INT_ONE = new byte[] {0x20};
        // CBOR uint8 value 42 -> 0x18 0x2A.
        private static final byte[] POS_INT_FORTY_TWO = new byte[] {0x18, 0x2A};
        // CBOR uint64 Long.MAX_VALUE -> 0x1B 7FFFFFFFFFFFFFFF (largest value that still fits a long).
        private static final byte[] POS_INT_LONG_MAX =
                new byte[] {0x1B, 0x7F, -1, -1, -1, -1, -1, -1, -1};
        // CBOR uint64 2^64-1 -> 0x1B FFFFFFFFFFFFFFFF (overflows long: reads back as -1).
        private static final byte[] POS_INT_OVERFLOW =
                new byte[] {0x1B, -1, -1, -1, -1, -1, -1, -1, -1};
        // CBOR negint64 -2^64 -> 0x3B FFFFFFFFFFFFFFFF (overflows long: -val-1 reads back positive).
        private static final byte[] NEG_INT_OVERFLOW =
                new byte[] {0x3B, -1, -1, -1, -1, -1, -1, -1, -1};

        @Test
        void doubleFromPositiveInteger() {
            ShapeDeserializer de = CODEC.newDeserializer(POS_INT_ONE, SETTINGS);
            assertEquals(1.0d, de.readDouble(PreludeSchemas.DOUBLE));
        }

        @Test
        void doubleFromZeroInteger() {
            ShapeDeserializer de = CODEC.newDeserializer(POS_INT_ZERO, SETTINGS);
            assertEquals(0.0d, de.readDouble(PreludeSchemas.DOUBLE));
        }

        @Test
        void doubleFromNegativeInteger() {
            ShapeDeserializer de = CODEC.newDeserializer(NEG_INT_ONE, SETTINGS);
            assertEquals(-1.0d, de.readDouble(PreludeSchemas.DOUBLE));
        }

        @Test
        void doubleFromMultiByteInteger() {
            ShapeDeserializer de = CODEC.newDeserializer(POS_INT_FORTY_TWO, SETTINGS);
            assertEquals(42.0d, de.readDouble(PreludeSchemas.DOUBLE));
        }

        @Test
        void floatFromInteger() {
            ShapeDeserializer de = CODEC.newDeserializer(POS_INT_FORTY_TWO, SETTINGS);
            assertEquals(42.0f, de.readFloat(PreludeSchemas.FLOAT));
        }

        @Test
        void doubleFromLongMaxInteger() {
            ShapeDeserializer de = CODEC.newDeserializer(POS_INT_LONG_MAX, SETTINGS);
            assertEquals((double) Long.MAX_VALUE, de.readDouble(PreludeSchemas.DOUBLE));
        }

        // A 64-bit magnitude that overflows long must throw rather than silently saturate: coercion is
        // only valid for values that round-trip through long.
        @Test
        void doubleFromOverflowingPositiveIntegerThrows() {
            ShapeDeserializer de = CODEC.newDeserializer(POS_INT_OVERFLOW, SETTINGS);
            assertThrows(SerializationException.class, () -> de.readDouble(PreludeSchemas.DOUBLE));
        }

        @Test
        void doubleFromOverflowingNegativeIntegerThrows() {
            ShapeDeserializer de = CODEC.newDeserializer(NEG_INT_OVERFLOW, SETTINGS);
            assertThrows(SerializationException.class, () -> de.readDouble(PreludeSchemas.DOUBLE));
        }

        // A genuinely non-numeric token (here a text string) must still be rejected — the coercion is
        // limited to the integer-token set, it does not make readDouble accept anything.
        @Test
        void doubleFromStringStillThrows() {
            byte[] textHi = new byte[] {0x62, 'h', 'i'}; // CBOR text string "hi"
            ShapeDeserializer de = CODEC.newDeserializer(textHi, SETTINGS);
            assertThrows(SerializationException.class, () -> de.readDouble(PreludeSchemas.DOUBLE));
        }
    }

    @Nested
    class BigIntegerEdgeCaseTest {
        @ParameterizedTest
        @ValueSource(strings = {
                "9223372036854775808", // Long.MAX_VALUE + 1 (exactly 64 bits positive)
                "-9223372036854775809", // Long.MIN_VALUE - 1 (exactly 64 bits negative)
                "18446744073709551615", // max unsigned 64-bit
        })
        void bigInteger64BitBoundary(String value) {
            BigInteger bi = new BigInteger(value);
            var bird = new CborTestData.BirdBuilder().flightRange(bi).build();
            var ser = roundTrip(bird);
            var de = new CborTestData.BirdBuilder()
                    .deserialize(CODEC.newDeserializer(ser, SETTINGS))
                    .build();
            assertEquals(bi, de.flightRange);
        }
    }

    @Nested
    class MalformedCborTest {

        @Test
        void bigDecimalLongExponent() {
            byte[][] payloads = new byte[][] {
                    new byte[] {-60, -126, 27, 0, 0, 0, 7, -1, -1, -1, -1, 1},
                    new byte[] {-60, -126, 59, 0, 0, 0, 7, -1, -1, -1, -1, 1},
                    new byte[] {-60, -126, 58, 127, -1, -1, -1, 1}, // 1^-2147483648
                    new byte[] {-60, -126, 58, -128, 0, 0, 0, 1} // 1^-2147483649
            };
            for (byte[] payload : payloads) {
                ShapeDeserializer de = CODEC.newDeserializer(payload, SETTINGS);
                assertThrows(BadCborException.class, () -> de.readBigDecimal(PreludeSchemas.BIG_DECIMAL));
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void bigIntegerWithExcessiveLength(boolean negative) {
            byte[] payload = new byte[] {
                    (byte) (negative ? 0xC3 : 0xC2),
                    (byte) 0x5A,
                    (byte) 0x7F,
                    (byte) 0xFF,
                    (byte) 0xFF,
                    (byte) 0xFF,
                    (byte) 0x01,
                    (byte) 0x02
            };
            ShapeDeserializer de = CODEC.newDeserializer(payload, SETTINGS);
            assertThrows(BadCborException.class, () -> de.readBigInteger(PreludeSchemas.BIG_INTEGER));
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void bigIntegerWithIndefiniteLengthExcessiveChunk(boolean negative) {
            byte[] payload = new byte[] {
                    (byte) (negative ? 0xC3 : 0xC2),
                    (byte) 0x5F,
                    (byte) 0x5A,
                    (byte) 0x7F,
                    (byte) 0xFF,
                    (byte) 0xFF,
                    (byte) 0xFF,
                    (byte) 0x01,
                    (byte) 0x02
            };
            // TODO Fix this so that we don't throw AIOBE
            assertThrows(ArrayIndexOutOfBoundsException.class, () -> CODEC.newDeserializer(payload, SETTINGS));
        }

        @Test
        void bigIntegerWithIndefiniteLengthExcessiveTotalSize() {
            byte[] payload = new byte[] {
                    (byte) 0xC2,
                    (byte) 0x5F,
                    (byte) 0x5A,
                    (byte) 0x1D,
                    (byte) 0xCD,
                    (byte) 0x65,
                    (byte) 0x00,
                    (byte) 0x01,
                    (byte) 0x02,
                    (byte) 0x5A,
                    (byte) 0x1D,
                    (byte) 0xCD,
                    (byte) 0x65,
                    (byte) 0x00,
                    (byte) 0x03,
                    (byte) 0x04
            };
            assertThrows(BadCborException.class, () -> CODEC.newDeserializer(payload, SETTINGS));
        }

        @Test
        void incompleteImmediate() {
            byte[] cbor = write(os -> {
                writeList(os, Integer.MAX_VALUE, list -> list.writeString(null, "stop"));
            });
            BadCborException e = assertThrows(BadCborException.class, () -> {
                ShapeDeserializer de = CODEC.newDeserializer(cbor, SETTINGS);
                de.readDocument();
            });
            assertTrue(e.getMessage().contains("incomplete array"), e.getMessage());
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void incompleteCollection(boolean map) {
            byte[] cbor = write(os -> {
                if (map) {
                    writeMap(os, 2, c -> {
                        c.entry("hi", value -> value.writeString(null, "hi"));
                    });
                } else {
                    writeList(os, 2, c -> {
                        c.writeString(null, "hi");
                    });
                }
            });
            BadCborException e = assertThrows(BadCborException.class, () -> {
                ShapeDeserializer de = CODEC.newDeserializer(cbor, SETTINGS);
                de.readDocument();
            });
            assertTrue(e.getMessage().contains("incomplete " + (map ? "map" : "array")), e.getMessage());
        }

        @Test
        void timestampOutOfRange() {
            // tag(1) + uint64(Long.MAX_VALUE) - epoch seconds far exceeding Instant.MAX
            byte[] payload = new byte[] {
                    (byte) 0xC1, // tag 1 (epoch timestamp)
                    (byte) 0x1B, // 8-byte positive integer follows
                    (byte) 0x7F,
                    (byte) 0xFF,
                    (byte) 0xFF,
                    (byte) 0xFF,
                    (byte) 0xFF,
                    (byte) 0xFF,
                    (byte) 0xFF,
                    (byte) 0xFF
            };
            ShapeDeserializer de = CODEC.newDeserializer(payload, SETTINGS);
            assertThrows(SerializationException.class, () -> de.readTimestamp(PreludeSchemas.TIMESTAMP));
        }

        @Test
        void missingMapValue() {
            byte[] cbor = write(os -> {
                writeMap(os, 1, m -> {
                    m.entry("hi", v -> {
                        throw new StopWritingException();
                    });
                });
            });
            BadCborException e = assertThrows(BadCborException.class, () -> {
                ShapeDeserializer de = CODEC.newDeserializer(cbor, SETTINGS);
                de.readDocument();
            });
            assertTrue(e.getMessage().contains("incomplete map"), e.getMessage());
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "a0a0", // {} {}
                "a000", // {} 0
                "a0ff", // {} then a stray break
                "a01c", // {} then a reserved byte
                "bfffff", // indefinite {} then a stray break
                "8080", // [] []
                "82010203", // [1, 2] 3
                "0101", // 1 1
                "616100", // "a" 0
                "c10100", // epoch timestamp then 0
                "c48221196ab300" // decimal then 0
        })
        void closeRejectsContentAfterTheRootValue(String hex) {
            ShapeDeserializer de = CODEC.newDeserializer(HexFormat.of().parseHex(hex), SETTINGS);
            de.readDocument();

            assertThrows(SerializationException.class, de::close);
            // close() doesn't move the parser, so a second call gives the same answer.
            assertThrows(SerializationException.class, de::close);
        }

        @ParameterizedTest
        @ValueSource(strings = {"a0", "8101"})
        void closeRejectsARootContainerThatWasNotRead(String hex) {
            ShapeDeserializer de = CODEC.newDeserializer(HexFormat.of().parseHex(hex), SETTINGS);

            assertThrows(SerializationException.class, de::close);
        }

        @ParameterizedTest
        @ValueSource(strings = {"a0a0", "a000", "a0ff", "a01c", "a1646e616d65616100"})
        void deserializeShapeRejectsContentAfterTheRootValue(String hex) {
            var codec = Rpcv2CborCodec.builder().build();
            byte[] payload = HexFormat.of().parseHex(hex);

            assertThrows(SerializationException.class,
                    () -> codec.deserializeShape(payload, new CborTestData.BirdBuilder()));
            assertThrows(SerializationException.class,
                    () -> codec.deserializeShape(ByteBuffer.wrap(payload), new CborTestData.BirdBuilder()));
        }
    }

    private static final class StopWritingException extends RuntimeException {
        @Override
        public Throwable fillInStackTrace() {
            return this;
        }
    }

    private static byte[] write(Consumer<CborSerializer> consumer) {
        try (
                var stream = new ByteBufferOutputStream();
                var ser = new CborSerializer(stream, OutputBuffers.shared())) {
            try {
                consumer.accept(ser);
            } catch (StopWritingException ignored) {}
            ser.flush();
            return ByteBufferUtils.getBytes(stream.toByteBuffer());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static void writeList(ShapeSerializer s, int len, Consumer<ShapeSerializer> listHandler) {
        s.writeList(null, null, len, ($, l) -> listHandler.accept(l));
    }

    private static void writeMap(ShapeSerializer s, int len, Consumer<WriteEntry> mapHandler) {
        s.writeMap(null, null, len, ($, l) -> mapHandler.accept(new WriteEntry(l)));
    }

    private static final class WriteEntry {
        private final MapSerializer m;

        private WriteEntry(MapSerializer m) {
            this.m = m;
        }

        void entry(String key, Consumer<ShapeSerializer> val) {
            m.writeEntry(null, key, null, ($, s) -> val.accept(s));
        }
    }

    @Nested
    @Timeout(10)
    class BigNumberLimitsTest {

        private static byte[] magnitude(BigInteger value) {
            byte[] bytes = value.toByteArray();
            return bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes;
        }

        private static byte[] ones(int count) {
            byte[] bytes = new byte[count];
            Arrays.fill(bytes, (byte) 0xFF);
            return bytes;
        }

        private static byte[] leadingZeros(int count, byte[] magnitude) {
            byte[] padded = new byte[count + magnitude.length];
            System.arraycopy(magnitude, 0, padded, count, magnitude.length);
            return padded;
        }

        private static void writeByteStringHeader(ByteArrayOutputStream out, int length) {
            if (length < 24) {
                out.write(0x40 | length);
            } else if (length < 256) {
                out.write(0x58);
                out.write(length);
            } else {
                out.write(0x59);
                out.write(length >>> 8);
                out.write(length & 0xFF);
            }
        }

        // CBOR tag 2 encodes a positive bignum. Tag 3 encodes -1 - magnitude.
        private static byte[] bignum(int tag, byte[] magnitude) {
            var out = new ByteArrayOutputStream();
            out.write(0xC0 | tag);
            writeByteStringHeader(out, magnitude.length);
            out.writeBytes(magnitude);
            return out.toByteArray();
        }

        private static byte[] indefiniteBignum(byte[] magnitude) {
            return indefiniteBignum(magnitude, 2);
        }

        private static byte[] indefiniteBignum(byte[] magnitude, int tag) {
            var out = new ByteArrayOutputStream();
            out.write(0xC0 | tag);
            out.write(0x5F);
            int first = magnitude.length / 2;
            writeByteStringHeader(out, first);
            out.write(magnitude, 0, first);
            writeByteStringHeader(out, magnitude.length - first);
            out.write(magnitude, first, magnitude.length - first);
            out.write(0xFF);
            return out.toByteArray();
        }

        // CBOR tag 4 requires [exponent, mantissa].
        private static byte[] decimalFraction(byte[] exponent, byte[] mantissa) {
            var out = new ByteArrayOutputStream();
            out.write(0xC4);
            out.write(0x82);
            out.writeBytes(exponent);
            out.writeBytes(mantissa);
            return out.toByteArray();
        }

        private static BigInteger read(byte[] payload) {
            return CODEC.newDeserializer(payload, SETTINGS).readBigInteger(PreludeSchemas.BIG_INTEGER);
        }

        @Test
        void readsEveryMaxDigitValue() {
            var largest = BigInteger.TEN.pow(BigNumbers.MAX_DIGITS).subtract(BigInteger.ONE);
            byte[] bytes = magnitude(largest);
            assertEquals(BigNumbers.MAX_BIG_INTEGER_BYTES, bytes.length);
            assertEquals(largest, read(bignum(2, bytes)));
            assertEquals(largest, read(indefiniteBignum(bytes)));
            assertEquals(largest.negate(), read(bignum(3, magnitude(largest.subtract(BigInteger.ONE)))));
        }

        @Test
        void rejectsOneDigitOverTheBoundWithinTheByteBound() {
            byte[] bytes = magnitude(BigInteger.TEN.pow(BigNumbers.MAX_DIGITS));
            assertEquals(BigNumbers.MAX_BIG_INTEGER_BYTES, bytes.length);
            assertThrows(SerializationException.class, () -> read(bignum(2, bytes)));
            assertThrows(SerializationException.class, () -> read(indefiniteBignum(bytes)));
            byte[] largest = magnitude(BigInteger.TEN.pow(BigNumbers.MAX_DIGITS).subtract(BigInteger.ONE));
            assertThrows(SerializationException.class, () -> read(bignum(3, largest)));
            assertThrows(SerializationException.class, () -> read(bignum(2, ones(BigNumbers.MAX_BIG_INTEGER_BYTES))));
        }

        @ParameterizedTest
        @ValueSource(ints = {BigNumbers.MAX_BIG_INTEGER_BYTES + 1, 4096, 60_000})
        void rejectsBignumOverTheByteBound(int length) {
            byte[] bytes = ones(length);
            assertThrows(SerializationException.class, () -> read(bignum(2, bytes)));
            assertThrows(SerializationException.class, () -> read(bignum(3, bytes)));
            assertThrows(SerializationException.class, () -> read(indefiniteBignum(bytes)));
            byte[] fraction = decimalFraction(new byte[] {0x00}, bignum(2, bytes));
            assertThrows(SerializationException.class,
                    () -> CODEC.newDeserializer(fraction, SETTINGS).readBigDecimal(PreludeSchemas.BIG_DECIMAL));
            assertThrows(SerializationException.class,
                    () -> CODEC.newDeserializer(fraction, SETTINGS).readDocument());
        }

        @ParameterizedTest
        @ValueSource(ints = {1, BigNumbers.MAX_BIG_INTEGER_BYTES, 4096})
        void leadingZeroBytesDoNotCountTowardTheByteBound(int zeros) {
            var largest = BigInteger.TEN.pow(BigNumbers.MAX_DIGITS).subtract(BigInteger.ONE);
            byte[] padded = leadingZeros(zeros, magnitude(largest));
            assertEquals(largest, read(bignum(2, padded)));
            assertEquals(largest, read(indefiniteBignum(padded)));
            byte[] paddedNegative = leadingZeros(zeros, magnitude(largest.subtract(BigInteger.ONE)));
            assertEquals(largest.negate(), read(bignum(3, paddedNegative)));
            int width = BigNumbers.MAX_BIG_INTEGER_BYTES - 1;
            byte[] highBit = leadingZeros(zeros, ones(width));
            var expected = BigInteger.ONE.shiftLeft(width * 8).subtract(BigInteger.ONE);
            assertEquals(expected, read(bignum(2, highBit)));
            assertEquals(expected.negate().subtract(BigInteger.ONE), read(bignum(3, highBit)));
            assertEquals(expected, read(indefiniteBignum(highBit)));
        }

        @ParameterizedTest
        @ValueSource(ints = {0, 1, BigNumbers.MAX_BIG_INTEGER_BYTES + 1})
        void zeroMagnitudeOfAnyLengthIsZero(int length) {
            byte[] zeros = new byte[length];
            assertEquals(BigInteger.ZERO, read(bignum(2, zeros)));
            assertEquals(BigInteger.ONE.negate(), read(bignum(3, zeros)));
            assertEquals(BigInteger.ZERO, read(indefiniteBignum(zeros)));
            assertEquals(BigInteger.ONE.negate(), read(indefiniteBignum(zeros, 3)));
        }

        @Test
        void leadingZeroBytesDoNotBypassTheBounds() {
            byte[] oneDigitOver = leadingZeros(8, magnitude(BigInteger.TEN.pow(BigNumbers.MAX_DIGITS)));
            assertThrows(SerializationException.class, () -> read(bignum(2, oneDigitOver)));
            assertThrows(SerializationException.class, () -> read(indefiniteBignum(oneDigitOver)));
            byte[] oneByteOver = leadingZeros(8, ones(BigNumbers.MAX_BIG_INTEGER_BYTES + 1));
            assertThrows(SerializationException.class, () -> read(bignum(2, oneByteOver)));
            assertThrows(SerializationException.class, () -> read(bignum(3, oneByteOver)));
            assertThrows(SerializationException.class, () -> read(indefiniteBignum(oneByteOver)));
        }

        @Test
        void largestTextualValueRoundTripsThroughCbor() {
            var largest = BigInteger.TEN.pow(BigNumbers.MAX_DIGITS).subtract(BigInteger.ONE);
            var output = new ByteArrayOutputStream();
            try (var serializer = CODEC.newSerializer(output, SETTINGS)) {
                serializer.writeBigInteger(PreludeSchemas.BIG_INTEGER, largest);
            }
            assertEquals(largest, read(output.toByteArray()));
        }

        @Test
        void extremeExponentsRoundTripWithoutExpansion() {
            for (var value : List.of(
                    new BigDecimal("1812031E+900000000"),
                    new BigDecimal(BigInteger.valueOf(7), Integer.MIN_VALUE + 1),
                    new BigDecimal(BigInteger.valueOf(7), Integer.MAX_VALUE))) {
                var output = new ByteArrayOutputStream();
                try (var serializer = CODEC.newSerializer(output, SETTINGS)) {
                    serializer.writeBigDecimal(PreludeSchemas.BIG_DECIMAL, value);
                }
                byte[] encoded = output.toByteArray();
                assertEquals(value,
                        CODEC.newDeserializer(encoded, SETTINGS).readBigDecimal(PreludeSchemas.BIG_DECIMAL));
                assertEquals(value, CODEC.newDeserializer(encoded, SETTINGS).readDocument().asBigDecimal());
            }
        }

        @Test
        void minimumScaleIsWrittenWithTheRightSign() {
            var value = new BigDecimal(BigInteger.valueOf(7), Integer.MIN_VALUE);
            var output = new ByteArrayOutputStream();
            try (var serializer = CODEC.newSerializer(output, SETTINGS)) {
                serializer.writeBigDecimal(PreludeSchemas.BIG_DECIMAL, value);
            }
            byte[] encoded = output.toByteArray();
            assertEquals((byte) 0xC4, encoded[0]);
            assertEquals((byte) 0x82, encoded[1]);
            assertEquals((byte) 0x1A, encoded[2]);
            assertEquals(1L << 31, ByteBuffer.wrap(encoded, 3, 4).getInt() & 0xFFFFFFFFL);
            assertThrows(SerializationException.class,
                    () -> CODEC.newDeserializer(encoded, SETTINGS).readBigDecimal(PreludeSchemas.BIG_DECIMAL));
        }
    }
}
