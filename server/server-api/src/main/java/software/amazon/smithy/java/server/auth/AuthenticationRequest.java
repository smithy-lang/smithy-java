/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.auth;

import java.nio.ByteBuffer;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.server.RequestContext;

/**
 * What an {@link Authenticator} can see of a request.
 */
public interface AuthenticationRequest {

    RequestContext context();

    ApiOperation<?, ?> operation();

    /** The transport request, such as an HTTP request. Its original head is immutable. */
    Object request();

    /**
     * The whole request body, for schemes that sign it. Reading it buffers the body up to the server's body limit;
     * the same bytes are then used for deserialization.
     *
     * @return a read-only view of the body, or null if the operation's input is streaming.
     */
    ByteBuffer body();
}
