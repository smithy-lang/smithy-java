/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import software.amazon.smithy.java.server.plugins.AssemblyReport;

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

    /**
     * Starts what the server's plugins acquire, then binds the listeners and starts serving. If anything fails
     * the server has not started: what did start is stopped again, and the failure is thrown. A server starts
     * once.
     */
    void start();

    /**
     * What was bound when this server was resolved, in what order and why; or null for a server made from a
     * configuration that was put together by hand.
     */
    default AssemblyReport assembly() {
        return null;
    }

    /**
     * The addresses the server is listening on, in the order the listeners were configured. Available after
     * {@link #start}; a listener configured with port 0 reports the port it was given.
     */
    List<InetSocketAddress> localAddresses();

    /**
     * Stops accepting connections, lets in-flight requests finish within the configured grace period, then closes
     * what is left, and then stops what the server's plugins acquired, in the reverse of the order it started in.
     * Accepted in any state, and more than once.
     */
    CompletableFuture<Void> shutdown();

    /** Shuts down and waits for it to finish. */
    @Override
    default void close() {
        shutdown().join();
    }
}
