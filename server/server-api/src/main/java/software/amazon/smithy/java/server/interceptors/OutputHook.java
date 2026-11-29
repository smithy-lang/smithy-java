/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.interceptors;

import java.util.Objects;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.server.RequestContext;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Hook data available once the request has an outcome: the handler's output, or the error that ended the request.
 */
public sealed class OutputHook<I extends SerializableStruct, O extends SerializableStruct, RequestT>
        extends InputHook<I, O, RequestT> permits ResponseHook {

    private final Outcome<O> outcome;

    public OutputHook(
            RequestContext context,
            RequestT request,
            ApiOperation<I, O> operation,
            ShapeId protocol,
            I input,
            Outcome<O> outcome
    ) {
        super(context, request, operation, protocol, input);
        this.outcome = Objects.requireNonNull(outcome, "outcome");
    }

    public Outcome<O> outcome() {
        return outcome;
    }

    /** @return the output, or null if the request failed. */
    public O output() {
        return outcome.output();
    }

    /** @return the error, or null if the request succeeded. */
    public Throwable error() {
        return outcome.error();
    }

    public OutputHook<I, O, RequestT> withOutcome(Outcome<O> outcome) {
        return outcome == this.outcome
                ? this
                : new OutputHook<>(context(), request(), operation(), protocol(), input(), outcome);
    }

    @SuppressWarnings("unchecked")
    public O asOutputType(SerializableStruct output) {
        return (O) output;
    }
}
