/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.json;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.smithy.java.core.schema.PreludeSchemas;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.core.serde.ShapeDeserializer;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.traits.DiscriminatedTrait;
import software.amazon.smithy.model.traits.JsonNameTrait;

/**
 * Edge cases of {@code @discriminated} unions on both JSON backends: member types other than strings, codec
 * settings, a member whose serialized name collides with the discriminator, malformed input, and writer misuse.
 *
 * <p>Values are read into and written from plain maps by a schema-driven reader and writer.
 */
public class DiscriminatedUnionEdgeCaseTest extends ProviderTestBase {

    private static final String NS = "smithy.example#";

    // Record := structure { s, b: Byte, i: Integer, d: BigDecimal, t: Timestamp, blob: Blob, flag: Boolean,
    //                       list: list<String>, map: map<String, Integer>, choice: Choice }
    // Choice := union { a: String, n: Integer }  (a standard union)
    // Event := @discriminated("type") union { record: Record, other: Other }
    // Other := structure { v: String }
    private static final Schema EVENT;

    // Renamed := @discriminated("type") union { renamed: Named @jsonName("R") }
    // Named := structure { name: String @jsonName("Name"), count: Integer @jsonName("Count") }
    private static final Schema RENAMED;

    // Holder := structure { event: Event }
    private static final Schema HOLDER;

    static {
        var list = Schema.listBuilder(ShapeId.from(NS + "StringList"));
        list.putMember("member", PreludeSchemas.STRING);
        var map = Schema.mapBuilder(ShapeId.from(NS + "IntMap"));
        map.putMember("key", PreludeSchemas.STRING);
        map.putMember("value", PreludeSchemas.INTEGER);
        var choice = Schema.unionBuilder(ShapeId.from(NS + "Choice"));
        choice.putMember("a", PreludeSchemas.STRING);
        choice.putMember("n", PreludeSchemas.INTEGER);

        var record = Schema.structureBuilder(ShapeId.from(NS + "Record"));
        record.putMember("s", PreludeSchemas.STRING);
        record.putMember("b", PreludeSchemas.BYTE);
        record.putMember("i", PreludeSchemas.INTEGER);
        record.putMember("d", PreludeSchemas.BIG_DECIMAL);
        record.putMember("t", PreludeSchemas.TIMESTAMP);
        record.putMember("blob", PreludeSchemas.BLOB);
        record.putMember("flag", PreludeSchemas.BOOLEAN);
        record.putMember("list", list);
        record.putMember("map", map);
        record.putMember("choice", choice);
        var other = Schema.structureBuilder(ShapeId.from(NS + "Other"));
        other.putMember("v", PreludeSchemas.STRING);
        var event = Schema.unionBuilder(ShapeId.from(NS + "Event"), new DiscriminatedTrait("type"));
        event.putMember("record", record);
        event.putMember("other", other);
        EVENT = event.build();

        var holder = Schema.structureBuilder(ShapeId.from(NS + "Holder"));
        holder.putMember("event", EVENT);
        HOLDER = holder.build();

        var named = Schema.structureBuilder(ShapeId.from(NS + "Named"));
        named.putMember("name", PreludeSchemas.STRING, new JsonNameTrait("Name"));
        named.putMember("count", PreludeSchemas.INTEGER, new JsonNameTrait("Count"));
        var renamed = Schema.unionBuilder(ShapeId.from(NS + "Renamed"), new DiscriminatedTrait("type"));
        renamed.putMember("renamed", named, new JsonNameTrait("R"));
        RENAMED = renamed.build();

    }

    // ----- Member types other than strings, in front of and behind the discriminator -----

    private static final List<String> RECORD_FIELDS = List.of(
            "\"s\":\"text\"",
            "\"b\":-7",
            "\"i\":123456",
            "\"d\":1.5",
            "\"t\":1700000000.5",
            "\"blob\":\"aGVsbG8=\"",
            "\"flag\":true",
            "\"list\":[\"x\",\"y\"]",
            "\"map\":{\"one\":1,\"two\":2}",
            "\"choice\":{\"n\":9}");

    private static Map<String, Object> expectedRecord() {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("s", "text");
        record.put("b", (byte) -7);
        record.put("i", 123456);
        record.put("d", new BigDecimal("1.5"));
        record.put("t", Instant.ofEpochSecond(1700000000L, 500_000_000L));
        record.put("blob", ByteBuffer.wrap("hello".getBytes(StandardCharsets.UTF_8)));
        record.put("flag", true);
        record.put("list", List.of("x", "y"));
        record.put("map", Map.of("one", 1, "two", 2));
        record.put("choice", Map.of("n", 9));
        return Map.of("record", record);
    }

