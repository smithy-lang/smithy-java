/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

/**
 * A transport-level HTTP failure that is reported with a plain status response instead of a protocol error shape,
 * such as 413 for a request body over the limit.
 */
public final class ServerHttpException extends RuntimeException {

    private final int statusCode;

    public ServerHttpException(int statusCode, String message) {
        super(message, null, false, false);
        this.statusCode = statusCode;
    }

    public int statusCode() {
        return statusCode;
    }
}
