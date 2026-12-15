/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.core.serde.document;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Objects;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SchemaUtils;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.BigNumbers;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.utils.SmithyInternalApi;

public final class DocumentUtils {

    private DocumentUtils() {}

    static boolean isStream(Document document) {
        return document instanceof DataStreamDocument || document instanceof EventStreamDocument;
    }

    // Stream documents can't be compared by content without consuming the stream, so compare the streams by identity.
    static boolean streamEquals(Document left, Document right) {
        if (left instanceof DataStreamDocument l && right instanceof DataStreamDocument r) {
            return l.dataStream() == r.dataStream();
        } else if (left instanceof EventStreamDocument l && right instanceof EventStreamDocument r) {
            return l.eventStream() == r.eventStream();
        }
        return false;
    }

    static int hashCode(Document document) {
        if (document == null) {
            return 0;
        } else if (document instanceof DataStreamDocument d) {
            return System.identityHashCode(d.dataStream());
        } else if (document instanceof EventStreamDocument d) {
            return System.identityHashCode(d.eventStream());
        }
        return switch (document.type()) {
            case BLOB -> document.asBlob().hashCode();
            case BOOLEAN -> Boolean.hashCode(document.asBoolean());
            case STRING, ENUM -> document.asString().hashCode();
            case TIMESTAMP -> document.asTimestamp().hashCode();
            case BYTE -> document.asByte();
            case SHORT -> document.asShort();
            case INTEGER, INT_ENUM -> document.asInteger();
            case LONG -> Long.hashCode(document.asLong());
            case FLOAT -> {
                // 0.0f and -0.0f are equal, so they need the same hash code.
                float value = document.asFloat();
                yield value == 0 ? 0 : Float.hashCode(value);
            }
            case DOUBLE -> {
                double value = document.asDouble();
                yield value == 0 ? 0 : Double.hashCode(value);
            }
            case BIG_INTEGER -> document.asBigInteger().hashCode();
            case BIG_DECIMAL -> document.asBigDecimal().stripTrailingZeros().hashCode();
            case LIST, SET -> {
                int result = 1;
                for (var element : document.asList()) {
                    result = 31 * result + hashCode(element);
                }
                yield result;
            }
            case MAP, STRUCTURE, UNION -> {
                // Member order doesn't affect equality, so it can't affect the hash code.
                int result = 0;
                for (var entry : document.asStringMap().entrySet()) {
                    result += entry.getKey().hashCode() ^ hashCode(entry.getValue());
                }
                yield result;
            }
            case DOCUMENT -> Objects.hashCode(document.asObject());
            default -> System.identityHashCode(document);
        };
    }

    public static void serializeNumber(ShapeSerializer serializer, Schema schema, Number value) {
        switch (schema.type()) {
            case BYTE -> serializer.writeByte(schema, value.byteValue());
            case SHORT -> serializer.writeShort(schema, value.shortValue());
            case INTEGER, INT_ENUM -> serializer.writeInteger(schema, value.intValue());
            case LONG -> serializer.writeLong(schema, value.longValue());
            case FLOAT -> serializer.writeFloat(schema, value.floatValue());
            case DOUBLE -> serializer.writeDouble(schema, value.doubleValue());
            case BIG_INTEGER -> serializer.writeBigInteger(schema, toBigInteger(value));
            case BIG_DECIMAL -> serializer.writeBigDecimal(schema, toBigDecimal(value));
            default -> throw new UnsupportedOperationException("Unsupported numeric type: " + schema.type());
        }
    }

    private static BigDecimal toBigDecimal(Number number) {
        if (number instanceof BigDecimal b) {
            return b;
        } else if (number instanceof BigInteger b) {
            return new BigDecimal(b);
        } else if (number instanceof Integer || number instanceof Long
                || number instanceof Byte
                || number instanceof Short) {
            return BigDecimal.valueOf(number.longValue());
        } else {
            return BigDecimal.valueOf(number.doubleValue());
        }
    }

    private static BigInteger toBigInteger(Number number) {
        if (number instanceof BigInteger b) {
            return b;
        } else if (number instanceof BigDecimal b) {
            return BigNumbers.toBigInteger(b);
        } else {
            return BigInteger.valueOf(number.longValue());
        }
    }

    static boolean numberEquals(Number a, Document rightDocument) {
        try {
            return compareWithPromotion(a, rightDocument) == 0;
        } catch (SerializationException e) {
            // If the other document can't be converted to a number, then don't fail. Instead, report false.
            return false;
        }
    }

    // Emulate JLS 5.1.2 type promotion.
    static int compareWithPromotion(Number a, Document rightDocument) {
        return compareWithPromotion(a, rightDocument.asNumber());
    }

    // Emulate JLS 5.1.2 type promotion.
    private static int compareWithPromotion(Number a, Number b) {
        // Exact matches.
        if (a.equals(b)) {
            return 0;
        } else if (isBig(a, b)) {
            // When the values have a BigDecimal or BigInteger, normalize them both to BigDecimal. This is used even
            // for BigInteger to avoid dropping decimals from doubles or floats (e.g., 10.01 != 10).
            return DocumentUtils.toBigDecimal(a)
                    .stripTrailingZeros()
                    .compareTo(DocumentUtils.toBigDecimal(b).stripTrailingZeros());
        } else if (a instanceof Double || b instanceof Double || a instanceof Float || b instanceof Float) {
            // Treat floats as double to allow for comparing larger values from rhs, like longs.
            return Double.compare(a.doubleValue(), b.doubleValue());
        } else {
            return Long.compare(a.longValue(), b.longValue());
        }
    }

    private static boolean isBig(Number a, Number b) {
        return a instanceof BigDecimal || b instanceof BigDecimal
                || a instanceof BigInteger
                || b instanceof BigInteger;
    }

    /**
     * Implements getMemberValue for documents that implement {@link SerializableStruct}.
     *
     * <p>If the value is found in the document and is not null, this method will convert the value to an object
     * using {@link Document#asObject()}. That value is then cast to {@code T}. This will work for most cases of
     * attempting to use a document like a SerializableStruct, but will not work when the type is for a specific
     * type outside what {@link Document#asObject()} returns.
     *
     * @param container Document that contains members.
     * @param containerSchema The schema of the document.
     * @param member The member schema to get.
     * @return the value or null.
     * @param <T> Value type.
     * @throws ClassCastException if the value is not of the given type.
     */
    @SuppressWarnings("unchecked")
    @SmithyInternalApi
    public static <T> T getMemberValue(Document container, Schema containerSchema, Schema member) {
        // Make sure it's part of the schema.
        var value = SchemaUtils.validateMemberInSchema(containerSchema,
                member,
                container.getMember(member.memberName()));
        if (value == null) {
            return null;
        }

        try {
            // This should work for most use cases of DynamicClient, but this won't perfectly interoperate with all
            // use-cases or be a stand-in when an actual type is expected.
            return (T) value.asObject();
        } catch (ClassCastException e) {
            throw new ClassCastException(
                    "Unable to cast document member `" + member.id() + "` from document with schema `" + containerSchema
                            .id() + "`: " + e.getMessage());
        }
    }
}