    static List<Arguments> discriminatorPositions() {
        var arguments = new ArrayList<Arguments>();
        for (var provider : providerInstances()) {
            // First, after one field, in the middle, and last (ten fields in front of it).
            for (int position : new int[] {0, 1, 5, RECORD_FIELDS.size()}) {
                arguments.add(Arguments.of(provider, position));
            }
        }
        return arguments;
    }

    private static String recordJson(int discriminatorPosition) {
        var fields = new ArrayList<>(RECORD_FIELDS);
        fields.add(discriminatorPosition, "\"type\":\"record\"");
        return "{" + String.join(",", fields) + "}";
    }

    @ParameterizedTest
    @MethodSource("discriminatorPositions")
    public void everyMemberTypeDecodesTheSameWhereverTheDiscriminatorIs(JsonSerdeProvider provider, int position) {
        var json = recordJson(position);
        assertThat(json, read(provider, EVENT, json), equalTo(expectedRecord()));
    }

    @ParameterizedTest
    @MethodSource("discriminatorPositions")
    public void nestedDiscriminatedUnionDecodesTheSameWhereverTheDiscriminatorIs(
            JsonSerdeProvider provider,
            int position
    ) {
        var json = "{\"event\":" + recordJson(position) + "}";
        assertThat(json, read(provider, HOLDER, json), equalTo(Map.of("event", expectedRecord())));
    }

    // The fields in front of the discriminator are read with the same rules as the fields behind it.
    @ParameterizedTest
    @MethodSource("providers")
    public void fieldsInFrontOfTheDiscriminatorAreValidatedLikeTheOnesBehindIt(JsonSerdeProvider provider) {
        UnaryOperator<JsonCodec.Builder> forbid = builder -> builder.forbidUnknownUnionMembers(true);
        for (var field : List.of(
                "\"i\":2147483648",
                "\"i\":-2147483649",
                "\"b\":300",
                "\"d\":9007199254740993",
                "\"d\":1.00000000000000000000000001",
                "\"choice\":{\"future\":\"x\"}")) {
            var expected = outcome(provider, "{\"type\":\"record\"," + field + "}", forbid);
            for (var json : List.of(
                    "{" + field + ",\"type\":\"record\"}",
                    "{\"s\":\"a\"," + field + ",\"type\":\"record\"}",
                    "{\"s\":\"a\"," + field + ",\"flag\":true,\"type\":\"record\",\"i\":5}")) {
                var actual = outcome(provider, json, forbid);
                if (expected instanceof Map<?, ?> m && actual instanceof Map<?, ?> a) {
                    // Fields that differ between the inputs are not under test.
                    var inner = new LinkedHashMap<>((Map<?, ?>) a.get("record"));
                    inner.keySet().retainAll(((Map<?, ?>) m.get("record")).keySet());
                    assertThat(json, inner, equalTo(((Map<?, ?>) m.get("record"))));
                } else {
                    assertThat(json, actual.getClass(), equalTo(expected.getClass()));
                }
            }
        }
    }

    private static Object outcome(JsonSerdeProvider provider, String json, UnaryOperator<JsonCodec.Builder> configure) {
        try {
            return read(provider, EVENT, json, configure);
        } catch (RuntimeException e) {
            return e;
        }
    }

    // The fields in front of the discriminator are re-read from the input by byte offset. Input in other encodings is
    // converted to UTF-8 first, and must read the same.
    @ParameterizedTest
    @MethodSource("providers")
    public void inputWithAByteOrderMarkOrInUtf16ReadsTheSameWhereverTheDiscriminatorIs(JsonSerdeProvider provider) {
        var json = recordJson(RECORD_FIELDS.size());
        var bom = new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        var utf8 = json.getBytes(StandardCharsets.UTF_8);
        var withBom = new byte[bom.length + utf8.length];
        System.arraycopy(bom, 0, withBom, 0, bom.length);
        System.arraycopy(utf8, 0, withBom, bom.length, utf8.length);
        for (var bytes : List
                .of(withBom, json.getBytes(StandardCharsets.UTF_16LE), json.getBytes(StandardCharsets.UTF_16BE))) {
            try (var codec = codec(provider)) {
                var de = codec.createDeserializer(bytes);
                assertThat(readValue(de, EVENT), equalTo(expectedRecord()));
                de.close();
            } catch (SerializationException e) {
                // Only Jackson detects the encoding of its input, so only it must read every one of them.
                if (provider.getName().equals("jackson")) {
                    throw e;
                }
                assertThat(e.getMessage(), Matchers.not(containsString("Unexpected position")));
            }
        }
    }

