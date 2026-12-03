/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.plugins.ServerLifecycle;
import software.amazon.smithy.java.server.plugins.ServerLifecycles;

/**
 * What owns a resolved configuration: it claims it, creates its pipeline, and starts and stops the lifecycles its
 * plugins contributed. A server's engine and an in-process server are both built on one of these, so lifecycles
 * are handled in one place. Nothing here is on the request path.
 */
final class ServerOwner {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(ServerOwner.class);

    /**
     * Every lifecycle object that is started, in this process. One object is started by one owner at a time:
     * this is what catches a plugin that hands out the same lifecycle object in two resolutions.
     */
    private static final Set<ServerLifecycle> STARTED = Collections.newSetFromMap(new IdentityHashMap<>());

    private final ServerConfig config;
    private final ServerPipeline pipeline;
    /** The lifecycles that are started, in the order they started. Guarded by this. */
    private final List<ServerLifecycles.Entry> started = new ArrayList<>();

    private ServerOwner(ServerConfig config, ServerPipeline pipeline) {
        this.config = config;
        this.pipeline = pipeline;
    }

    /**
     * Claims a configuration and creates its pipeline.
     *
     * @param what what the configuration will back, for the message of a second claim
     * @param providers the protocol implementations, or null to discover them
     * @throws IllegalStateException if the configuration was claimed before
     */
    static ServerOwner claim(ServerConfig config, String what, List<ServerProtocolProvider> providers) {
        config.lifecycles().claim(what);
        if (providers == null) {
            providers = new ArrayList<>();
            for (var provider : ServiceLoader.load(ServerProtocolProvider.class,
                    ServerPipeline.class.getClassLoader())) {
                providers.add(provider);
            }
        }
        return new ServerOwner(config, ServerPipeline.build(config, providers));
    }

    /** A pipeline that nothing owns cannot start lifecycles, so it is not made for a configuration that has any. */
    static void refuseLifecycles(ServerConfig config) {
        if (!config.lifecycles().isEmpty()) {
            var ids = new ArrayList<String>();
            for (var entry : config.lifecycles().entries()) {
                ids.add(entry.id());
            }
            throw new IllegalStateException("This configuration has lifecycles " + ids + ", which a pipeline on its "
                    + "own would never start or stop. Use InProcessServer.start(config), which starts them and "
                    + "gives the pipeline, or build the server.");
        }
    }

    ServerConfig config() {
        return config;
    }

    ServerPipeline pipeline() {
        return pipeline;
    }

    /**
     * Starts the lifecycles in order. If one fails, those that had started are stopped in reverse order, and the
     * failure is thrown with any failure to stop attached.
     */
    synchronized void startLifecycles() {
        for (var entry : config.lifecycles().entries()) {
            try {
                synchronized (STARTED) {
                    if (!STARTED.add(entry.lifecycle())) {
                        throw new IllegalStateException("Lifecycle " + entry.id() + " is already started by another "
                                + "server. A lifecycle object belongs to one server: a plugin constructs its "
                                + "lifecycles in assemble, anew each time.");
                    }
                }
                try {
                    entry.lifecycle().start();
                } catch (Throwable t) {
                    synchronized (STARTED) {
                        STARTED.remove(entry.lifecycle());
                    }
                    throw t;
                }
                started.add(entry);
            } catch (Throwable t) {
                var failure = t instanceof IllegalStateException known && t.getMessage() != null
                        && t.getMessage().startsWith("Lifecycle " + entry.id() + " is already started")
                                ? known
                                : new IllegalStateException("Lifecycle " + entry.id() + " failed to start", t);
                for (var stop : stopLifecycles()) {
                    failure.addSuppressed(stop);
                }
                throw failure;
            }
        }
    }

    /**
     * Stops the lifecycles that are started, in the reverse of the order they started in. Every stop is
     * attempted.
     *
     * @return the failures, each naming its lifecycle
     */
    synchronized List<Throwable> stopLifecycles() {
        var failures = new ArrayList<Throwable>();
        for (int i = started.size() - 1; i >= 0; i--) {
            var entry = started.get(i);
            try {
                entry.lifecycle().stop();
            } catch (Throwable t) {
                LOGGER.warn("Lifecycle {} failed to stop", entry.id(), t);
                failures.add(new IllegalStateException("Lifecycle " + entry.id() + " failed to stop", t));
            } finally {
                synchronized (STARTED) {
                    STARTED.remove(entry.lifecycle());
                }
            }
        }
        started.clear();
        return failures;
    }
}
