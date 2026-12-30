/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

/**
 * Tells a load balancer whether to send this server requests. Registered with
 * {@link ServerBuilder#addHealthCheck(String, HealthCheck)}.
 *
 * <p>It is called on the thread of the request that asks, for every such request, and without authentication:
 * anyone who can connect can call it. It must be quick, and its answer must be fit for anyone to read.
 */
@FunctionalInterface
public interface HealthCheck {

    /** The state of the server now. A check that throws answers {@link HealthStatus#unhealthy()}. */
    HealthStatus check();

    /**
     * The answer from the moment the server is told to shut down. For the length of
     * {@link ServerBuilder#shutdownDelay} it still serves requests, and this is what tells the load balancer to send
     * no more.
     */
    default HealthStatus stopping() {
        return HealthStatus.unhealthy();
    }
}
