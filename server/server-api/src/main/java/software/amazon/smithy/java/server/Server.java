/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * A server hosting one or more {@link Service}s.
 *
 * <pre>{@code
 * Server server = Server.builder()
 *         .addService(service)
 *         .listen(8080)
 *         .build();
 * server.start();
 * }</pre>
 */
public interface Server extends AutoCloseable {

    static ServerBuilder builder() {
        return new ServerBuilder();
    }

    /** Binds the listeners and starts serving. */
    void start();

    /**
     * The addresses the server is listening on, in the order the listeners were configured. Available after
     * {@link #start}; a listener configured with port 0 reports the port it was given.
     */
    List<InetSocketAddress> localAddresses();

    /**
     * Stops accepting connections, lets in-flight requests finish within the configured grace period, then closes
     * what is left.
     */
    CompletableFuture<Void> shutdown();

    /** Shuts down and waits for it to finish. */
    @Override
    default void close() {
        shutdown().join();
    }
}