    // Node := @discriminated("kind") union { wrap: Wrap, leaf: Leaf }
    // Wrap := structure { inner: Node, extra: String }
    // Leaf := structure { value: String }
    private static Schema nodeSchema() {
        var node = Schema.unionBuilder(ShapeId.from(NS + "Node"), new DiscriminatedTrait("kind"));
        var wrap = Schema.structureBuilder(ShapeId.from(NS + "Wrap"));
        wrap.putMember("inner", node);
        wrap.putMember("extra", PreludeSchemas.STRING);
        var leaf = Schema.structureBuilder(ShapeId.from(NS + "Leaf"));
        leaf.putMember("value", PreludeSchemas.STRING);
        leaf.putMember("count", PreludeSchemas.INTEGER);
        leaf.putMember("big", PreludeSchemas.BIG_DECIMAL);
        leaf.putMember("bi", PreludeSchemas.BIG_INTEGER);
        leaf.putMember("f", PreludeSchemas.FLOAT);
        leaf.putMember("d", PreludeSchemas.DOUBLE);
        node.putMember("wrap", wrap);
        node.putMember("leaf", leaf);
        return node.build();
    }

    // Each level re-reads the fields in front of its discriminator, which hold all the levels below it. The
    // re-reading is bounded, and the input that exhausts the bound is read the same as the input that does not.
    @ParameterizedTest
    @MethodSource("providers")
    public void deeplyNestedUnionsWithTheDiscriminatorLastReadTheSameAsWithItFirst(JsonSerdeProvider provider) {
        var node = nodeSchema();
        int levels = 300;
        var first = new StringBuilder();
        var last = new StringBuilder();
        for (int i = 0; i < levels; i++) {
            first.append("{\"kind\":\"wrap\",\"inner\":");
            last.append("{\"inner\":");
        }
        first.append("{\"kind\":\"leaf\",\"value\":\"bottom\"}");
        last.append("{\"value\":\"bottom\",\"kind\":\"leaf\"}");
        for (int i = 0; i < levels; i++) {
            first.append(",\"extra\":\"level\"}");
            last.append(",\"extra\":\"level\",\"kind\":\"wrap\"}");
        }
        var expected = read(provider, node, first.toString());
        assertThat(read(provider, node, last.toString()), equalTo(expected));
    }

    // Input nested deeply enough to spend the rescan budget is read through documents, which must apply the same
    // rules as the typed readers.
    private static String deepNodeJson(int levels, String leafFields, boolean discriminatorFirst) {
        var json = new StringBuilder();
        for (int i = 0; i < levels; i++) {
            json.append(discriminatorFirst ? "{\"kind\":\"wrap\",\"inner\":" : "{\"inner\":");
        }
        json.append(discriminatorFirst
                ? "{\"kind\":\"leaf\"," + leafFields + "}"
                : "{" + leafFields + ",\"kind\":\"leaf\"}");
        for (int i = 0; i < levels; i++) {
            json.append(discriminatorFirst ? ",\"extra\":\"level\"}" : ",\"extra\":\"level\",\"kind\":\"wrap\"}");
        }
        return json.toString();
    }

