/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.plugins.AssemblyReport;

/**
 * A server without an engine: the pipeline of a resolved configuration, with what its plugins acquire started,
 * for tests and for embedding the pipeline behind another transport.
 *
 * <pre>{@code
 * try (var server = InProcessServer.start(builder.toConfig())) {
 *     HttpResponse response = InProcessExchange.call(server.pipeline(), request);
 * }
 * }</pre>
 *
 * <p>It claims the configuration, as a server built from it would: a configuration backs one of them.
 * {@link ServerPipeline#create} gives the pipeline of a configuration without lifecycles and nothing to close.
 */
public final class InProcessServer implements AutoCloseable {

    private final ServerOwner owner;
    private final AtomicBoolean closed = new AtomicBoolean();

    private InProcessServer(ServerOwner owner) {
        this.owner = owner;
    }

    /**
     * Claims the configuration, creates its pipeline with the protocol implementations found on the classpath,
     * and starts its lifecycles in order.
     *
     * @throws IllegalStateException if the configuration already backs something, or a lifecycle failed to
     *         start; those that had started are stopped again
     */
    public static InProcessServer start(ServerConfig config) {
        return start(config, null);
    }

    /** As {@link #start(ServerConfig)}, with the given protocol implementations instead of discovering them. */
    public static InProcessServer start(ServerConfig config, List<ServerProtocolProvider> providers) {
        var owner = ServerOwner.claim(Objects.requireNonNull(config, "config"), "an in-process server", providers);
        try {
            owner.startLifecycles(() -> false);
        } catch (RuntimeException | Error e) {
            // There is no engine to undo first: those that had started are stopped at once, in reverse.
            for (var failure : owner.stopLifecycles()) {
                e.addSuppressed(failure);
            }
            throw e;
        }
        return new InProcessServer(owner);
    }

    /** The pipeline, to hand exchanges to. */
    public ServerPipeline pipeline() {
        return owner.pipeline();
    }

    /** What was bound when the configuration was resolved; null for one put together by hand. */
    public AssemblyReport assembly() {
        return owner.config().assembly();
    }

    /**
     * Stops the lifecycles in the reverse of the order they started in. Every stop is attempted.
     *
     * @throws IllegalStateException if some failed to stop, with each failure attached
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        var failures = owner.stopLifecycles();
        if (!failures.isEmpty()) {
            var failure = new IllegalStateException(failures.size() + " of the server's lifecycles failed to stop");
            failures.forEach(failure::addSuppressed);
            throw failure;
        }
    }
}
