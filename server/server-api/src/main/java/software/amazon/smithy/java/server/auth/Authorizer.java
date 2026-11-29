/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.auth;

import software.amazon.smithy.java.server.interceptors.InputHook;

/**
 * Decides whether an authenticated, validated request may proceed. Runs between {@code readBeforeAuthorization} and
 * {@code readAfterAuthorization}.
 */
@FunctionalInterface
public interface Authorizer {
    /**
     * @throws RuntimeException to deny the request. Throw the framework's access-denied error to report 403.
     */
    void authorize(InputHook<?, ?, ?> hook);
}
