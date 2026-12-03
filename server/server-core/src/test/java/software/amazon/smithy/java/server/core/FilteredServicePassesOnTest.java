/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.server.ModelFeature;
import software.amazon.smithy.java.server.core.PipelineFixtures.MockService;
import software.amazon.smithy.model.shapes.ShapeId;

/** A service that wraps another passes on what the other's model and its code generation said. */
class FilteredServicePassesOnTest {

    private static ShapeId id(String name) {
        return ShapeId.from("test.mock#" + name);
    }

    @Test
    void theFeaturesTheModelDeclaresArePassedOnForTheOperationsThatAreKept() {
        var trait = ShapeId.from("example#rateLimit");
        var onService = new ModelFeature("example.features#rateLimit",
                trait,
                id("Shop"),
                Document.of(1),
                List.of(id("GetMenu"), id("GetOrder")));
        var onOperation = new ModelFeature("example.features#rateLimit",
                trait,
                id("CreateOrder"),
                Document.of(2),
                List.of(id("CreateOrder")));
        var delegate = new MockService("Shop", "GetMenu", "GetOrder", "CreateOrder") {
            @Override
            public List<ModelFeature> modelFeatures() {
                return List.of(onService, onOperation);
            }

            @Override
            public String policyId() {
                return "example.standard";
            }
        };
        var filtered = new FilteredService(delegate, operation -> operation.schema().id().getName().equals("GetMenu"));
        assertThat(filtered.modelFeatures()).hasSize(2);
        assertThat(filtered.modelFeatures().get(0).operations()).containsExactly(id("GetMenu"));
        assertThat(filtered.modelFeatures().get(0).value()).isSameAs(onService.value());
        // Its operations are all filtered out: it is passed on without any, and a server makes nothing of it.
        assertThat(filtered.modelFeatures().get(1).shape()).isEqualTo(id("CreateOrder"));
        assertThat(filtered.modelFeatures().get(1).operations()).isEmpty();
        // The policy the service was generated for is not something a filter can take away.
        assertThat(filtered.policyId()).isEqualTo("example.standard");
        assertThat(new FilteredService(delegate, operation -> false).policyId()).isEqualTo("example.standard");
    }
}
