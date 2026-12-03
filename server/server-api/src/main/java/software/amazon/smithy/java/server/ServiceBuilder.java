/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SchemaIndex;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Builds a {@link Service} from a model and one handler per operation. Generated service builders delegate to this.
 */
public final class ServiceBuilder {

    private final Schema schema;
    private final TypeRegistry typeRegistry;
    private final SchemaIndex schemaIndex;
    private final Map<String, Binding<?, ?>> bindings = new LinkedHashMap<>();
    private Set<ShapeId> protocols = Set.of();
    private final List<ModelFeature> modelFeatures = new ArrayList<>();
    private String policyId;

    ServiceBuilder(Schema schema, TypeRegistry typeRegistry, SchemaIndex schemaIndex) {
        this.schema = Objects.requireNonNull(schema, "schema");
        this.typeRegistry = Objects.requireNonNull(typeRegistry, "typeRegistry");
        this.schemaIndex = Objects.requireNonNull(schemaIndex, "schemaIndex");
    }

    /**
     * Binds a handler to an operation, replacing any earlier binding for the same operation.
     */
    public <I extends SerializableStruct, O extends SerializableStruct> ServiceBuilder operation(
            ApiOperation<I, O> operation,
            OperationHandler<I, O> handler
    ) {
        Objects.requireNonNull(handler, "handler");
        bindings.put(operation.schema().id().getName(), new Binding<>(operation, handler));
        return this;
    }

    /** Sets the protocols the service's model declares. */
    public ServiceBuilder protocols(ShapeId... protocols) {
        this.protocols = Set.of(protocols);
        return this;
    }

    /** Adds a feature that the service's model declares. Generated services call this for each. */
    public ServiceBuilder modelFeature(ModelFeature feature) {
        modelFeatures.add(Objects.requireNonNull(feature, "feature"));
        return this;
    }

    /** States the id of the policy the service was generated for. Generated services call this. */
    public ServiceBuilder policy(String policyId) {
        this.policyId = Objects.requireNonNull(policyId, "policyId");
        return this;
    }

    public Service build() {
        return new BuiltService(this);
    }

    private record Binding<I extends SerializableStruct, O extends SerializableStruct>(
            ApiOperation<I, O> operation,
            OperationHandler<I, O> handler) {
        Operation<I, O> bind(String name, Service service) {
            return Operation.of(name, handler, operation, service);
        }
    }

    private static final class BuiltService implements Service {
        private final Schema schema;
        private final TypeRegistry typeRegistry;
        private final SchemaIndex schemaIndex;
        private final Map<String, Operation<?, ?>> byName;
        private final List<Operation<?, ?>> all;
        private final Set<ShapeId> protocols;
        private final List<ModelFeature> modelFeatures;
        private final String policyId;

        BuiltService(ServiceBuilder builder) {
            this.schema = builder.schema;
            this.typeRegistry = builder.typeRegistry;
            this.schemaIndex = builder.schemaIndex;
            this.protocols = builder.protocols;
            this.modelFeatures = List.copyOf(builder.modelFeatures);
            this.policyId = builder.policyId;
            Map<String, Operation<?, ?>> operations = new LinkedHashMap<>();
            for (var entry : builder.bindings.entrySet()) {
                operations.put(entry.getKey(), entry.getValue().bind(entry.getKey(), this));
            }
            this.byName = Map.copyOf(operations);
            this.all = List.copyOf(new ArrayList<>(operations.values()));
        }

        @Override
        @SuppressWarnings("unchecked")
        public <I extends SerializableStruct, O extends SerializableStruct> Operation<I, O> getOperation(
                String operationName
        ) {
            var operation = byName.get(operationName);
            if (operation == null) {
                throw new IllegalArgumentException(
                        "Service " + schema.id() + " has no operation named " + operationName);
            }
            return (Operation<I, O>) operation;
        }

        @Override
        public List<Operation<? extends SerializableStruct, ? extends SerializableStruct>> getAllOperations() {
            return all;
        }

        @Override
        public Schema schema() {
            return schema;
        }

        @Override
        public TypeRegistry typeRegistry() {
            return typeRegistry;
        }

        @Override
        public SchemaIndex schemaIndex() {
            return schemaIndex;
        }

        @Override
        public Set<ShapeId> protocols() {
            return protocols;
        }

        @Override
        public List<ModelFeature> modelFeatures() {
            return modelFeatures;
        }

        @Override
        public String policyId() {
            return policyId;
        }

        @Override
        public String toString() {
            return "Service{" + schema.id() + '}';
        }
    }
}
