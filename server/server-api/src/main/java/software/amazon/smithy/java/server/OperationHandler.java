/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import software.amazon.smithy.java.core.schema.SerializableStruct;

/**
 * The implementation of one operation.
 *
 * <p>Handlers are plain blocking code. The server calls them on a virtual thread, so a handler may block on I/O.
 * A handler signals a modeled error by throwing it; any other throwable is reported to the caller as an internal
 * failure without detail.
 *
 * @param <I> input shape
 * @param <O> output shape
 */
@FunctionalInterface
public interface OperationHandler<I extends SerializableStruct, O extends SerializableStruct> {
    O handle(I input, RequestContext context);
}
