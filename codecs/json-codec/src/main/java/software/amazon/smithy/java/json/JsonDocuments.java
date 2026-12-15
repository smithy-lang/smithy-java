/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.json;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import software.amazon.smithy.java.core.schema.PreludeSchemas;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.serde.BigNumbers;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.core.serde.ShapeDeserializer;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.core.serde.document.DocumentDeserializer;
import software.amazon.smithy.java.core.serde.document.DocumentUtils;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.shapes.ShapeType;
import software.amazon.smithy.utils.SmithyInternalApi;

@SmithyInternalApi
public final class JsonDocuments {

    private static final Schema STRING_MAP_KEY;
    private static final Schema STRING_MAP_VALUE;

    static {
        var tempSchema = Schema.structureBuilder(PreludeSchemas.DOCUMENT.id())
                .putMember("key", PreludeSchemas.STRING)
                .putMember("value", PreludeSchemas.DOCUMENT)
                .build();
        STRING_MAP_KEY = tempSchema.mapKeyMember();
        STRING_MAP_VALUE = tempSchema.mapValueMember();
    }

    private JsonDocuments() {}

    /**
     * Creates a deserializer that reads a document with the rules of the codec's streaming readers.
     *
     * <p>Documents otherwise follow the looser rules of {@link Document}, such as narrowing numbers. This is for
     * input that is only read through a document as a fallback, and must be read as if it were not. The rules are:
     *
     * <ul>
     * <li>A byte, short, integer or long is read from a number that is a whole number in the range of the type, in
     * whichever form it was written: {@code 1.0} and {@code 1e2} are read, {@code 1.5} and {@code 3e9} for an
     * integer are not. This is neither of the streaming readers exactly: the native reader rejects {@code 1.0}, and
     * the Jackson reader reads {@code 1.5} as {@code 1}. The fallback never reads a different number than the one
     * written.</li>
     * <li>A big integer or big decimal keeps its value, within the digit and scale limits of the codec, and is read
     * from a string if the codec is set to use strings for arbitrary precision.</li>
     * <li>{@code "NaN"}, {@code "Infinity"} and {@code "-Infinity"} are read as floats and doubles.</li>
     * <li>A member that no member of the shape reads is reported as unknown, or rejected for a union if the codec
     * forbids unknown union members.</li>
     * <li>A key that is repeated in an object keeps its last value, as in any document.</li>
     * </ul>
     *
     * @param document the document to read
     * @param settings the settings of the codec that read the document
     * @param reportNullUnknownMembers whether an unknown member with a null value is reported as unknown, which the
     *                                 streaming reader of the codec that read the document does
     * @return the deserializer
     */
    public static ShapeDeserializer strictDeserializer(
            Document document,
            JsonSettings settings,
            boolean reportNullUnknownMembers
    ) {
        return new JsonDocumentDeserializer(settings, document, null, true, reportNullUnknownMembers);
    }

    public static Document of(String value, JsonSettings settings) {
        return new StringDocument(value, settings);
    }

    public static Document of(boolean value, JsonSettings settings) {
        return new BooleanDocument(value, settings);
    }

    public static Document of(Number value, JsonSettings settings) {
        return switch (value) {
            case Byte b -> new ByteDocument(b, settings);
            case Short s -> new ShortDocument(s, settings);
            case Integer i -> new IntegerDocument(i, settings);
            case Long l -> new LongDocument(l, settings);
            case Float f -> new FloatDocument(f, settings);
            case Double d -> new DoubleDocument(d, settings);
            case BigInteger bi -> new NumberDocument(bi, settings, PreludeSchemas.BIG_INTEGER);
            case BigDecimal bd -> new NumberDocument(bd, settings, PreludeSchemas.BIG_DECIMAL);
            default -> throw new IllegalArgumentException("Unsupported Number: %s".formatted(value.getClass()));
        };
    }

    public static Document of(List<Document> values, JsonSettings settings) {
        return new ListDocument(values, settings);
    }

    public static Document of(Map<String, Document> values, JsonSettings settings) {
        return new MapDocument(values, settings);
    }

