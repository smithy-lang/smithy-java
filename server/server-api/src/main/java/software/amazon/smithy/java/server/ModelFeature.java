/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.List;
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
}
