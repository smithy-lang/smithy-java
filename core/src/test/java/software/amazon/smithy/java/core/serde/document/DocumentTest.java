/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.core.serde.document;

import static java.nio.ByteBuffer.wrap;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.smithy.java.core.schema.PreludeSchemas;
import software.amazon.smithy.java.core.schema.SerializableShape;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.core.serde.ShapeDeserializer;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.java.core.serde.ToStringSerializer;
import software.amazon.smithy.java.core.serde.event.EventStream;
import software.amazon.smithy.java.core.testmodels.Bird;
import software.amazon.smithy.java.core.testmodels.Person;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.model.shapes.ShapeType;

public class DocumentTest {
    @Test
    public void getAsNumber() {
        assertThat(Document.of((byte) 1).asNumber(), equalTo((byte) 1));
        assertThat(Document.of((short) 1).asNumber(), equalTo((short) 1));
        assertThat(Document.of(1).asNumber(), equalTo(1));
        assertThat(Document.of(1L).asNumber(), equalTo(1L));
        assertThat(Document.of(1f).asNumber(), equalTo(1f));
        assertThat(Document.of(1.0).asNumber(), equalTo(1.0));
        assertThat(Document.of(new BigDecimal(1)).asNumber(), equalTo(new BigDecimal(1)));
        assertThat(Document.of(BigInteger.valueOf(1)).asNumber(), equalTo(BigInteger.valueOf(1)));
    }

    @ParameterizedTest
    @MethodSource("defaultSerializationProvider")
    public void defaultSerialization(Document value) {
        var expected = ToStringSerializer.serialize(value);
        var toString = new ToStringSerializer();
        value.serialize(toString);

        assertThat(expected, equalTo(toString.toString()));
    }

    public static List<Arguments> defaultSerializationProvider() {
        return List.of(
                Arguments.of(Document.of((byte) 1)),
                Arguments.of(Document.of((short) 1)),
                Arguments.of(Document.of(1)),
                Arguments.of(Document.of(1L)),
                Arguments.of(Document.of(1f)),
                Arguments.of(Document.of(1.0)),
                Arguments.of(Document.of(BigInteger.valueOf(1))),
                Arguments.of(Document.of(new BigDecimal(1))),
                Arguments.of(Document.of("a")),
                Arguments.of(Document.of("a".getBytes(StandardCharsets.UTF_8))),
                Arguments.of(Document.of(true)),
                Arguments.of(Document.of(Instant.EPOCH)),
                Arguments.of(Document.of(List.of(Document.of(1), Document.of("a")))));
    }

    @ParameterizedTest
    @MethodSource("onesProvider")
    public void castNumbersToAllTypes(Document value) {
        assertThat(value.asByte(), is((byte) 1));
        assertThat(value.asShort(), is((short) 1));
        assertThat(value.asInteger(), is(1));
        assertThat(value.asLong(), is(1L));
        assertThat(value.asFloat(), is(1f));
        assertThat(value.asDouble(), is(1.0));
        assertThat(value.asBigInteger(), equalTo(BigInteger.valueOf(1)));
        assertThat(value.asBigDecimal(), equalTo(new BigDecimal("1.0")));
    }

    public static List<Arguments> onesProvider() {
        return List.of(
                Arguments.of(Document.of((byte) 1)),
                Arguments.of(Document.of((short) 1)),
                Arguments.of(Document.of(1)),
                Arguments.of(Document.of(1L)),
                Arguments.of(Document.of(1f)),
                Arguments.of(Document.of(1.0)),
                Arguments.of(Document.of(BigInteger.valueOf(1))),
                Arguments.of(Document.of(new BigDecimal("1.0"))));
    }

    @ParameterizedTest
    @MethodSource("invalidConversionSupplier")
    public void throwsOnInvalidConversion(Document value, Consumer<Document> call) {
        Assertions.assertThrows(SerializationException.class, () -> call.accept(value));
    }

