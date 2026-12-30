/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.Objects;

/**
 * What a {@link HealthCheck} answers.
 *
 * @param statusCode the HTTP status code
 * @param body the body, sent as {@code text/plain}
 */
public record HealthStatus(int statusCode, String body) {

    private static final HealthStatus HEALTHY = new HealthStatus(200, "healthy");
    private static final HealthStatus UNHEALTHY = new HealthStatus(503, "unhealthy");

    public HealthStatus {
        if (statusCode < 200 || statusCode > 599) {
            throw new IllegalArgumentException("Not the status code of a response: " + statusCode);
        }
        Objects.requireNonNull(body, "body");
    }

    /** 200, {@code healthy}. */
    public static HealthStatus healthy() {
        return HEALTHY;
    }

    /** 503, {@code unhealthy}. */
    public static HealthStatus unhealthy() {
        return UNHEALTHY;
    }
}
