/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.time.Duration;
import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;

/**
 * Per-request information given to handlers and interceptors.
 */
public interface RequestContext {

    /** A unique id for this request. Generated on first use. */
    String requestId();

    /** The operation being called, or null before routing. */
    ApiOperation<?, ?> operation();

    /** The authenticated caller, or null if the request is anonymous or not yet authenticated. */
    Identity identity();

    /**
     * Time left before the request's deadline.
     *
     * @return the remaining time, zero or negative if the deadline has passed, or null if there is no deadline.
     */
    Duration remainingTime();

    /** Whether the caller has gone away or the server has given up on this request. */
    boolean isCancelled();

    ConnectionInfo connection();

    /** Typed attributes scoped to this request, shared by interceptors and the handler. */
    Context attributes();
}
