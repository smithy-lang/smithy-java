/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * A wire protocol on the server side.
 *
 * <p>One instance serves every operation of every service that enables the protocol. It is created with the
 * {@linkplain OperationPlan plans} of those operations and builds its routing from them, so routing a request
 * returns the plan directly.
 *
 * <p>Implementations are shared by all request threads and must be thread-safe.
 */
public interface ServerProtocol {

    ShapeId id();

    /**
     * Decides from the request head whether the request is in this protocol. Protocols are asked in a fixed order
     * of precedence and the first to claim a request owns it: it routes it and renders every error after the claim.
     *
     * <p>A protocol with an explicit marker (a header) claims on the marker. A protocol without one (REST) claims
     * a request it can route, and may keep what it learned in {@link ServerCall#routeState}.
     */
    boolean claim(ServerCall call);

    /**
     * Finds the operation a claimed request is for.
     *
     * @return the plan, or null if the request names no known operation
     */
    OperationPlan<?, ?> route(ServerCall call);

    /**
     * Deserializes the operation input from the request. Failures to parse are thrown as
     * {@link software.amazon.smithy.java.core.serde.SerializationException}.
     */
    <I extends SerializableStruct> I deserializeInput(OperationPlan<I, ?> plan, ServerCall call);

    /** Serializes the output into the call's response with {@link ServerCall#response}. */
    <O extends SerializableStruct> void serializeOutput(OperationPlan<?, O> plan, ServerCall call, O output);

    /**
     * Serializes an error into the call's response.
     *
     * @param plan the operation's plan, or null if the request was claimed but not routed
     * @param error a modeled error of the operation or service, or a framework error
     */
    void serializeError(OperationPlan<?, ?> plan, ServerCall call, ModeledException error);
}
