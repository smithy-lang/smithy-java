/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.List;
import java.util.Set;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SchemaIndex;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * A service: its model and a handler for each operation.
 *
 * <p>Generated services are created from a generated interface or builder. {@link #builder} creates one by hand.
 */
public interface Service {

    /**
     * Returns {@link Operation} for a given unqualified operation name.
     *
     * @param operationName Unqualified operation name.
     * @return {@link Operation}
     * @throws IllegalArgumentException if the service has no such operation
     */
    <I extends SerializableStruct, O extends SerializableStruct> Operation<I, O> getOperation(String operationName);

    List<Operation<? extends SerializableStruct, ? extends SerializableStruct>> getAllOperations();

    Schema schema();

    TypeRegistry typeRegistry();

    SchemaIndex schemaIndex();

    /**
     * The ids of the protocol traits on the service's model, such as {@code smithy.protocols#rpcv2Cbor}. A server
     * enables these protocols for the service when it has an implementation of them.
     */
    default Set<ShapeId> protocols() {
        return Set.of();
    }

    /**
     * The id of the policy this service was generated for, or null. A server that hosts the service runs under
     * that policy, which must then be present; a service that wraps another passes the id on.
     */
    default String policyId() {
        return null;
    }

    /**
     * The features this service's model declares. Generated; empty for a service without any. A service that
     * wraps another passes them on, keeping for each only the operations it keeps.
     */
    default List<ModelFeature> modelFeatures() {
        return List.of();
    }

    /**
     * Creates a builder for a service with the given model.
     *
     * @param schema service schema, carrying the service's traits
     * @param typeRegistry registry of the service's implicit errors
     * @param schemaIndex index of the service's schemas
     */
    static ServiceBuilder builder(Schema schema, TypeRegistry typeRegistry, SchemaIndex schemaIndex) {
        return new ServiceBuilder(schema, typeRegistry, schemaIndex);
    }
}
