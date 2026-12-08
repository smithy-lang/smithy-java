/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.json;

import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.java.core.serde.SpecificShapeSerializer;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.utils.SmithyInternalApi;

/**
 * Restores the shape of a {@code @discriminated} union that was captured as a typed {@link Document}.
 *
 * <p>A document made from a union stores its set member as a nested document, so serializing its members writes
 * that value as a document and the member schema is lost. The discriminated encoding needs the member schema, to
 * choose the discriminator value, and the variant's own members.
 */
@SmithyInternalApi
public final class DiscriminatedUnionDocuments {

    private DiscriminatedUnionDocuments() {}

    /**
     * Returns a struct that writes the union's set member the way a generated union does, as a
     * {@code writeStruct} call with the member schema, or the given struct if it is not a document.
     *
     * @param unionSchema the schema of the discriminated union, resolved to the union shape rather than a member
     * @param struct the struct passed to {@code writeStruct} for the union
     * @return a struct whose members can be written to a discriminated union writer
     */
    public static SerializableStruct restoreMembers(Schema unionSchema, SerializableStruct struct) {
        if (!(struct instanceof Document document)) {
            return struct;
        }
        var names = document.getMemberNames();
        if (names.isEmpty()) {
            // Nothing to write; the serializer reports the union as having no known member.
            return struct;
        }
        if (names.size() > 1) {
            throw new SerializationException("Cannot serialize discriminated union " + unionSchema.id()
                    + ": only one member of a union can be set");
        }
        String name = names.iterator().next();
        Schema variant = unionSchema.member(name);
        if (variant == null) {
            return new EmptyUnion(struct);
        }
        Document value = document.getMember(name);
        return new RestoredUnion(struct, variant, value);
    }

    private record EmptyUnion(SerializableStruct original) implements SerializableStruct {
        @Override
        public Schema schema() {
            return original.schema();
        }

        @Override
        public void serializeMembers(ShapeSerializer serializer) {}

        @Override
        public <T> T getMemberValue(Schema member) {
            return original.getMemberValue(member);
        }
    }

    private record RestoredUnion(SerializableStruct original, Schema variant, Document value)
            implements SerializableStruct {
        @Override
        public Schema schema() {
            return original.schema();
        }

        @Override
        public void serializeMembers(ShapeSerializer serializer) {
            value.serializeContents(new SpecificShapeSerializer() {
                @Override
                public void writeStruct(Schema schema, SerializableStruct struct) {
                    serializer.writeStruct(variant, struct);
                }
            });
        }

        @Override
        public <T> T getMemberValue(Schema member) {
            return original.getMemberValue(member);
        }
    }
}