    @ParameterizedTest
    @MethodSource("providers")
    public void documentFallbackRejectsOutOfRangeNumbers(JsonSerdeProvider provider) {
        var node = nodeSchema();
        for (var leaf : List.of("\"count\":2147483648", "\"count\":-2147483649")) {
            for (int levels : new int[] {1, 300}) {
                var json = deepNodeJson(levels, leaf, false);
                assertThrows(SerializationException.class, () -> read(provider, node, json), leaf + " x" + levels);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("providers")
    public void documentFallbackKeepsTheFullPrecisionOfNumbers(JsonSerdeProvider provider) {
        var node = nodeSchema();
        for (var leaf : List.of(
                "\"big\":9007199254740993",
                "\"big\":1.00000000000000000000000001",
                "\"count\":2147483647")) {
            var expected = read(provider, node, deepNodeJson(300, leaf, true));
            assertThat(leaf, read(provider, node, deepNodeJson(300, leaf, false)), equalTo(expected));
        }
    }

    // What the fallback must read like the typed readers do, for every leaf field that has a rule of its own.
    private static final List<String> FALLBACK_LEAVES = List.of(
            "\"f\":\"NaN\"",
            "\"d\":\"-Infinity\"",
            "\"f\":1.5",
            "\"bi\":123456789012345678901234567890",
            "\"big\":0.10",
            "\"big\":1e100000000",
            "\"count\":7,\"unk\":null",
            "\"count\":7,\"unk\":1");

    // The outcome of reading the same leaf where the typed readers read it, and where the document fallback does,
    // must be the same: the same value, or both an error.
    private static void assertFallbackReadsLikeTypedReaders(
            JsonSerdeProvider provider,
            UnaryOperator<JsonCodec.Builder> configure,
            List<String> leaves
    ) {
        var node = nodeSchema();
        for (var leaf : leaves) {
            var typedUnknown = new ArrayList<String>();
            var fallbackUnknown = new ArrayList<String>();
            var typed = outcome(provider, node, deepNodeJson(1, leaf, true), configure, typedUnknown);
            var fallback = outcome(provider, node, deepNodeJson(300, leaf, false), configure, fallbackUnknown);
            if (typed instanceof Throwable) {
                assertThat(leaf, fallback instanceof Throwable, equalTo(true));
            } else {
                assertThat(leaf, fallback instanceof Throwable, equalTo(false));
                assertThat(leaf, leafOf(fallback), equalTo(leafOf(typed)));
                assertThat(leaf, fallbackUnknown, equalTo(typedUnknown));
            }
        }
    }

    // The leaf of a chain of wraps, or the value itself.
    @SuppressWarnings("unchecked")
    private static Object leafOf(Object value) {
        var map = (Map<String, Object>) value;
        var wrap = map.get("wrap");
        return wrap == null ? map : leafOf(((Map<String, Object>) wrap).get("inner"));
    }

    private static Object outcome(
            JsonSerdeProvider provider,
            Schema schema,
            String json,
            UnaryOperator<JsonCodec.Builder> configure,
            List<String> unknown
    ) {
        try {
            return onLargeStack(() -> {
                try (var codec = configure.apply(codecBuilder(provider)).build()) {
                    var de = codec.createDeserializer(json.getBytes(StandardCharsets.UTF_8));
                    var result = readValue(de, schema, unknown);
                    de.close();
                    return result;
                }
            });
        } catch (RuntimeException e) {
            return e;
        }
    }

    @ParameterizedTest
    @MethodSource("providers")
    public void documentFallbackReadsLikeTheTypedReaders(JsonSerdeProvider provider) {
        assertFallbackReadsLikeTypedReaders(provider, UnaryOperator.identity(), FALLBACK_LEAVES);
    }

    @ParameterizedTest
    @MethodSource("providers")
    public void documentFallbackReadsStringEncodedNumbersLikeTheTypedReaders(JsonSerdeProvider provider) {
        assertFallbackReadsLikeTypedReaders(
                provider,
                builder -> builder.useStringForArbitraryPrecision(true),
                List.of(
                        "\"big\":\"1.5\"",
                        "\"bi\":\"15\"",
                        "\"bi\":15",
                        "\"big\":0.10",
                        "\"big\":\"not a number\""));
    }

    // Input that cannot be bounded in size must be rejected, and quickly, on every path.
    @ParameterizedTest
    @MethodSource("providers")
    public void documentFallbackLimitsTheSizeOfBigNumbers(JsonSerdeProvider provider) {
        var node = nodeSchema();
        for (var leaf : List.of("\"bi\":1e100000000", "\"bi\":1e-100000000")) {
            for (var json : List.of(deepNodeJson(1, leaf, true), deepNodeJson(300, leaf, false))) {
                var result = Assertions.assertTimeoutPreemptively(
                        Duration.ofSeconds(10),
                        () -> outcome(provider, node, json, UnaryOperator.identity(), null),
                        leaf);
                assertThat(leaf, result instanceof Throwable, equalTo(true));
            }
        }
    }

    // The document fallback reads an integer field from a number that is whole and in range, however it is written,
    // and rejects the others. The typed readers differ from each other on these inputs: Jackson reads 1.5 as 1, and
    // native rejects 1.0 and 1e2. The fallback never loses a part of the number, which is why it is the same on
    // both backends.
    @ParameterizedTest
    @MethodSource("providers")
    public void documentFallbackReadsIntegersFromWholeNumbersOnly(JsonSerdeProvider provider) {
        var node = nodeSchema();
        for (var accepted : Map.of("1.0", 1, "1e2", 100, "-3.000", -3, "2147483647", Integer.MAX_VALUE).entrySet()) {
            var json = deepNodeJson(300, "\"count\":" + accepted.getKey(), false);
            var leaf = (Map<?, ?>) ((Map<?, ?>) leafOf(read(provider, node, json))).get("leaf");
            assertThat(accepted.getKey(), leaf.get("count"), equalTo(accepted.getValue()));
        }
        for (var rejected : List.of("1.5", "-0.1", "2147483648", "1e10")) {
            var json = deepNodeJson(300, "\"count\":" + rejected, false);
            assertThrows(SerializationException.class, () -> read(provider, node, json), rejected);
        }
    }

    // ----- A repeated discriminator whose value is null -----

    @ParameterizedTest
    @MethodSource("providers")
    public void aRepeatedNullDiscriminatorIsRejected(JsonSerdeProvider provider) {
        for (var json : List.of(
                "{\"type\":\"other\",\"type\":null}",
                "{\"type\":\"other\",\"v\":\"x\",\"type\":null}",
                "{\"v\":\"x\",\"type\":\"other\",\"type\":null}")) {
            var e = assertThrows(SerializationException.class, () -> read(provider, EVENT, json), json);
            assertThat(json, e.getMessage(), containsString("more than one discriminator field 'type'"));
        }
    }

    // The document fallback keeps the last value of a repeated key, as every document does, including a repeated
    // discriminator of a union nested in the fields in front of the discriminator of another union.
    @ParameterizedTest
    @MethodSource("providers")
    public void aRepeatedKeyKeepsItsLastValueInTheFallback(JsonSerdeProvider provider) {
        var node = nodeSchema();
        var repeated = deepNodeJson(300, "\"value\":\"bottom\",\"kind\":\"wrap\"", false);
        var plain = deepNodeJson(300, "\"value\":\"bottom\"", false);
        assertThat(read(provider, node, repeated), equalTo(read(provider, node, plain)));
    }

    // ----- Codec settings -----

    @ParameterizedTest
    @MethodSource("providers")
    public void jsonNameAppliesToVariantFieldsButNotToTheDiscriminatorValue(JsonSerdeProvider provider) {
        UnaryOperator<JsonCodec.Builder> useJsonName = builder -> builder.useJsonName(true);
        Map<String, Object> expected = Map.of("renamed", Map.of("name", "n1", "count", 3));
        for (var json : List.of(
                "{\"type\":\"renamed\",\"Name\":\"n1\",\"Count\":3}",
                "{\"Name\":\"n1\",\"Count\":3,\"type\":\"renamed\"}")) {
            assertThat(json, read(provider, RENAMED, json, useJsonName), equalTo(expected));
        }
        assertThat(
                write(provider, RENAMED, expected, useJsonName),
                equalTo("{\"type\":\"renamed\",\"Name\":\"n1\",\"Count\":3}"));
    }

    @ParameterizedTest
    @MethodSource("providers")
    public void unknownDiscriminatorValueIsAnErrorWhenUnknownUnionMembersAreForbidden(JsonSerdeProvider provider) {
        UnaryOperator<JsonCodec.Builder> forbid = builder -> builder.forbidUnknownUnionMembers(true);
        for (var json : List.of(
                "{\"type\":\"triangle\",\"v\":\"x\"}",
                "{\"v\":\"x\",\"type\":\"triangle\"}")) {
            var e = assertThrows(SerializationException.class, () -> read(provider, EVENT, json, forbid), json);
            assertThat(json, e.getMessage(), containsString("triangle"));
        }
        assertThat(
                read(provider, EVENT, "{\"v\":\"x\",\"type\":\"other\"}", forbid),
                equalTo(Map.of("other", Map.of("v", "x"))));
    }

    // ----- A repeated discriminator -----

    @ParameterizedTest
    @MethodSource("providers")
    public void aRepeatedDiscriminatorIsRejectedWhereverItIs(JsonSerdeProvider provider) {
        for (var json : List.of(
                "{\"type\":\"other\",\"type\":\"record\",\"v\":\"x\"}",
                "{\"type\":\"other\",\"v\":\"x\",\"type\":\"record\"}",
                "{\"s\":\"x\",\"type\":\"record\",\"type\":\"other\"}",
                "{\"s\":\"x\",\"type\":\"record\",\"i\":1,\"type\":\"record\"}")) {
            var e = assertThrows(SerializationException.class, () -> read(provider, EVENT, json), json);
            assertThat(json, e.getMessage(), containsString("more than one discriminator field 'type'"));
        }
    }

    // ----- Unknown members -----

    @ParameterizedTest
    @MethodSource("providers")
    public void unknownMembersAreReportedTheSameWhereverTheDiscriminatorIs(JsonSerdeProvider provider) {
        var first = unknownMembersOfVariant(provider, "{\"type\":\"other\",\"extra\":null,\"more\":1,\"v\":\"x\"}");
        var last = unknownMembersOfVariant(provider, "{\"extra\":null,\"more\":1,\"v\":\"x\",\"type\":\"other\"}");
        assertThat(last, equalTo(first));
    }

    private static List<String> unknownMembersOfVariant(JsonSerdeProvider provider, String json) {
        List<String> unknown = new ArrayList<>();
        try (var codec = codec(provider)) {
            var de = codec.createDeserializer(json.getBytes(StandardCharsets.UTF_8));
            de.readStruct(EVENT, unknown, (state, member, memberDe) -> {
                memberDe.readStruct(member, state, new ShapeDeserializer.StructMemberConsumer<List<String>>() {
                    @Override
                    public void accept(List<String> s, Schema m, ShapeDeserializer d) {
                        d.readString(m);
                    }

                    @Override
                    public void unknownMember(List<String> s, String memberName) {
                        s.add(memberName);
                    }
                });
            });
            de.close();
        }
        return unknown;
    }

    // ----- Malformed input -----

    @ParameterizedTest
    @MethodSource("malformedInputs")
    public void malformedInputIsRejected(JsonSerdeProvider provider, String json) {
        assertThrows(SerializationException.class, () -> read(provider, EVENT, json), json);
    }

    static List<Arguments> malformedInputs() {
        var inputs = List.of(
                // Around a discriminator that comes first.
                "{\"type\":\"other\" \"v\":\"x\"}",
                "{\"type\":\"other\",,\"v\":\"x\"}",
                "{\"type\":\"other\",\"v\":\"x\",}",
                "{\"type\":\"other\",\"v\":}",
                "{\"type\":\"other\",\"v\":\"x\"",
                "{\"type\":\"other\",\"v\":\"x\"}}",
                "{\"type\" \"other\",\"v\":\"x\"}",
                "{\"type\":\"other\",\"bogus\":tru,\"v\":\"x\"}",
                // Before a discriminator that comes later.
                "{\"v\":\"x\" \"type\":\"other\"}",
                "{\"v\":\"x\",,\"type\":\"other\"}",
                "{\"bogus\":tru,\"type\":\"other\",\"v\":\"x\"}",
                "{\"bogus\":[1},\"type\":\"other\",\"v\":\"x\"}",
                "{\"bogus\":{\"a\":1,},\"type\":\"other\",\"v\":\"x\"}",
                "{\"bogus\":\"\\q\",\"type\":\"other\",\"v\":\"x\"}",
                "{\"v\":\"x\",\"type\":\"other\"",
                "{\"v\":\"x\",\"type\":\"other\",}",
                "{\"v\":\"x\",\"type\":}");
        return providerInstances().stream()
                .flatMap(provider -> inputs.stream().map(json -> Arguments.of(provider, json)))
                .toList();
    }

    @ParameterizedTest
    @MethodSource("providers")
    public void variantNotReadAsAStructureIsAnError(JsonSerdeProvider provider) {
        for (var json : List.of("{\"type\":\"other\",\"v\":\"x\"}", "{\"v\":\"x\",\"type\":\"other\"}")) {
            var e = assertThrows(SerializationException.class, () -> {
                try (var codec = codec(provider)) {
                    var de = codec.createDeserializer(json.getBytes(StandardCharsets.UTF_8));
                    // The consumer resolves the variant but never reads it.
                    de.readStruct(EVENT, null, (state, member, memberDe) -> {});
                }
            }, json);
            assertThat(json, e.getMessage(), containsString("not read as a structure"));
        }
    }

    // ----- Writer misuse -----

    @ParameterizedTest
    @MethodSource("providers")
    public void writingAUnionWithNoKnownMemberIsAnError(JsonSerdeProvider provider) {
        // Like the unknown variant of a generated union, which has no member to write.
        Map<String, Object> holder = Map.of("event", Map.of());
        var e = assertThrows(SerializationException.class, () -> write(provider, HOLDER, holder));
        assertThat(e.getMessage(), containsString("without a known member set"));
    }

    @ParameterizedTest
    @MethodSource("providers")
    public void writingAUnionWithTwoMembersIsAnError(JsonSerdeProvider provider) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("record", Map.of("s", "text"));
        event.put("other", Map.of("v", "x"));
        var e = assertThrows(SerializationException.class, () -> write(provider, EVENT, event));
        assertThat(e.getMessage(), containsString("only one member of a union can be set"));
    }

    // A member of a variant that has the discriminator's serialized name would be written twice, and read as the
    // discriminator, in whichever naming mode the codec uses. The union is rejected as soon as it is used.
    @ParameterizedTest
    @MethodSource("providers")
    public void aVariantMemberNamedLikeTheDiscriminatorIsRejected(JsonSerdeProvider provider) {
        var byMemberName = collidingUnion("ByMemberName", "type", null);
        var byJsonName = collidingUnion("ByJsonName", "kind", "type");
        var byBoth = collidingUnion("ByBoth", "type", "type");
        var renamedAway = collidingUnion("RenamedAway", "type", "kind");

        for (var schema : List.of(byMemberName, byJsonName, byBoth, renamedAway)) {
            for (boolean useJsonName : List.of(false, true)) {
                UnaryOperator<JsonCodec.Builder> configure = builder -> builder.useJsonName(useJsonName);
                Map<String, Object> value = Map.of("v", Map.of("kind", "k", "type", "t"));
                var writeFailure =
                        assertThrows(RuntimeException.class, () -> write(provider, schema, value, configure));
                assertThat(describe(writeFailure), containsString("same serialized name as the discriminator"));
                var readFailure = assertThrows(RuntimeException.class,
                        () -> read(provider, schema, "{\"type\":\"v\"}", configure));
                assertThat(describe(readFailure), containsString("same serialized name as the discriminator"));
            }
        }
    }

    // A union with the discriminator "type" and one variant with a member that is called memberName and, when
    // jsonName is not null, renamed with @jsonName.
    private static Schema collidingUnion(String name, String memberName, String jsonName) {
        var variant = Schema.structureBuilder(ShapeId.from(NS + name + "Variant"));
        if (jsonName == null) {
            variant.putMember(memberName, PreludeSchemas.STRING);
        } else {
            variant.putMember(memberName, PreludeSchemas.STRING, new JsonNameTrait(jsonName));
        }
        var union = Schema.unionBuilder(ShapeId.from(NS + name), new DiscriminatedTrait("type"));
        union.putMember("v", variant.build());
        return union.build();
    }

    private static String describe(Throwable e) {
        var message = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause()) {
            message.append(t.getMessage()).append(' ');
        }
        return message.toString();
    }

    // ----- Typed documents -----

    @ParameterizedTest
    @MethodSource("providers")
    public void aTypedDocumentHoldingAUnionKeepsTheFlatEncoding(JsonSerdeProvider provider) {
        Map<String, Object> event = Map.of("other", Map.of("v", "x"));
        var expected = write(provider, EVENT, event);
        try (
                var codec = codecBuilder(provider).build();
                var output = new ByteArrayOutputStream();
                var serializer = codec.createSerializer(output)) {
            serializer.writeDocument(
                    PreludeSchemas.DOCUMENT,
                    Document.of(new MapStruct(EVENT, event)));
            serializer.flush();
            assertThat(output.toString(StandardCharsets.UTF_8), equalTo(expected));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ----- Schema-driven reading and writing of plain maps -----

    private static Object read(JsonSerdeProvider provider, Schema schema, String json) {
        return read(provider, schema, json, UnaryOperator.identity());
    }

    private static Object read(
            JsonSerdeProvider provider,
            Schema schema,
            String json,
            UnaryOperator<JsonCodec.Builder> configure
    ) {
        return onLargeStack(() -> {
            try (var codec = configure.apply(codecBuilder(provider)).build()) {
                var de = codec.createDeserializer(json.getBytes(StandardCharsets.UTF_8));
                var result = readValue(de, schema);
                de.close();
                return result;
            }
        });
    }

    // Tests read inputs nested hundreds of levels deep, and both the codec and readValue recurse once or more per
    // level. How many levels fit in a thread's default stack depends on the platform and on how the JIT has compiled
    // these methods, so it overflowed intermittently on Linux x64 CI. Read on a thread with an explicit stack size so
    // the outcome doesn't depend on the test runner.
    private static final long DEEP_READ_STACK_SIZE = 64L * 1024 * 1024;

    private static <T> T onLargeStack(Supplier<T> read) {
        var result = new AtomicReference<T>();
        var failure = new AtomicReference<Throwable>();
        var thread = new Thread(null, () -> {
            try {
                result.set(read.get());
            } catch (Throwable e) {
                failure.set(e);
            }
        }, "deep-json-read", DEEP_READ_STACK_SIZE);
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        var e = failure.get();
        if (e instanceof RuntimeException re) {
            throw re;
        } else if (e instanceof Error err) {
            throw err;
        } else if (e != null) {
            throw new IllegalStateException(e);
        }
        return result.get();
    }

    private static Object readThroughDocument(JsonSerdeProvider provider, Schema schema, String json) {
        try (var codec = codec(provider)) {
            var de = codec.createDeserializer(json.getBytes(StandardCharsets.UTF_8));
            var document = de.readDocument();
            de.close();
            return readValue(document.createDeserializer(), schema);
        }
    }

    private static Object readValue(ShapeDeserializer de, Schema schema) {
        return readValue(de, schema, null);
    }

    // Reads a value into maps and lists, adding the names of the members that no member of the schema reads to
    // unknown when it is not null.
    private static Object readValue(ShapeDeserializer de, Schema schema, List<String> unknown) {
        return switch (schema.type()) {
            case STRING -> de.readString(schema);
            case BYTE -> de.readByte(schema);
            case INTEGER -> de.readInteger(schema);
            case BOOLEAN -> de.readBoolean(schema);
            case BIG_DECIMAL -> de.readBigDecimal(schema);
            case BIG_INTEGER -> de.readBigInteger(schema);
            case FLOAT -> de.readFloat(schema);
            case DOUBLE -> de.readDouble(schema);
            case TIMESTAMP -> de.readTimestamp(schema);
            case BLOB -> de.readBlob(schema);
            case LIST -> {
                List<Object> result = new ArrayList<>();
                de.readList(schema, result, (state, d) -> state.add(readValue(d, schema.listMember(), unknown)));
                yield result;
            }
            case MAP -> {
                Map<String, Object> result = new LinkedHashMap<>();
                de.readStringMap(schema,
                        result,
                        (state, key, d) -> state.put(key, readValue(d, schema.mapValueMember(), unknown)));
                yield result;
            }
            case STRUCTURE, UNION -> {
                Map<String, Object> result = new LinkedHashMap<>();
                de.readStruct(schema, result, new ShapeDeserializer.StructMemberConsumer<Map<String, Object>>() {
                    @Override
                    public void accept(Map<String, Object> state, Schema member, ShapeDeserializer memberDe) {
                        state.put(member.memberName(), readValue(memberDe, member, unknown));
                    }

                    @Override
                    public void unknownMember(Map<String, Object> state, String memberName) {
                        if (unknown != null) {
                            unknown.add(memberName);
                        }
                    }
                });
                yield result;
            }
            default -> throw new IllegalArgumentException("Unsupported type " + schema.type());
        };
    }

    private static String write(JsonSerdeProvider provider, Schema schema, Map<String, Object> value) {
        return write(provider, schema, value, UnaryOperator.identity());
    }

    private static String write(
            JsonSerdeProvider provider,
            Schema schema,
            Map<String, Object> value,
            UnaryOperator<JsonCodec.Builder> configure
    ) {
        try (
                var codec = configure.apply(codecBuilder(provider)).build();
                var output = new ByteArrayOutputStream();
                var serializer = codec.createSerializer(output)) {
            new MapStruct(schema, value).serialize(serializer);
            serializer.flush();
            return output.toString(StandardCharsets.UTF_8);
        } catch (SerializationException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** Serializes a map according to a schema, in schema member order. Supports strings and nested shapes. */
    private record MapStruct(Schema schema, Map<String, Object> values) implements SerializableStruct {
        @Override
        @SuppressWarnings("unchecked")
        public void serializeMembers(ShapeSerializer serializer) {
            for (Schema member : schema.members()) {
                Object value = values.get(member.memberName());
                if (value == null) {
                    continue;
                }
                switch (member.type()) {
                    case STRING -> serializer.writeString(member, (String) value);
                    case INTEGER -> serializer.writeInteger(member, (Integer) value);
                    case STRUCTURE, UNION -> serializer.writeStruct(
                            member,
                            new MapStruct(member.memberTarget(), (Map<String, Object>) value));
                    default -> throw new IllegalArgumentException("Unsupported type " + member.type());
                }
            }
        }

        @Override
        public <T> T getMemberValue(Schema member) {
            throw new UnsupportedOperationException();
        }
    }
}
