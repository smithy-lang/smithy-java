/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * A feature that a service's model declares, by a trait on the service, on one of its resources or on one of its
 * operations. Code generation writes these into the generated service, so that what the model asks for does not
 * depend on what is on the classpath when the server runs: only the plugin that provides the feature is looked
 * up there, and a missing one is an error.
 *
 * @param feature the feature's id
 * @param trait the trait that declared it
 * @param shape the service, resource or operation that carries the trait
 * @param value the trait's value, as written in the model
 * @param operations the operations of the service this declaration applies to: those that carry the trait or
 *        inherit it and have no closer declaration of the same feature
 */
public record ModelFeature(String feature, ShapeId trait, ShapeId shape, Document value, List<ShapeId> operations) {
    public ModelFeature {
        Objects.requireNonNull(feature, "feature");
        Objects.requireNonNull(trait, "trait");
        Objects.requireNonNull(shape, "shape");
        Objects.requireNonNull(value, "value");
        operations = List.copyOf(operations);
    }

    /**
     * A document for an object of a trait's value: member names each followed by the member's value, where a
     * value may be null, as a member written {@code null} in the model is. For generated code.
     */
    public static Document object(Object... namesAndValues) {
        Map<String, Document> members = new LinkedHashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            members.put((String) namesAndValues[i], (Document) namesAndValues[i + 1]);
        }
        return Document.of(Collections.unmodifiableMap(members));
    }

    /** A document for a list of a trait's value, whose elements may be null. For generated code. */
    public static Document list(Document... elements) {
        return Document.of(Collections.unmodifiableList(Arrays.asList(elements)));
    }
}
