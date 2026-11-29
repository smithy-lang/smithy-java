/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.Objects;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableStruct;

/**
 * An operation of a {@link Service} bound to its handler.
 */
public final class Operation<I extends SerializableStruct, O extends SerializableStruct> {
    private final String name;
    private final OperationHandler<I, O> handler;
    private final ApiOperation<I, O> apiOperation;
    private final Service service;

    private Operation(String name, OperationHandler<I, O> handler, ApiOperation<I, O> apiOperation, Service service) {
        this.name = Objects.requireNonNull(name, "name");
        this.handler = Objects.requireNonNull(handler, "handler");
        this.apiOperation = Objects.requireNonNull(apiOperation, "apiOperation");
        this.service = Objects.requireNonNull(service, "service");
    }

    /**
     * @param name unqualified operation name
     * @param handler implementation
     * @param apiOperation operation model
     * @param service the service that owns the operation
     */
    public static <I extends SerializableStruct, O extends SerializableStruct> Operation<I, O> of(
            String name,
            OperationHandler<I, O> handler,
            ApiOperation<I, O> apiOperation,
            Service service
    ) {
        return new Operation<>(name, handler, apiOperation, service);
    }

    /** Unqualified operation name. */
    public String name() {
        return name;
    }

    public OperationHandler<I, O> handler() {
        return handler;
    }

    public ApiOperation<I, O> getApiOperation() {
        return apiOperation;
    }

    public Service getOwningService() {
        return service;
    }

    @Override
    public String toString() {
        return "Operation{" + apiOperation.schema().id() + '}';
    }
}