    public static List<Arguments> invalidConversionSupplier() {
        return List.of(
                Arguments.of(Document.of("a"), (Consumer<Document>) Document::asNumber),
                Arguments.of(Document.of(1), (Consumer<Document>) Document::asString),
                Arguments.of(Document.of("a"), (Consumer<Document>) Document::asBoolean),
                Arguments.of(Document.of("a"), (Consumer<Document>) Document::asTimestamp),
                Arguments.of(Document.of("a"), (Consumer<Document>) Document::asByte),
                Arguments.of(Document.of("a"), (Consumer<Document>) Document::asShort),
                Arguments.of(Document.of("a"), (Consumer<Document>) Document::asInteger),
                Arguments.of(Document.of("a"), (Consumer<Document>) Document::asLong),
                Arguments.of(Document.of("a"), (Consumer<Document>) Document::asFloat),
                Arguments.of(Document.of("a"), (Consumer<Document>) Document::asDouble),
                Arguments.of(Document.of("a"), (Consumer<Document>) Document::asBigDecimal),
                Arguments.of(Document.of("a"), (Consumer<Document>) Document::asBigInteger),
                Arguments.of(Document.of("a"), (Consumer<Document>) Document::asList),
                Arguments.of(Document.of("a"), (Consumer<Document>) Document::asStringMap),
                Arguments.of(Document.of(1), (Consumer<Document>) Document::asBlob),
                Arguments.of(Document.of(1), (Consumer<Document>) d -> d.getMember("a")));
    }

    @ParameterizedTest
    @MethodSource("ofValueProvider")
    public void documentFromValue(Document value, Object expected, Function<Document, Object> extractor) {
        var document = Document.of(value);
        var extracted = extractor.apply(document);
        assertThat(extracted, equalTo(expected));
    }

    public static List<Arguments> ofValueProvider() {
        return List.of(
                Arguments.of(Document.of("a"), "a", (Function<Document, Object>) Document::asString),
                Arguments.of(Document.of((byte) 1), (byte) 1, (Function<Document, Object>) Document::asByte),
                Arguments.of(Document.of((short) 1), (short) 1, (Function<Document, Object>) Document::asShort),
                Arguments.of(Document.of(1), 1, (Function<Document, Object>) Document::asInteger),
                Arguments.of(Document.of(1L), 1L, (Function<Document, Object>) Document::asLong),
                Arguments.of(Document.of(1f), 1f, (Function<Document, Object>) Document::asFloat),
                Arguments.of(Document.of(1.0), 1.0, (Function<Document, Object>) Document::asDouble),
                Arguments.of(
                        Document.of(BigInteger.valueOf(1)),
                        BigInteger.valueOf(1),
                        (Function<Document, Object>) Document::asBigInteger),
                Arguments.of(
                        Document.of(new BigDecimal(1)),
                        new BigDecimal(1),
                        (Function<Document, Object>) Document::asBigDecimal),
                Arguments.of(Document.of(true), true, (Function<Document, Object>) Document::asBoolean),
                Arguments.of(
                        Document.of("a".getBytes(StandardCharsets.UTF_8)),
                        wrap("a".getBytes(StandardCharsets.UTF_8)),
                        (Function<Document, Object>) Document::asBlob),
                Arguments.of(
                        Document.of(Instant.EPOCH),
                        Instant.EPOCH,
                        (Function<Document, Object>) Document::asTimestamp),
                Arguments.of(
                        Document.of(List.of(Document.of(1), Document.of(2))),
                        List.of(Document.of(1), Document.of(2)),
                        (Function<Document, Object>) Document::asList),
                Arguments.of(
                        Document.of(Map.of("A", Document.of(1))),
                        Map.of("A", Document.of(1)),
                        (Function<Document, Object>) Document::asStringMap));
    }

    @Test
    public void createDocumentFromStruct() {
        var person = Person.builder()
                .name("A")
                .age(1)
                .binary(wrap("hi".getBytes(StandardCharsets.UTF_8)))
                .birthday(Instant.EPOCH)
                .build();
        var doc = Document.of(person);

        assertThat(doc.discriminator(), equalTo(Person.ID));
        assertThat(doc.getMember("name").asString(), equalTo("A"));
        assertThat(doc.getMember("age").asInteger(), equalTo(1));
        assertThat(doc.getMember("binary").asBlob(), equalTo(wrap("hi".getBytes(StandardCharsets.UTF_8))));
        assertThat(doc.getMember("birthday").asTimestamp(), equalTo(Instant.EPOCH));
    }

