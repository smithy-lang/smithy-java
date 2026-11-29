/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.interceptors;

import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.server.RequestContext;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * An immutable snapshot of a finished request, given to {@code readAfterExecution}.
 *
 * <p>It holds no view of request or response buffers: by the time this hook runs they have been released.
 *
 * @param context the request's context
 * @param operation the operation, or null if the request was never routed
 * @param protocol the protocol that claimed the request, or null if none did
 * @param statusCode the transport status sent, or 0 if no response was committed
 * @param error the error that ended the request, or null if it succeeded
 * @param responseComplete whether the whole response was handed to the transport
 */
public record CompletionHook(
        RequestContext context,
        ApiOperation<?, ?> operation,
        ShapeId protocol,
        int statusCode,
        Throwable error,
        boolean responseComplete) {}