    record StringDocument(String value, JsonSettings settings) implements Document {
        @Override
        public ShapeType type() {
            return ShapeType.STRING;
        }

        @Override
        public String asString() {
            return value;
        }

        @Override
        public ByteBuffer asBlob() {
            try {
                // Base64 decode JSON blobs.
                return ByteBuffer.wrap(Base64.getDecoder().decode(value));
            } catch (IllegalArgumentException e) {
                throw new SerializationException("Expected a base64 encoded blob value", e);
            }
        }

        @Override
        public Instant asTimestamp() {
            // Always use the default JSON timestamp format with untyped documents.
            return TimestampResolver.readTimestamp(value, settings.timestampResolver().defaultFormat());
        }

        @Override
        public ShapeDeserializer createDeserializer() {
            return new JsonDocumentDeserializer(settings, this);
        }

        @Override
        public void serializeContents(ShapeSerializer serializer) {
            serializer.writeString(PreludeSchemas.STRING, value);
        }

        @Override
        public boolean equals(Object obj) {
            return Document.equals(this, obj);
        }

        @Override
        public int hashCode() {
            return Document.hashCode(this);
        }
    }

    record NumberDocument(Number value, JsonSettings settings, Schema schema) implements Document {
        @Override
        public ShapeType type() {
            return schema.type();
        }

        @Override
        public byte asByte() {
            return value.byteValue();
        }

        @Override
        public short asShort() {
            return value.shortValue();
        }

        @Override
        public int asInteger() {
            return value.intValue();
        }

        @Override
        public long asLong() {
            return value.longValue();
        }

        @Override
        public float asFloat() {
            return value.floatValue();
        }

        @Override
        public double asDouble() {
            return value.doubleValue();
        }

        @Override
        public BigInteger asBigInteger() {
            return value instanceof BigInteger bi ? bi : BigInteger.valueOf(value.longValue());
        }

        @Override
        public BigDecimal asBigDecimal() {
            return value instanceof BigDecimal bd ? bd : BigDecimal.valueOf(value.doubleValue());
        }

        @Override
        public Instant asTimestamp() {
            // Always use the default JSON timestamp format with untyped documents.
            return TimestampResolver.readTimestamp(value, settings.timestampResolver().defaultFormat());
        }

        @Override
        public ShapeDeserializer createDeserializer() {
            return new JsonDocumentDeserializer(settings, this);
        }

        @Override
        public void serializeContents(ShapeSerializer serializer) {
            DocumentUtils.serializeNumber(serializer, schema, value);
        }

        @Override
        public boolean equals(Object obj) {
            return Document.equals(this, obj);
        }

        @Override
        public int hashCode() {
            return Document.hashCode(this);
        }
    }

    // Primitive numeric document types - no auto-boxing
    record ByteDocument(byte value, JsonSettings settings) implements Document {
        @Override
        public ShapeType type() {
            return ShapeType.BYTE;
        }

        @Override
        public byte asByte() {
            return value;
        }

        @Override
        public short asShort() {
            return value;
        }

        @Override
        public int asInteger() {
            return value;
        }

        @Override
        public long asLong() {
            return value;
        }

        @Override
        public float asFloat() {
            return value;
        }

        @Override
        public double asDouble() {
            return value;
        }

        @Override
        public BigInteger asBigInteger() {
            return BigInteger.valueOf(value);
        }

        @Override
        public BigDecimal asBigDecimal() {
            return BigDecimal.valueOf((double) value);
        }

        @Override
        public Instant asTimestamp() {
            return TimestampResolver.readTimestamp(value, settings.timestampResolver().defaultFormat());
        }

        @Override
        public ShapeDeserializer createDeserializer() {
            return new JsonDocumentDeserializer(settings, this);
        }

        @Override
        public void serializeContents(ShapeSerializer serializer) {
            serializer.writeByte(PreludeSchemas.BYTE, value);
        }

        @Override
        public boolean equals(Object obj) {
            return Document.equals(this, obj);
        }

