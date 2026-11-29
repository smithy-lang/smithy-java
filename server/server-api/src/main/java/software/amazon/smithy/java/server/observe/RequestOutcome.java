/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.observe;

/**
 * How a request ended, taken from the error's model ({@code @error}) and not from the status code.
 */
public enum RequestOutcome {
    SUCCESS,
    /** A modeled error with {@code @error("client")}, or a framework error caused by the request. */
    CLIENT_ERROR,
    /** A modeled error with {@code @error("server")}. */
    SERVER_FAULT,
    /** The server failed: an unmodeled exception, or the response could not be produced or sent. */
    FRAMEWORK_FAILURE
}