    @ParameterizedTest
    @MethodSource("deserializesDocumentProvider")
    public void deserializesDocument(
            Document value,
            Object expected,
            Function<DocumentDeserializer, Object> extractor
    ) {
        DocumentDeserializer deserializer = new DocumentDeserializer(value);
        assertThat(extractor.apply(deserializer), equalTo(expected));
    }

    public static List<Arguments> deserializesDocumentProvider() {
        return List.of(
                Arguments.of(
                        Document.of("a"),
                        "a",
                        (Function<ShapeDeserializer, Object>) s -> s.readString(PreludeSchemas.STRING)),
                Arguments.of(
                        Document.of("a".getBytes(StandardCharsets.UTF_8)),
                        wrap("a".getBytes(StandardCharsets.UTF_8)),
                        (Function<ShapeDeserializer, Object>) s -> s.readBlob(PreludeSchemas.BLOB)),
                Arguments.of(
                        Document.of(true),
                        true,
                        (Function<ShapeDeserializer, Object>) s -> s.readBoolean(PreludeSchemas.BOOLEAN)),
                Arguments.of(
                        Document.of((byte) 1),
                        (byte) 1,
                        (Function<ShapeDeserializer, Object>) s -> s.readByte(PreludeSchemas.BYTE)),
                Arguments.of(
                        Document.of((short) 1),
                        (short) 1,
                        (Function<ShapeDeserializer, Object>) s -> s.readShort(PreludeSchemas.SHORT)),
                Arguments.of(
                        Document.of(1),
                        1,
                        (Function<ShapeDeserializer, Object>) s -> s.readInteger(PreludeSchemas.INTEGER)),
                Arguments.of(
                        Document.of(1L),
                        1L,
                        (Function<ShapeDeserializer, Object>) s -> s.readLong(PreludeSchemas.LONG)),
                Arguments.of(
                        Document.of(1f),
                        1f,
                        (Function<ShapeDeserializer, Object>) s -> s.readFloat(PreludeSchemas.FLOAT)),
                Arguments.of(
                        Document.of(1.0),
                        1.0,
                        (Function<ShapeDeserializer, Object>) s -> s.readDouble(PreludeSchemas.DOUBLE)),
                Arguments.of(
                        Document.of(BigInteger.ONE),
                        BigInteger.ONE,
                        (Function<ShapeDeserializer, Object>) s -> s.readBigInteger(PreludeSchemas.BIG_INTEGER)),
                Arguments.of(
                        Document.of(BigDecimal.ONE),
                        BigDecimal.ONE,
                        (Function<ShapeDeserializer, Object>) s -> s.readBigDecimal(PreludeSchemas.BIG_DECIMAL)),
                Arguments.of(
                        Document.of("a"),
                        Document.of("a"),
                        (Function<ShapeDeserializer, Object>) ShapeDeserializer::readDocument),
                Arguments.of(
                        Document.of(Instant.EPOCH),
                        Instant.EPOCH,
                        (Function<ShapeDeserializer, Object>) s -> s.readTimestamp(PreludeSchemas.TIMESTAMP)));
    }

    @Test
    public void deserializesListDocuments() {
        Document value = Document.of(List.of(Document.of("a"), Document.of("b")));
        DocumentDeserializer deserializer = new DocumentDeserializer(value);
        List<String> result = new ArrayList<>();

        deserializer.readList(PreludeSchemas.DOCUMENT, result, (listResult, c) -> {
            listResult.add(c.readString(PreludeSchemas.STRING));
        });

        assertThat(result, contains("a", "b"));
    }

    @Test
    public void deserializesStringMap() {
        Document value = Document.of(Map.of("a", Document.of("v")));
        DocumentDeserializer deserializer = new DocumentDeserializer(value);
        Map<String, String> result = new HashMap<>();

        deserializer.readStringMap(
                PreludeSchemas.DOCUMENT,
                result,
                (resultMap, k, v) -> resultMap.put(k, v.readString(PreludeSchemas.STRING)));

        assertThat(result, equalTo(Map.of("a", "v")));
    }

    @ParameterizedTest
    @MethodSource("normalizedEqualsTestProvider")
    public void normalizedEqualsTest(Document value) {
        var other = new DifferentDocument(value);

        assertThat(other, not(equalTo(value)));
        assertThat(Document.equals(other, value), is(true));
    }