        @Override
        public int hashCode() {
            return Document.hashCode(this);
        }
    }

    record ShortDocument(short value, JsonSettings settings) implements Document {
        @Override
        public ShapeType type() {
            return ShapeType.SHORT;
        }

        @Override
        public byte asByte() {
            return (byte) value;
        }

        @Override
        public short asShort() {
            return value;
        }

        @Override
        public int asInteger() {
            return value;
        }

        @Override
        public long asLong() {
            return value;
        }

        @Override
        public float asFloat() {
            return value;
        }

        @Override
        public double asDouble() {
            return value;
        }

        @Override
        public BigInteger asBigInteger() {
            return BigInteger.valueOf(value);
        }

        @Override
        public BigDecimal asBigDecimal() {
            return BigDecimal.valueOf((double) value);
        }

        @Override
        public Instant asTimestamp() {
            return TimestampResolver.readTimestamp(value, settings.timestampResolver().defaultFormat());
        }

        @Override
        public ShapeDeserializer createDeserializer() {
            return new JsonDocumentDeserializer(settings, this);
        }

        @Override
        public void serializeContents(ShapeSerializer serializer) {
            serializer.writeShort(PreludeSchemas.SHORT, value);
        }

        @Override
        public boolean equals(Object obj) {
            return Document.equals(this, obj);
        }

        @Override
        public int hashCode() {
            return Document.hashCode(this);
        }
    }

    record IntegerDocument(int value, JsonSettings settings) implements Document {
        @Override
        public ShapeType type() {
            return ShapeType.INTEGER;
        }

        @Override
        public byte asByte() {
            return (byte) value;
        }

        @Override
        public short asShort() {
            return (short) value;
        }

        @Override
        public int asInteger() {
            return value;
        }

        @Override
        public long asLong() {
            return value;
        }

        @Override
        public float asFloat() {
            return value;
        }

        @Override
        public double asDouble() {
            return value;
        }

        @Override
        public BigInteger asBigInteger() {
            return BigInteger.valueOf(value);
        }

        @Override
        public BigDecimal asBigDecimal() {
            return BigDecimal.valueOf((double) value);
        }

        @Override
        public Instant asTimestamp() {
            return TimestampResolver.readTimestamp(value, settings.timestampResolver().defaultFormat());
        }

        @Override
        public ShapeDeserializer createDeserializer() {
            return new JsonDocumentDeserializer(settings, this);
        }

        @Override
        public void serializeContents(ShapeSerializer serializer) {
            serializer.writeInteger(PreludeSchemas.INTEGER, value);
        }

        @Override
        public boolean equals(Object obj) {
            return Document.equals(this, obj);
        }

        @Override
        public int hashCode() {
            return Document.hashCode(this);
        }
    }

    record LongDocument(long value, JsonSettings settings) implements Document {
        @Override
        public ShapeType type() {
            return ShapeType.LONG;
        }

        @Override
        public byte asByte() {
            return (byte) value;
        }

        @Override
        public short asShort() {
            return (short) value;
        }

        @Override
        public int asInteger() {
            return (int) value;
        }

        @Override
        public long asLong() {
            return value;
        }

        @Override
        public float asFloat() {
            return value;
        }

        @Override
        public double asDouble() {
            return value;
        }

        @Override
        public BigInteger asBigInteger() {
            return BigInteger.valueOf(value);
        }

        @Override
        public BigDecimal asBigDecimal() {
            return BigDecimal.valueOf((double) value);
        }

        @Override
        public Instant asTimestamp() {
            return TimestampResolver.readTimestamp(value, settings.timestampResolver().defaultFormat());
        }

        @Override
        public ShapeDeserializer createDeserializer() {
            return new JsonDocumentDeserializer(settings, this);
        }

        @Override
        public void serializeContents(ShapeSerializer serializer) {
            serializer.writeLong(PreludeSchemas.LONG, value);
        }

        @Override
        public boolean equals(Object obj) {
            return Document.equals(this, obj);
        }

        @Override
        public int hashCode() {
            return Document.hashCode(this);
        }
    }

