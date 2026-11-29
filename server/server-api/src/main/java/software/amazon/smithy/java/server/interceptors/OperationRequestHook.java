/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.interceptors;

import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.server.RequestContext;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Hook data available once a request has been routed: adds the operation and the protocol that claimed the request.
 *
 * <p>In hooks that run after a failure, the operation and protocol are null if the failure happened before or
 * during routing.
 */
public sealed class OperationRequestHook<I extends SerializableStruct, O extends SerializableStruct, RequestT>
        extends RequestHook<RequestT> permits InputHook {

    private final ApiOperation<I, O> operation;
    private final ShapeId protocol;

    public OperationRequestHook(
            RequestContext context,
            RequestT request,
            ApiOperation<I, O> operation,
            ShapeId protocol
    ) {
        super(context, request);
        this.operation = operation;
        this.protocol = protocol;
    }

    public ApiOperation<I, O> operation() {
        return operation;
    }

    /** The id of the protocol that claimed the request. */
    public ShapeId protocol() {
        return protocol;
    }
}
