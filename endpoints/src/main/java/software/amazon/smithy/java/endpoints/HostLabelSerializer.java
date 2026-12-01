/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.endpoints;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BiConsumer;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.java.core.serde.MapSerializer;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.java.core.serde.SpecificShapeSerializer;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.model.pattern.SmithyPattern;

/**
 * Serializer that resolves the Host prefix from a template pattern and an input shape.
 *
 * <p>Host prefix templates can be defined by the {@code smithy.api#endpoint} trait and can use input shape members
 * marked with {@code smithy.api#hostLabel} trait as template parameters.
 *
 * @see <a href="https://smithy.io/2.0/spec/endpoint-traits.html#endpoint-trait">Endpoint Trait</a>
 */
final class HostLabelSerializer extends SpecificShapeSerializer implements ShapeSerializer {

    private final Map<String, String> labelMap = new HashMap<>();
    private final SmithyPattern hostLabelTemplate;
    private String prefix;

    private HostLabelSerializer(SmithyPattern hostLabelTemplate) {
        this.hostLabelTemplate = hostLabelTemplate;
    }

    /**
     * Resolve the host prefix template to a prefix string.
     *
     * @param hostLabelTemplate host prefix template to resolve.
     * @param inputShape input shape to use to resolve template parameters.
     * @return resolved host prefix
     */
    public static String resolvePrefix(SmithyPattern hostLabelTemplate, SerializableStruct inputShape) {
        // The prefix is static and can simply be prepended to endpoint host name with no templating.
        if (hostLabelTemplate.getLabels().isEmpty()) {
            return hostLabelTemplate.toString();
        } else {
            var serializer = new HostLabelSerializer(hostLabelTemplate);
            inputShape.serialize(serializer);
            serializer.flush();
            return serializer.prefix;
        }
    }

    @Override
    public void flush() {
        var builder = new StringBuilder();
        for (var segment : hostLabelTemplate.getSegments()) {
            // Append as-is if not a label
            if (!segment.isLabel()) {
                builder.append(segment.getContent());
                continue;
            }
            var labelValue = labelMap.get(segment.getContent());
            if (labelValue == null) {
                throw new SerializationException("Could not find value for label `" + segment.getContent() + "`");
            }
            builder.append(labelValue);
        }
        prefix = builder.toString();
    }

    @Override
    public void writeStruct(Schema schema, SerializableStruct struct) {
        struct.serializeMembers(new ValueSerializer(this));
    }

    private record ValueSerializer(HostLabelSerializer serializer) implements ShapeSerializer {

        @Override
        public void writeString(Schema schema, String value) {
            if (!schema.hasTrait(TraitKey.HOST_LABEL_TRAIT)) {
                return;
            }
            if (value == null) {
                // Leave the label unset so flush reports it as missing.
                return;
            }
            validateHostLabel(schema.memberName(), value);
            serializer.labelMap.put(schema.memberName(), value);
        }

        // Bit `c` of LABEL_LOW (c in 0..63) or bit `c - 64` of LABEL_HIGH (c in 64..127) is set iff `c` may
        // appear in a host label: ASCII letters, digits, '-' and '.'.
        private static final long LABEL_LOW;
        private static final long LABEL_HIGH;

        static {
            long low = 0;
            long high = 0;
            for (char c = '0'; c <= '9'; c++) {
                low |= 1L << c;
            }
            low |= 1L << '-';
            low |= 1L << '.';
            for (char c = 'A'; c <= 'Z'; c++) {
                high |= 1L << (c - 64);
            }
            for (char c = 'a'; c <= 'z'; c++) {
                high |= 1L << (c - 64);
            }
            LABEL_LOW = low;
            LABEL_HIGH = high;
        }

        private static void validateHostLabel(String member, String value) {
            if (value.isEmpty()) {
                throw invalidHostLabel(member);
            }
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c >= 128 || !(c < 64 ? ((LABEL_LOW >>> c) & 1L) != 0L : ((LABEL_HIGH >>> (c - 64)) & 1L) != 0L)) {
                    throw invalidHostLabel(member);
                }
            }
        }

        private static SerializationException invalidHostLabel(String member) {
            return new SerializationException("Invalid value for host label `" + member
                    + "`: must be a non-empty string of ASCII letters, digits, '-' or '.'");
        }

        @Override
        public void writeStruct(Schema schema, SerializableStruct struct) {
            // ignore
        }

        @Override
        public <T> void writeList(Schema schema, T listState, int size, BiConsumer<T, ShapeSerializer> consumer) {
            // ignore
        }

        @Override
        public <T> void writeMap(Schema schema, T mapState, int size, BiConsumer<T, MapSerializer> consumer) {
            // ignore
        }

        @Override
        public void writeBoolean(Schema schema, boolean value) {
            // ignore
        }

        @Override
        public void writeByte(Schema schema, byte value) {
            // ignore
        }

        @Override
        public void writeShort(Schema schema, short value) {
            // ignore
        }

        @Override
        public void writeInteger(Schema schema, int value) {
            // ignore
        }

        @Override
        public void writeLong(Schema schema, long value) {
            // ignore
        }

        @Override
        public void writeFloat(Schema schema, float value) {
            // ignore
        }

        @Override
        public void writeDouble(Schema schema, double value) {
            // ignore
        }

        @Override
        public void writeBigInteger(Schema schema, BigInteger value) {
            // ignore
        }

        @Override
        public void writeBigDecimal(Schema schema, BigDecimal value) {
            // ignore
        }

        @Override
        public void writeBlob(Schema schema, ByteBuffer value) {
            // ignore
        }

        @Override
        public void writeTimestamp(Schema schema, Instant value) {
            // ignore
        }

        @Override
        public void writeDocument(Schema schema, Document value) {
            // ignore
        }

        @Override
        public void writeNull(Schema schema) {
            // ignore
        }
    }
}