    record FloatDocument(float value, JsonSettings settings) implements Document {
        @Override
        public ShapeType type() {
            return ShapeType.FLOAT;
        }

        @Override
        public byte asByte() {
            return (byte) value;
        }

        @Override
        public short asShort() {
            return (short) value;
        }

        @Override
        public int asInteger() {
            return (int) value;
        }

        @Override
        public long asLong() {
            return (long) value;
        }

        @Override
        public float asFloat() {
            return value;
        }

        @Override
        public double asDouble() {
            return value;
        }

        @Override
        public BigInteger asBigInteger() {
            return BigInteger.valueOf((long) value);
        }

        @Override
        public BigDecimal asBigDecimal() {
            return BigDecimal.valueOf(value);
        }

        @Override
        public Instant asTimestamp() {
            return TimestampResolver.readTimestamp(value, settings.timestampResolver().defaultFormat());
        }

        @Override
        public ShapeDeserializer createDeserializer() {
            return new JsonDocumentDeserializer(settings, this);
        }

        @Override
        public void serializeContents(ShapeSerializer serializer) {
            serializer.writeFloat(PreludeSchemas.FLOAT, value);
        }

        @Override
        public boolean equals(Object obj) {
            return Document.equals(this, obj);
        }

        @Override
        public int hashCode() {
            return Document.hashCode(this);
        }
    }

    record DoubleDocument(double value, JsonSettings settings) implements Document {
        @Override
        public ShapeType type() {
            return ShapeType.DOUBLE;
        }

        @Override
        public byte asByte() {
            return (byte) value;
        }

        @Override
        public short asShort() {
            return (short) value;
        }

        @Override
        public int asInteger() {
            return (int) value;
        }

        @Override
        public long asLong() {
            return (long) value;
        }

        @Override
        public float asFloat() {
            return (float) value;
        }

        @Override
        public double asDouble() {
            return value;
        }

        @Override
        public BigInteger asBigInteger() {
            return BigInteger.valueOf((long) value);
        }

        @Override
        public BigDecimal asBigDecimal() {
            return BigDecimal.valueOf(value);
        }

        @Override
        public Instant asTimestamp() {
            return TimestampResolver.readTimestamp(value, settings.timestampResolver().defaultFormat());
        }

        @Override
        public ShapeDeserializer createDeserializer() {
            return new JsonDocumentDeserializer(settings, this);
        }

        @Override
        public void serializeContents(ShapeSerializer serializer) {
            serializer.writeDouble(PreludeSchemas.DOUBLE, value);
        }

        @Override
        public boolean equals(Object obj) {
            return Document.equals(this, obj);
        }

        @Override
        public int hashCode() {
            return Document.hashCode(this);
        }
    }

    record BooleanDocument(boolean value, JsonSettings settings) implements Document {
        @Override
        public ShapeType type() {
            return ShapeType.BOOLEAN;
        }

        @Override
        public boolean asBoolean() {
            return value;
        }

        @Override
        public void serializeContents(ShapeSerializer serializer) {
            serializer.writeBoolean(PreludeSchemas.BOOLEAN, value);
        }

        @Override
        public ShapeDeserializer createDeserializer() {
            return new JsonDocumentDeserializer(settings, this);
        }

        @Override
        public boolean equals(Object obj) {
            return Document.equals(this, obj);
        }

        @Override
        public int hashCode() {
            return Document.hashCode(this);
        }
    }

    record ListDocument(List<Document> values, JsonSettings settings) implements Document {
        @Override
        public ShapeType type() {
            return ShapeType.LIST;
        }

        @Override
        public List<Document> asList() {
            return values;
        }

        @Override
        public int size() {
            return values.size();
        }

        @Override
        public ShapeDeserializer createDeserializer() {
            return new JsonDocumentDeserializer(settings, this);
        }

