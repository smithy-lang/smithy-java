/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.codegen.server.generators;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import software.amazon.smithy.codegen.core.CodegenException;
import software.amazon.smithy.java.codegen.CodeGenerationContext;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.knowledge.BottomUpIndex;
import software.amazon.smithy.model.knowledge.TopDownIndex;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.shapes.ServiceShape;
import software.amazon.smithy.model.shapes.Shape;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.utils.StringUtils;

/**
 * The server features a service's model declares: for each trait that is mapped to a feature, one declaration
 * for each shape of the service that carries the trait, with the operations it applies to.
 *
 * <p>Which traits declare which features comes from three places, all of them inputs of the build and none of
 * them the classpath the server later runs with: the meta-trait {@code smithy.java.server#feature} on a trait's
 * definition, the {@code featureTraits} setting, and code generation integrations. For each operation the
 * closest declaration wins: the trait on the operation itself, else on the resource it is bound to and that
 * resource's parents, nearest first, else on the service.
 */
final class ModelFeatures {

    static final ShapeId META_TRAIT = ShapeId.from("smithy.java.server#feature");

    /**
     * One declaration, as the generated service carries it.
     *
     * @param operations the operations it applies to, sorted
     */
    record Declaration(String feature, ShapeId trait, ShapeId shape, Node value, List<ShapeId> operations) {}

    private ModelFeatures() {}

    /**
     * Every trait that declares a feature, by trait id, with the feature's id.
     *
     * @throws CodegenException if one trait is mapped to two different features
     */
    static Map<ShapeId, String> mappings(CodeGenerationContext context) {
        Map<ShapeId, String> features = new TreeMap<>();
        Map<ShapeId, String> origins = new TreeMap<>();
        var model = context.model();
        for (var definition : model.getShapesWithTrait(META_TRAIT)) {
            var value = definition.findTrait(META_TRAIT).orElseThrow().toNode().expectObjectNode();
            add(features,
                    origins,
                    definition.getId(),
                    value.expectStringMember("id").getValue(),
                    "@" + META_TRAIT + " on the definition of " + definition.getId());
        }
        for (var entry : context.settings().featureTraits().entrySet()) {
            add(features, origins, entry.getKey(), entry.getValue(), "the featureTraits setting");
        }
        // Integrations in the order of their class names: the order they were found in decides nothing.
        var integrations = new ArrayList<>(context.integrations());
        integrations.sort(Comparator.comparing(integration -> integration.getClass().getName()));
        for (var integration : integrations) {
            for (var entry : new TreeMap<>(integration.serverFeatureTraits()).entrySet()) {
                add(features,
                        origins,
                        entry.getKey(),
                        entry.getValue(),
                        "integration " + integration.getClass().getName());
            }
        }
        return features;
    }

    private static void add(
            Map<ShapeId, String> features,
            Map<ShapeId, String> origins,
            ShapeId trait,
            String feature,
            String origin
    ) {
        var known = features.putIfAbsent(trait, feature);
        if (known != null && !known.equals(feature)) {
            throw new CodegenException("Trait " + trait + " is mapped to two server features: " + known + " by "
                    + origins.get(trait) + ", and " + feature + " by " + origin
                    + ". A trait declares one feature: remove one of the mappings.");
        }
        origins.putIfAbsent(trait, origin);
    }

    /**
     * The id of the policy the generated service states, or null: what the {@code policy} setting and the
     * integrations say, which must agree.
     *
     * @throws CodegenException if two different ids are stated
     */
    static String policy(CodeGenerationContext context) {
        String id = context.settings().policy();
        String origin = "the policy setting";
        var integrations = new ArrayList<>(context.integrations());
        integrations.sort(Comparator.comparing(integration -> integration.getClass().getName()));
        for (var integration : integrations) {
            String stated = integration.serverPolicy();
            if (stated == null) {
                continue;
            }
            String by = "integration " + integration.getClass().getName();
            if (id != null && !id.equals(stated)) {
                throw new CodegenException("Two different server policies are stated for the generated service: "
                        + id + " by " + origin + ", and " + stated + " by " + by
                        + ". A service is generated for one policy: remove one of the statements.");
            }
            if (id == null) {
                id = stated;
                origin = by;
            }
        }
        return id;
    }

