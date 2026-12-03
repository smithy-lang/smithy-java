/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.codegen.server.generators;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Map;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.shapes.ServiceShape;
import software.amazon.smithy.model.shapes.ShapeId;

class ModelFeaturesTest {

    private static final String MODEL = """
            $version: "2.0"
            namespace example

            @trait(selector: ":is(service, resource, operation)")
            structure rateLimit {
                @required
                requestsPerSecond: Integer
            }

            @rateLimit(requestsPerSecond: 200)
            service CoffeeShop {
                operations: [GetMenu, CreateOrder]
                resources: [Order]
            }

            operation GetMenu {}

            @rateLimit(requestsPerSecond: 20)
            operation CreateOrder {}

            @rateLimit(requestsPerSecond: 50)
            resource Order {
                identifiers: { id: String }
                read: GetOrder
                operations: [CancelOrder]
                resources: [Item]
            }

            @readonly
            operation GetOrder {
                input := { @required id: String }
            }

            @rateLimit(requestsPerSecond: 5)
            operation CancelOrder {
                input := { @required id: String }
            }

            resource Item {
                identifiers: { id: String, item: String }
                read: GetItem
            }

            @readonly
            operation GetItem {
                input := { @required id: String, @required item: String }
            }

            service Plain {
                operations: [Ping]
            }

            @rateLimit(requestsPerSecond: 1)
            operation Ping {}
            """;

    private static final Map<ShapeId, String> MAPPING =
            Map.of(ShapeId.from("example#rateLimit"), "example.features#rateLimit");

    private static Model model() {
        return Model.assembler().addUnparsedModel("test.smithy", MODEL).assemble().unwrap();
    }

    @Test
    void theClosestDeclarationWinsForEachOperation() {
        var model = model();
        var service = model.expectShape(ShapeId.from("example#CoffeeShop"), ServiceShape.class);
        var declarations = ModelFeatures.of(model, service, MAPPING);
        // One for each shape that carries the trait, sorted by the shape.
        assertThat(declarations).extracting(d -> d.shape().getName() + " " + d.operations()
                .stream()
                .map(ShapeId::getName)
                .toList())
                .containsExactly(
                        "CancelOrder [CancelOrder]",
                        "CoffeeShop [GetMenu]",
                        "CreateOrder [CreateOrder]",
                        // A resource's declaration reaches the operations of the resources inside it.
                        "Order [GetItem, GetOrder]");
        assertThat(declarations.get(1).value().expectObjectNode().expectNumberMember("requestsPerSecond").getValue())
                .isEqualTo(200L);
        assertThat(declarations).allMatch(d -> d.feature().equals("example.features#rateLimit"));
    }

    @Test
    void aShapeWhoseOperationsAllHaveCloserDeclarationsKeepsItsDeclarationWithoutOperations() {
        var model = model();
        var plain = model.expectShape(ShapeId.from("example#Plain"), ServiceShape.class);
        // The trait is on the operation only.
        assertThat(ModelFeatures.of(model, plain, MAPPING)).extracting(d -> d.shape().getName())
                .containsExactly("Ping");
        // A trait that is mapped by nobody declares nothing.
        assertThat(ModelFeatures.of(model, plain, Map.of())).isEmpty();
    }

    @Test
    void aTraitsValueBecomesADocumentExpression() {
        String document = "software.amazon.smithy.java.core.serde.document.Document";
        assertThat(ModelFeatures.document(Node.from(5))).isEqualTo(document + ".of(5)");
        assertThat(ModelFeatures.document(Node.from(5_000_000_000L))).isEqualTo(document + ".of(5000000000L)");
        assertThat(ModelFeatures.document(Node.from(1.5))).isEqualTo(document + ".of(1.5d)");
        assertThat(ModelFeatures.document(Node.from(true))).isEqualTo(document + ".of(true)");
        assertThat(ModelFeatures.document(Node.from("a\"b"))).isEqualTo(document + ".of(\"a\\\"b\")");
        String feature = "software.amazon.smithy.java.server.ModelFeature";
        assertThat(ModelFeatures.document(Node.objectNode().withMember("b", 1).withMember("a", Node.fromStrings("x"))))
                .isEqualTo(feature + ".object(\"a\", " + feature + ".list(" + document + ".of(\"x\")), \"b\", "
                        + document + ".of(1))");
        // Nothing of a value is lost: numbers beyond a long or a double, and nulls where they were written.
        assertThat(ModelFeatures.document(Node.from(new BigInteger("9223372036854775808"))))
                .isEqualTo(document + ".of(new java.math.BigInteger(\"9223372036854775808\"))");
        assertThat(ModelFeatures.document(Node.from(new BigDecimal("0.1234567890123456789012345"))))
                .isEqualTo(document + ".of(new java.math.BigDecimal(\"0.1234567890123456789012345\"))");
        assertThat(ModelFeatures.document(Node.from(new BigDecimal("1e400"))))
                .isEqualTo(document + ".of(new java.math.BigInteger(\"1" + "0".repeat(400) + "\"))");
        assertThat(ModelFeatures.document(Node.objectNode()
                .withMember("mode", Node.nullNode())
                .withMember("items", Node.fromNodes(Node.nullNode()))))
                .isEqualTo(
                        feature + ".object(\"items\", " + feature + ".list((" + document + ") null), \"mode\", null)");
        assertThat(ModelFeatures.document(Node.objectNode())).isEqualTo(feature + ".object()");
    }
}
