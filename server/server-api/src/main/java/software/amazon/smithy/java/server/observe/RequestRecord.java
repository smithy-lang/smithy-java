/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.observe;

import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.server.RequestContext;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * One record per finished request: what was called, how it ended and where the time went.
 *
 * <p>Durations are in nanoseconds. A phase that did not run is 0.
 *
 * @param context the request's context
 * @param operation the operation, or null if the request was never routed
 * @param protocol the protocol that claimed the request, or null
 * @param outcome how the request ended
 * @param error the error, or null on success
 * @param statusCode the transport status sent, or 0 if none
 * @param routingNanos protocol claim and routing
 * @param authenticationNanos authentication
 * @param deserializationNanos deserialization and validation
 * @param handlerNanos the handler and the interceptors wrapped around it
 * @param serializationNanos serialization
 * @param transmitNanos handing the response to the transport
 * @param totalNanos from the start of the exchange to its end
 */
public record RequestRecord(
        RequestContext context,
        ApiOperation<?, ?> operation,
        ShapeId protocol,
        RequestOutcome outcome,
        Throwable error,
        int statusCode,
        long routingNanos,
        long authenticationNanos,
        long deserializationNanos,
        long handlerNanos,
        long serializationNanos,
        long transmitNanos,
        long totalNanos) {}