        @Override
        public void serializeContents(ShapeSerializer serializer) {
            serializer.writeList(PreludeSchemas.DOCUMENT, values, values.size(), (values, ser) -> {
                for (var element : values) {
                    if (element == null) {
                        ser.writeNull(PreludeSchemas.DOCUMENT);
                    } else {
                        element.serialize(ser);
                    }
                }
            });
        }

        @Override
        public boolean equals(Object obj) {
            return Document.equals(this, obj);
        }

        @Override
        public int hashCode() {
            return Document.hashCode(this);
        }
    }

    record MapDocument(Map<String, Document> values, JsonSettings settings) implements Document {
        @Override
        public ShapeType type() {
            return ShapeType.MAP;
        }

        @Override
        public ShapeId discriminator() {
            String discriminator = null;
            var member = values.get("__type");
            if (member != null && member.type() == ShapeType.STRING) {
                discriminator = member.asString();
            }
            return DocumentDeserializer.parseDiscriminator(discriminator, settings.defaultNamespace());
        }

        @Override
        public Map<String, Document> asStringMap() {
            return values;
        }

        @Override
        public Document getMember(String memberName) {
            return values.get(memberName);
        }

        @Override
        public Set<String> getMemberNames() {
            return values.keySet();
        }

        @Override
        public int size() {
            return values.size();
        }

        @Override
        public ShapeDeserializer createDeserializer() {
            return new JsonDocumentDeserializer(settings, this);
        }

        @Override
        public void serializeContents(ShapeSerializer serializer) {
            serializer.writeMap(PreludeSchemas.DOCUMENT, values, values.size(), (stringMap, mapSerializer) -> {
                for (var e : stringMap.entrySet()) {
                    mapSerializer.writeEntry(STRING_MAP_KEY, e.getKey(), e.getValue(), (document, ser) -> {
                        if (document == null) {
                            ser.writeNull(STRING_MAP_VALUE);
                        } else {
                            document.serializeContents(ser);
                        }
                    });
                }
            });
        }

        @Override
        public boolean equals(Object obj) {
            return Document.equals(this, obj);
        }

        @Override
        public int hashCode() {
            return Document.hashCode(this);
        }
    }

    /**
     * Customized version of DocumentDeserializer to account for the settings of the JSON codec.
     */
    private static final class JsonDocumentDeserializer extends DocumentDeserializer {

        private final JsonSettings settings;
        // Field of the document that readStruct ignores: the discriminator, when this deserializer reads the variant
        // of a discriminated union from the union's flat document. Null otherwise.
        private final String hiddenField;
        // Whether to read with the rules of the streaming readers rather than the looser rules of documents.
        private final boolean strict;
        // Whether an unknown member with a null value is reported, when strict.
        private final boolean reportNullUnknownMembers;

        JsonDocumentDeserializer(JsonSettings settings, Document value) {
            this(settings, value, null, false, false);
        }

        private JsonDocumentDeserializer(
                JsonSettings settings,
                Document value,
                String hiddenField,
                boolean strict,
                boolean reportNullUnknownMembers
        ) {
            super(value);
            this.settings = settings;
            this.hiddenField = hiddenField;
            this.strict = strict;
            this.reportNullUnknownMembers = reportNullUnknownMembers;
        }

        @Override
        protected DocumentDeserializer deserializer(Document nextValue) {
            return new JsonDocumentDeserializer(settings, nextValue, null, strict, reportNullUnknownMembers);
        }

        @Override
        public byte readByte(Schema schema) {
            return strict ? (byte) readIntegral(Byte.MIN_VALUE, Byte.MAX_VALUE, "byte") : super.readByte(schema);
        }

        @Override
        public short readShort(Schema schema) {
            return strict ? (short) readIntegral(Short.MIN_VALUE, Short.MAX_VALUE, "short") : super.readShort(schema);
        }

        @Override
        public int readInteger(Schema schema) {
            return strict ? (int) readIntegral(Integer.MIN_VALUE, Integer.MAX_VALUE, "integer")
                    : super.readInteger(schema);
        }

        @Override
        public long readLong(Schema schema) {
            return strict ? readIntegral(Long.MIN_VALUE, Long.MAX_VALUE, "long") : super.readLong(schema);
        }

