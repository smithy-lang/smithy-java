/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

/**
 * Handles exchanges delivered by a transport. {@link ServerPipeline} is the implementation.
 */
@FunctionalInterface
public interface ExchangeHandler {
    /**
     * Handles one exchange, blocking until its response has been committed. Called on a thread that may block,
     * normally a virtual thread. Does not throw for request failures: those are rendered as responses.
     */
    void handle(ServerExchange exchange);
}
