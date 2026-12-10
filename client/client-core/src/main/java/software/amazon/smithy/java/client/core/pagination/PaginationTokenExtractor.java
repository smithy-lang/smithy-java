/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.core.pagination;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.document.Document;

/**
 * Extracts pagination values from the output shape of an operation call based on provided paths.
 *
 * <p> Paths are a series of identifiers separated by dots (.) where each identifier represents a member name in a
 * structure.
 */
final class PaginationTokenExtractor {
    private final List<Schema> tokenPathSchemas;
    private final List<Schema> itemsPathSchemas;

    PaginationTokenExtractor(Schema outputSchema, String tokenPath, String itemPath) {
        this.tokenPathSchemas = getPathSchemas(outputSchema, tokenPath);
        this.itemsPathSchemas = getPathSchemas(outputSchema, itemPath);
    }

    private static List<Schema> getPathSchemas(Schema outputSchema, String path) {
        List<Schema> pathSchemas = new ArrayList<>();
        if (path == null || path.isEmpty()) {
            return pathSchemas;
        }
        Schema currentSchema = outputSchema;
        for (var component : path.split("\\.")) {
            currentSchema = currentSchema.member(component);
            pathSchemas.add(currentSchema);
        }
        return pathSchemas;
    }

    <O extends SerializableStruct> Result extract(O outputShape) {
        String token = getValueForPath(tokenPathSchemas, outputShape);
        var items = getValueForPath(itemsPathSchemas, outputShape);
        int totalItems = 0;
        if (items != null) {
            switch (items) {
                case Collection<?> ic -> totalItems = ic.size();
                case Map<?, ?> im -> totalItems = im.size();
                case Document doc -> totalItems = doc.size();
                default -> {
                }
            }
        }
        return new Result(token, totalItems);
    }

    @SuppressWarnings("unchecked")
    private static <T, O extends SerializableStruct> T getValueForPath(List<Schema> schemaPath, O outputShape) {
        if (schemaPath.isEmpty()) {
            return null;
        }
        Object current = outputShape;
        for (var schema : schemaPath) {
            current = switch (current) {
                case SerializableStruct struct -> struct.getMemberValue(schema);
                // Document-based shapes, like those used by dynamic clients, return nested structures as maps.
                case Map<?, ?> map -> map.get(schema.memberName());
                case null, default -> null;
            };
            if (current == null) {
                return null;
            }
        }
        return (T) current;
    }

    record Result(String token, int totalItems) {}
}