        @Override
        public BigInteger readBigInteger(Schema schema) {
            if (!strict) {
                return super.readBigInteger(schema);
            }
            if (settings.useStringForArbitraryPrecision()) {
                try {
                    return BigNumbers.parseBigInteger(stringValue("a string for BigInteger"));
                } catch (NumberFormatException e) {
                    throw new SerializationException("Invalid BigInteger value: " + describe(readDocument()), e);
                }
            }
            try {
                return BigNumbers.toBigIntegerExact(exactNumber());
            } catch (ArithmeticException e) {
                throw new SerializationException("Expected an integer value, but found " + describe(readDocument()), e);
            }
        }

        @Override
        public BigDecimal readBigDecimal(Schema schema) {
            if (!strict) {
                return super.readBigDecimal(schema);
            }
            if (settings.useStringForArbitraryPrecision()) {
                try {
                    return BigNumbers.parseBigDecimal(stringValue("a string for BigDecimal"));
                } catch (NumberFormatException e) {
                    throw new SerializationException("Invalid BigDecimal value: " + describe(readDocument()), e);
                }
            }
            return BigNumbers.checkBigDecimalDigits(exactNumber());
        }

        @Override
        public float readFloat(Schema schema) {
            if (!strict) {
                return super.readFloat(schema);
            }
            return (float) readFloatingPoint(true);
        }

        @Override
        public double readDouble(Schema schema) {
            return strict ? readFloatingPoint(false) : super.readDouble(schema);
        }

        // Numbers, and the strings that the JSON codecs use for the values that JSON cannot write as numbers.
        private double readFloatingPoint(boolean single) {
            var document = readDocument();
            if (document instanceof StringDocument d) {
                return switch (d.value()) {
                    case "Infinity" -> Double.POSITIVE_INFINITY;
                    case "-Infinity" -> Double.NEGATIVE_INFINITY;
                    case "NaN" -> Double.NaN;
                    default -> throw new SerializationException(
                            "Expected " + (single ? "float" : "double") + ", but found " + describe(document));
                };
            }
            return exactNumber().doubleValue();
        }

        private String stringValue(String expected) {
            var document = readDocument();
            if (document instanceof StringDocument d) {
                return d.value();
            }
            throw new SerializationException("Expected " + expected + ", but found " + describe(document));
        }

        private long readIntegral(long min, long max, String shape) {
            BigDecimal number = exactNumber();
            try {
                long result = number.longValueExact();
                if (result >= min && result <= max) {
                    return result;
                }
            } catch (ArithmeticException e) {
                // Reported below.
            }
            throw new SerializationException("The number " + number + " is not a valid " + shape);
        }

        // The value of a number document without narrowing, which is exact for the types the JSON readers produce.
        private BigDecimal exactNumber() {
            var document = readDocument();
            Number number = numberOf(document);
            if (number == null) {
                throw new SerializationException("Expected a number, but found " + describe(document));
            }
            return switch (number) {
                case BigDecimal bd -> bd;
                case BigInteger bi -> new BigDecimal(bi);
                case Float f when f.isNaN() || f.isInfinite() ->
                    throw new SerializationException("Expected a finite number, but found " + f);
                case Double d when d.isNaN() || d.isInfinite() ->
                    throw new SerializationException("Expected a finite number, but found " + d);
                case Float f -> new BigDecimal(f.doubleValue());
                case Double d -> new BigDecimal(d);
                default -> BigDecimal.valueOf(number.longValue());
            };
        }

        private static Number numberOf(Document document) {
            return switch (document) {
                case NumberDocument d -> d.value();
                case ByteDocument d -> d.value();
                case ShortDocument d -> d.value();
                case IntegerDocument d -> d.value();
                case LongDocument d -> d.value();
                case FloatDocument d -> d.value();
                case DoubleDocument d -> d.value();
                case null, default -> null;
            };
        }

