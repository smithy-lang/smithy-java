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
 * Hook data available once the response has been serialized: adds the transport response.
 *
 * @param <ResponseT> transport response type, such as an HTTP response
 */
public final class ResponseHook<I extends SerializableStruct, O extends SerializableStruct, RequestT, ResponseT>
        extends OutputHook<I, O, RequestT> {

    private final ResponseT response;

    public ResponseHook(
            RequestContext context,
            RequestT request,
            ApiOperation<I, O> operation,
            ShapeId protocol,
            I input,
            Outcome<O> outcome,
            ResponseT response
    ) {
        super(context, request, operation, protocol, input, outcome);
        this.response = response;
    }

    /** The transport response. */
    public ResponseT response() {
        return response;
    }

    public ResponseHook<I, O, RequestT, ResponseT> withResponse(ResponseT response) {
        return response == this.response
                ? this
                : new ResponseHook<>(context(), request(), operation(), protocol(), input(), outcome(), response);
    }

    /**
     * @return the response, or null if it is not of the given type.
     */
    public <R> R mapResponse(Class<R> type) {
        return type.isInstance(response) ? type.cast(response) : null;
    }

    @SuppressWarnings("unchecked")
    public ResponseT asResponseType(Object response) {
        return (ResponseT) response;
    }
}
