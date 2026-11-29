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
 * Hook data available once the input has been deserialized.
 *
 * <p>In hooks that run after a failure, the input is null if the failure happened before or during
 * deserialization.
 */
public sealed class InputHook<I extends SerializableStruct, O extends SerializableStruct, RequestT>
        extends OperationRequestHook<I, O, RequestT> permits OutputHook {

    private final I input;

    public InputHook(
            RequestContext context,
            RequestT request,
            ApiOperation<I, O> operation,
            ShapeId protocol,
            I input
    ) {
        super(context, request, operation, protocol);
        this.input = input;
    }

    public I input() {
        return input;
    }

    public InputHook<I, O, RequestT> withInput(I input) {
        return input == this.input ? this : new InputHook<>(context(), request(), operation(), protocol(), input);
    }

    @SuppressWarnings("unchecked")
    public I asInputType(SerializableStruct input) {
        return (I) input;
    }
}
