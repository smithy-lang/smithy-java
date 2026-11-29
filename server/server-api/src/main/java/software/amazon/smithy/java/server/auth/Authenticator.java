/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.auth;

import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Authenticates requests for one auth scheme.
 *
 * <p>Authentication runs after routing and before the input is deserialized. For each request, the server tries
 * the authenticators of the operation's effective auth schemes in the model's order.
 */
public interface Authenticator {

    /** The auth scheme this authenticator implements, such as {@code aws.auth#sigv4}. */
    ShapeId schemeId();

    /**
     * @return the caller's identity, or null if the request carries no credentials for this scheme.
     * @throws RuntimeException if credentials for this scheme are present but malformed or invalid. The request
     *         fails as unauthenticated, even for an operation with optional auth.
     */
    Identity authenticate(AuthenticationRequest request);
}