    static List<Arguments> normalizedEqualsTestProvider() {
        return List.of(
                Arguments.of(Document.of("hi")),
                Arguments.of(Document.of("hi".getBytes(StandardCharsets.UTF_8))),
                Arguments.of(Document.of((byte) 1)),
                Arguments.of(Document.of((short) 1)),
                Arguments.of(Document.of(1)),
                Arguments.of(Document.of(1L)),
                Arguments.of(Document.of(1f)),
                Arguments.of(Document.of(1.0)),
                Arguments.of(Document.of(BigInteger.ONE)),
                Arguments.of(Document.of(BigDecimal.ONE)),
                Arguments.of(Document.of(true)),
                Arguments.of(Document.of(Map.of("hi", Document.of("there")))),
                Arguments.of(Document.of(List.of(Document.of("hi")))),
                Arguments.of(Document.of(Instant.EPOCH)));
    }

    @ParameterizedTest
    @MethodSource("inEqualDocumentsTestProvider")
    public void inEqualDocumentsTest(Document a, Document b) {
        assertThat(Document.equals(a, b), is(false));
    }

    public static List<Arguments> inEqualDocumentsTestProvider() {
        return List.of(
                Arguments.of(Document.of("a"), Document.of(1)),
                Arguments.of(Document.of(List.of(Document.of(1))), Document.of(List.of())),
                Arguments.of(
                        Document.of(List.of(Document.of(1))),
                        Document.of(List.of(Document.of(2)))),
                Arguments.of(
                        Document.of(Map.of("a", Document.of("a"))),
                        Document.of(Map.of())),
                Arguments.of(
                        Document.of(Map.of("a", Document.of("a"))),
                        Document.of(Map.of("a", Document.of("b")))),
                Arguments.of(mapWithNullValue("a"), mapWithNullValue("b")),
                Arguments.of(mapWithNullValue("a"), Document.of(Map.of("b", Document.of(1)))));
    }

    private static Document mapWithNullValue(String key) {
        Map<String, Document> values = new HashMap<>();
        values.put(key, null);
        return Document.of(values);
    }

    @Test
    public void mapsWithTheSameNullValuedKeysAreEqual() {
        assertThat(Document.equals(mapWithNullValue("a"), mapWithNullValue("a")), is(true));
    }