        // Describes a value for an error message without the internals of the document.
        private static String describe(Document document) {
            if (document == null) {
                return "null";
            }
            Number number = numberOf(document);
            if (number != null) {
                return "the number " + number;
            }
            if (document instanceof StringDocument d) {
                String text = d.value();
                return "the string \"" + (text.length() > 40 ? text.substring(0, 40) + "..." : text) + "\"";
            }
            return "a " + document.type().toString().toLowerCase(java.util.Locale.ROOT);
        }

        @Override
        public <T> void readStruct(Schema schema, T state, StructMemberConsumer<T> structMemberConsumer) {
            // Only unions can carry @discriminated, so structures skip the extension lookup.
            if (schema.type() == ShapeType.UNION) {
                Schema structSchema = schema.isMember() ? schema.memberTarget() : schema;
                var ext = structSchema.getExtension(JsonSchemaExtensions.KEY);
                var discriminated = ext != null ? ext.discriminated() : null;
                if (discriminated != null) {
                    readDiscriminatedUnion(discriminated, state, structMemberConsumer);
                    return;
                }
            }

            for (var member : schema.members()) {
                String field = settings.fieldMapper().memberToField(member);
                if (hiddenField != null && hiddenField.equals(field)) {
                    continue;
                }
                var nextValue = readDocument().getMember(field);
                if (nextValue != null) {
                    structMemberConsumer.accept(state, member, deserializer(nextValue));
                }
            }

            if (strict) {
                reportUnknownMembers(schema, state, structMemberConsumer);
            }
        }

        // Reports the fields that no member reads, as the streaming readers do.
        private <T> void reportUnknownMembers(Schema schema, T state, StructMemberConsumer<T> structMemberConsumer) {
            var document = readDocument();
            var fieldToMember = settings.fieldMapper().fieldToMember(schema);
            for (var name : document.getMemberNames()) {
                if (name.equals(hiddenField)
                        || fieldToMember.member(name) != null
                        || (document.getMember(name) == null && !reportNullUnknownMembers)) {
                    continue;
                }
                if (schema.type() == ShapeType.STRUCTURE) {
                    structMemberConsumer.unknownMember(state, name);
                } else if (name.equals("__type")) {
                    // Ignore __type on unknown union members.
                    continue;
                } else if (settings.forbidUnknownUnionMembers()) {
                    throw new SerializationException("Unknown member " + name + " encountered");
                } else {
                    structMemberConsumer.unknownMember(state, name);
                }
            }
        }

        /**
         * Reads a {@code @discriminated} union from its flat document form. The discriminator field identifies
         * the active member, and that member's structure then reads its own fields from the same document, with the
         * discriminator hidden so that a member whose serialized name collides with it does not receive it.
         */
        private <T> void readDiscriminatedUnion(
                JsonSchemaExtensions.DiscriminatedData discriminated,
                T state,
                StructMemberConsumer<T> structMemberConsumer
        ) {
            Document document = readDocument();
            String fieldName = discriminated.discriminatorFieldName();
            Document discriminator = document.getMember(fieldName);

            if (discriminator == null) {
                // Without a discriminator, including in an empty object, no variant can be determined.
                throw new SerializationException(
                        "Discriminated union is missing a string discriminator field '" + fieldName + "'");
            }
            if (discriminator.type() != ShapeType.STRING) {
                throw new SerializationException(
                        "Discriminated union discriminator field '" + fieldName + "' must be a string");
            }

            String value = discriminator.asString();
            Schema variant = discriminated.valueLookup().member(value);
            if (variant == null) {
                if (settings.forbidUnknownUnionMembers()) {
                    throw new SerializationException("Unknown discriminator value " + value + " encountered");
                }
                structMemberConsumer.unknownMember(state, value);
                return;
            }

            structMemberConsumer.accept(
                    state,
                    variant,
                    new JsonDocumentDeserializer(settings, document, fieldName, strict, reportNullUnknownMembers));
        }

        @Override
        public Instant readTimestamp(Schema schema) {
            var format = settings.timestampResolver().resolve(schema);
            return TimestampResolver.readTimestamp(readDocument().asObject(), format);
        }
    }
}