    /** The declarations of one service, sorted by feature and then by the shape that carries the trait. */
    static List<Declaration> of(Model model, ServiceShape service, Map<ShapeId, String> mappings) {
        var declarations = new ArrayList<Declaration>();
        if (mappings.isEmpty()) {
            return declarations;
        }
        var topDown = TopDownIndex.of(model);
        var bottomUp = BottomUpIndex.of(model);
        var operations = new ArrayList<>(topDown.getContainedOperations(service));
        operations.sort(Comparator.comparing(Shape::getId));
        for (var mapping : mappings.entrySet()) {
            var trait = mapping.getKey();
            // Every shape of the service that carries the trait, each with the operations it is closest to.
            Map<ShapeId, List<ShapeId>> carriers = new TreeMap<>();
            Map<ShapeId, Node> values = new TreeMap<>();
            var shapes = new ArrayList<Shape>();
            shapes.add(service);
            shapes.addAll(topDown.getContainedResources(service));
            shapes.addAll(operations);
            for (var shape : shapes) {
                shape.findTrait(trait).ifPresent(value -> {
                    carriers.put(shape.getId(), new ArrayList<>());
                    values.put(shape.getId(), value.toNode());
                });
            }
            if (carriers.isEmpty()) {
                continue;
            }
            for (var operation : operations) {
                ShapeId closest = null;
                if (carriers.containsKey(operation.getId())) {
                    closest = operation.getId();
                } else {
                    // The resources the operation is bound through, nearest first, and the service last.
                    for (var entity : bottomUp.getAllParents(service, operation)) {
                        if (carriers.containsKey(entity.getId())) {
                            closest = entity.getId();
                            break;
                        }
                    }
                }
                if (closest != null) {
                    carriers.get(closest).add(operation.getId());
                }
            }
            for (var carrier : carriers.entrySet()) {
                declarations.add(new Declaration(mapping.getValue(),
                        trait,
                        carrier.getKey(),
                        values.get(carrier.getKey()),
                        carrier.getValue()));
            }
        }
        declarations.sort(Comparator.comparing(Declaration::feature).thenComparing(Declaration::shape));
        return declarations;
    }

    /**
     * A Java expression for a trait's value as a {@code Document}, with nothing of the value lost: a number keeps
     * its magnitude and its precision, and a null stays where it was written.
     */
    static String document(Node node) {
        String document = "software.amazon.smithy.java.core.serde.document.Document";
        String feature = "software.amazon.smithy.java.server.ModelFeature";
        if (node.isObjectNode()) {
            var arguments = new ArrayList<String>();
            for (var member : new TreeMap<>(node.expectObjectNode().getStringMap()).entrySet()) {
                arguments.add(StringUtils.escapeJavaString(member.getKey(), ""));
                arguments.add(member.getValue().isNullNode() ? "null" : document(member.getValue()));
            }
            return feature + ".object(" + String.join(", ", arguments) + ")";
        }
        if (node.isArrayNode()) {
            var elements = new ArrayList<String>();
            for (var element : node.expectArrayNode().getElements()) {
                elements.add(element.isNullNode() ? "(" + document + ") null" : document(element));
            }
            return feature + ".list(" + String.join(", ", elements) + ")";
        }
        if (node.isStringNode()) {
            return document + ".of(" + StringUtils.escapeJavaString(node.expectStringNode().getValue(), "") + ")";
        }
        if (node.isBooleanNode()) {
            return document + ".of(" + node.expectBooleanNode().getValue() + ")";
        }
        if (node.isNumberNode()) {
            var number = node.expectNumberNode();
            var exact = number.asBigDecimal()
                    .orElseThrow(() -> new CodegenException(
                            "A trait's value has a number that is not finite: " + number.getValue()));
            if (exact.signum() == 0 || exact.stripTrailingZeros().scale() <= 0) {
                var whole = exact.toBigIntegerExact();
                if (whole.bitLength() < Integer.SIZE) {
                    // An integer document where it fits, as a model's integer is; a long where it does not.
                    return document + ".of(" + whole + ")";
                }
                if (whole.bitLength() < Long.SIZE) {
                    return document + ".of(" + whole + "L)";
                }
                return document + ".of(new java.math.BigInteger(\"" + whole + "\"))";
            }
            double approximate = exact.doubleValue();
            if (!Double.isInfinite(approximate) && new BigDecimal(approximate).compareTo(exact) == 0) {
                return document + ".of(" + approximate + "d)";
            }
            return document + ".of(new java.math.BigDecimal(\"" + exact + "\"))";
        }
        // A trait's own value is never null: an annotation trait's is an empty object.
        throw new CodegenException("A trait's value is null");
    }
}