    private static Person person() {
        return Person.builder()
                .name("Bob")
                .age(30)
                .birthday(Instant.EPOCH)
                .binary(wrap("hi".getBytes(StandardCharsets.UTF_8)))
                .queryParams(Map.of("a", List.of("b", "c")))
                .build();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("equalDocumentsProvider")
    public void equalDocumentsAreSymmetricWithTheSameHashCode(String name, Document a, Document b) {
        assertThat(a.equals(b), is(true));
        assertThat(b.equals(a), is(true));
        assertThat(Document.equals(a, b), is(true));
        assertThat(Document.equals(b, a), is(true));
        assertThat(a.hashCode(), is(b.hashCode()));
        assertThat(Document.hashCode(a), is(a.hashCode()));
        assertThat(Document.hashCode(b), is(b.hashCode()));
    }

    static List<Arguments> equalDocumentsProvider() {
        // Documents made from a shape carry member schemas; documents made from values carry prelude schemas.
        var typed = Document.of(person());
        var stream = DataStream.ofString("hello");
        var events = EventStream.newWriter();
        return List.of(
                Arguments.of("string schemas", typed.getMember("name"), Document.of("Bob")),
                Arguments.of("integer schemas", typed.getMember("age"), Document.of(30)),
                Arguments.of("timestamp schemas", typed.getMember("birthday"), Document.of(Instant.EPOCH)),
                Arguments.of(
                        "blob schemas",
                        typed.getMember("binary"),
                        Document.of("hi".getBytes(StandardCharsets.UTF_8))),
                Arguments.of(
                        "map of list schemas",
                        typed.getMember("queryParams"),
                        Document.ofObject(Map.of("a", List.of("b", "c")))),
                Arguments.of("lazy structures", typed, Document.of(person())),
                Arguments.of(
                        "lazy and parsed structure",
                        typed,
                        Document.of(new DocumentParserShape(person()))),
                Arguments.of("boolean", Document.of(true), Document.of(true)),
                Arguments.of("byte", Document.of((byte) 1), Document.of((byte) 1)),
                Arguments.of("short", Document.of((short) 1), Document.of((short) 1)),
                Arguments.of("long", Document.of(1L), Document.of(1L)),
                Arguments.of("float", Document.of(1.5f), Document.of(1.5f)),
                Arguments.of("double", Document.of(1.5), Document.of(1.5)),
                Arguments.of("float zeros", Document.of(0.0f), Document.of(-0.0f)),
                Arguments.of("double zeros", Document.of(0.0), Document.of(-0.0)),
                Arguments.of("big integer", Document.of(BigInteger.TEN), Document.of(new BigInteger("10"))),
                Arguments.of(
                        "big decimal scale",
                        Document.of(new BigDecimal("1.0")),
                        Document.of(new BigDecimal("1.00"))),
                Arguments.of(
                        "list",
                        Document.of(List.of(Document.of(1), Document.of("a"))),
                        Document.ofObject(List.of(1, "a"))),
                Arguments.of("empty list", Document.of(List.of()), Document.ofObject(List.of())),
                Arguments.of(
                        "map member order",
                        Document.ofObject(orderedMap("a", 1, "b", 2)),
                        Document.ofObject(orderedMap("b", 2, "a", 1))),
                Arguments.of(
                        "nested",
                        Document.ofObject(Map.of("a", List.of(Map.of("b", 1.5, "c", true)))),
                        Document.ofObject(Map.of("a", List.of(Map.of("b", 1.5, "c", true))))),
                Arguments.of("data stream", Document.ofObject(stream), Document.ofObject(stream)),
                Arguments.of("event stream", Document.ofObject(events), Document.ofObject(events)),
                Arguments.of(
                        "map with data stream",
                        Document.ofObject(Map.of("body", stream)),
                        Document.ofObject(Map.of("body", stream))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unequalDocumentsProvider")
    public void unequalDocumentsAreSymmetric(String name, Document a, Document b) {
        assertThat(a.equals(b), is(false));
        assertThat(b.equals(a), is(false));
        assertThat(Document.equals(a, b), is(false));
        assertThat(Document.equals(b, a), is(false));
    }

    static List<Arguments> unequalDocumentsProvider() {
        var typed = Document.of(person());
        return List.of(
                Arguments.of("string values", typed.getMember("name"), Document.of("Alice")),
                Arguments.of("integer values", typed.getMember("age"), Document.of(31)),
                Arguments.of("integer and long", Document.of(1), Document.of(1L)),
                Arguments.of("integer and string", Document.of(1), Document.of("1")),
                Arguments.of("float and double", Document.of(1.5f), Document.of(1.5)),
                Arguments.of("string and blob", Document.of("hi"), Document.of("hi".getBytes(StandardCharsets.UTF_8))),
                Arguments.of("timestamp and long", Document.of(Instant.EPOCH), Document.of(0L)),
                Arguments.of("boolean values", Document.of(true), Document.of(false)),
                Arguments.of("list order", Document.ofObject(List.of(1, 2)), Document.ofObject(List.of(2, 1))),
                Arguments.of("list size", Document.ofObject(List.of(1)), Document.ofObject(List.of(1, 1))),
                Arguments.of("list and map", Document.ofObject(List.of()), Document.ofObject(Map.of())),
                Arguments.of("map keys", Document.ofObject(Map.of("a", 1)), Document.ofObject(Map.of("b", 1))),
                Arguments.of("map values", Document.ofObject(Map.of("a", 1)), Document.ofObject(Map.of("a", 2))),
                Arguments.of(
                        "structure and map",
                        typed,
                        Document.ofObject(Map.of("name", "Bob", "age", 30))),
                Arguments.of(
                        "structure members",
                        typed,
                        Document.of(Person.builder().name("Alice").age(30).build())),
                Arguments.of(
                        "data streams",
                        Document.ofObject(DataStream.ofString("hello")),
                        Document.ofObject(DataStream.ofString("hello"))),
                Arguments.of(
                        "data stream and blob",
                        Document.ofObject(DataStream.ofString("hello")),
                        Document.of("hello".getBytes(StandardCharsets.UTF_8))),
                Arguments.of(
                        "event streams",
                        Document.ofObject(EventStream.newWriter()),
                        Document.ofObject(EventStream.newWriter())),
                Arguments.of(
                        "maps with data streams",
                        Document.ofObject(Map.of("body", DataStream.ofString("hello"))),
                        Document.ofObject(Map.of("body", DataStream.ofString("hello")))));
    }

    private static Map<String, Object> orderedMap(String k1, Object v1, String k2, Object v2) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(k1, v1);
        result.put(k2, v2);
        return result;
    }

    // Hides that the shape is a struct so that Document.of parses it eagerly instead of wrapping it lazily.
    private record DocumentParserShape(Person person) implements SerializableShape {
        @Override
        public void serialize(ShapeSerializer encoder) {
            person.serialize(encoder);
        }
    }

    @Test
    public void documentTypedValuesCompareByContent() {
        // A document whose own type() is DOCUMENT (an untyped wrapper) must compare by its underlying contents,
        // not be treated as never-equal. This is what happens for a struct member modeled as a `document`.
        var a = new DocumentTypedWrapper(Document.of(Map.of("foo", Document.of("bar"))));
        var b = new DocumentTypedWrapper(Document.of(Map.of("foo", Document.of("bar"))));
        var c = new DocumentTypedWrapper(Document.of(Map.of("foo", Document.of("baz"))));

        assertThat(a.type(), is(ShapeType.DOCUMENT));
        assertThat(Document.equals(a, b), is(true));
        assertThat(Document.equals(a, c), is(false));
        // A document-typed value is not equal to a non-document of the same content.
        assertThat(Document.equals(a, Document.of(Map.of("foo", Document.of("bar")))), is(false));
    }

    // A document that reports its type as DOCUMENT but delegates content access, mimicking an untyped/document-target
    // value such as a struct member modeled as `document`.
    record DocumentTypedWrapper(Document delegate) implements Document {
        @Override
        public ShapeType type() {
            return ShapeType.DOCUMENT;
        }

        @Override
        public Object asObject() {
            return delegate.asObject();
        }

        @Override
        public void serializeContents(ShapeSerializer serializer) {
            delegate.serializeContents(serializer);
        }
    }

    static final class DifferentDocument implements Document {

        private final Document delegate;

        DifferentDocument(Document delegate) {
            this.delegate = delegate;
        }

        private Document getDocument() {
            return delegate;
        }

        @Override
        public void serializeContents(ShapeSerializer serializer) {
            delegate.serialize(serializer);
        }

        @Override
        public ShapeType type() {
            return getDocument().type();
        }

        @Override
        public boolean asBoolean() {
            return getDocument().asBoolean();
        }

        @Override
        public byte asByte() {
            return getDocument().asByte();
        }

        @Override
        public short asShort() {
            return getDocument().asShort();
        }

        @Override
        public int asInteger() {
            return getDocument().asInteger();
        }

        @Override
        public long asLong() {
            return getDocument().asLong();
        }

        @Override
        public float asFloat() {
            return getDocument().asFloat();
        }

        @Override
        public double asDouble() {
            return getDocument().asDouble();
        }

        @Override
        public BigInteger asBigInteger() {
            return getDocument().asBigInteger();
        }

        @Override
        public BigDecimal asBigDecimal() {
            return getDocument().asBigDecimal();
        }

        @Override
        public Number asNumber() {
            return getDocument().asNumber();
        }

        @Override
        public String asString() {
            return getDocument().asString();
        }

        @Override
        public ByteBuffer asBlob() {
            return getDocument().asBlob();
        }

        @Override
        public Instant asTimestamp() {
            return getDocument().asTimestamp();
        }

        @Override
        public List<Document> asList() {
            return getDocument().asList();
        }

        @Override
        public Map<String, Document> asStringMap() {
            return getDocument().asStringMap();
        }

        @Override
        public Document getMember(String memberName) {
            return getDocument().getMember(memberName);
        }

        @Override
        public Set<String> getMemberNames() {
            return getDocument().getMemberNames();
        }

        @Override
        public String toString() {
            return getDocument().toString();
        }

        @Override
        public boolean equals(Object obj) {
            // Just for test purposes.
            return false;
        }

        @Override
        public int hashCode() {
            return getDocument().hashCode();
        }
    }

    @ParameterizedTest
    @MethodSource("documentToObjectProvider")
    public void convertsDocumentToObject(Object value, ShapeType type) {
        var document = Document.ofObject(value);

        assertThat(document.type(), is(type));

        // Convert it back to an Object.
        assertThat(document.asObject(), equalTo(value));
    }

    public static List<Arguments> documentToObjectProvider() {
        return List.of(
                Arguments.of("hi", ShapeType.STRING),
                Arguments.of(wrap("hi".getBytes(StandardCharsets.UTF_8)), ShapeType.BLOB),
                Arguments.of(true, ShapeType.BOOLEAN),
                Arguments.of(Instant.EPOCH, ShapeType.TIMESTAMP),
                Arguments.of((byte) 1, ShapeType.BYTE),
                Arguments.of((short) 1, ShapeType.SHORT),
                Arguments.of(1, ShapeType.INTEGER),
                Arguments.of(1L, ShapeType.LONG),
                Arguments.of(1.0f, ShapeType.FLOAT),
                Arguments.of(1.0d, ShapeType.DOUBLE),
                Arguments.of(BigInteger.ONE, ShapeType.BIG_INTEGER),
                Arguments.of(BigDecimal.ONE, ShapeType.BIG_DECIMAL),
                Arguments.of(Map.of("a", true), ShapeType.MAP),
                Arguments.of(Map.of("a", true, "b", 100), ShapeType.MAP),
                Arguments.of(List.of("a", true, "b", 100), ShapeType.LIST));
    }

    @Test
    public void returnsDocumentsAsIs() {
        var document = Document.of("hi");
        var created = Document.of(document);

        assertThat(document, is(created));
    }

    @Test
    public void convertsNullObjectToNullDocumentValue() {
        assertThat(Document.ofObject(null), nullValue());
    }

    @Test
    public void createsDocumentFromSerializableShape() {
        Bird bird = Bird.builder().name("Iago").build();
        var document = Document.of(bird);

        assertThat(document.type(), is(ShapeType.STRUCTURE));
    }

    @Test
    public void returnsNullForNonStructures() {
        var document = Document.of("Hi");

        assertThat(document.discriminator(), nullValue());
    }

    @Test
    public void throwsForMissingDiscriminatorWhenExpected() {
        var document = Document.of("Hi");

        Assertions.assertThrows(DiscriminatorException.class, document::expectDiscriminator);
    }

    @Test
    public void returnsNullForMapsMissingType() {
        var document = Document.of(Map.of("hi", Document.of("bye")));

        assertThat(document.discriminator(), nullValue());
    }

    @Test
    public void returnsShapeIdForTypedDocuments() {
        var person = Person.builder().build();
        var document = Document.of(person);

        assertThat(document.discriminator(), equalTo(Person.ID));
    }

    @Test
    public void documentsDefaultToSizeNegativeOne() {
        var document = Document.of(1);

        assertThat(document.size(), is(-1));
    }

    @Test
    public void ofObjectCreatesDataStreamDocument() {
        var ds = DataStream.ofString("hello");
        var document = Document.ofObject(ds);

        assertThat(document.type(), is(ShapeType.BLOB));
        assertThat(document.asDataStream(), is(ds));
        assertThat(document.asObject(), is(ds));
    }

    @Test
    public void ofObjectCreatesEventStreamDocument() {
        var es = EventStream.newWriter();
        var document = Document.ofObject(es);

        assertThat(document.type(), is(ShapeType.UNION));
        assertThat(document.asEventStream(), is(es));
        assertThat(document.asObject(), is(es));
    }

    @Test
    public void ofObjectHandlesDataStreamInMap() {
        var ds = DataStream.ofString("hello");
        var document = Document.ofObject(Map.of("body", ds));

        assertThat(document.type(), is(ShapeType.MAP));
        assertThat(document.getMember("body").asDataStream(), is(ds));
    }

    @Test
    public void asDataStreamThrowsForNonStreamDocument() {
        var document = Document.of("hello");
        Assertions.assertThrows(SerializationException.class, document::asDataStream);
    }

    @Test
    public void asEventStreamThrowsForNonStreamDocument() {
        var document = Document.of("hello");
        Assertions.assertThrows(SerializationException.class, document::asEventStream);
    }
}
