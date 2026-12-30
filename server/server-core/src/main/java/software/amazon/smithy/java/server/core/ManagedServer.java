/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.plugins.AssemblyReport;

/**
 * A server as an engine provider returns it: the engine's own server, with the start and stop of what the
 * server's plugins acquire around it. Every engine goes through this, so all engines start and stop alike.
 *
 * <p>A server is new, starting, running, stopping, stopped or failed. {@link #start()} is accepted once.
 * Lifecycles start in order, then the engine binds its listeners. If a lifecycle fails to start, the engine is
 * shut down and the lifecycles that had started are stopped in reverse; if the engine fails to start, the engine
 * is shut down first, so that no listener accepts requests over stopped plugin resources, and then the lifecycles
 * are stopped in reverse. The first failure is thrown with the later ones attached. {@link #shutdown()} is
 * accepted in any state: the engine shuts down, and when its future completes, however it completes, the
 * lifecycles are stopped in reverse, every stop being attempted. With a {@linkplain ServerConfig#shutdownDelay()
 * shutdown delay} the health checks fail at once, and the engine, which until then serves as before, shuts down when
 * the delay has passed.
 */
public final class ManagedServer implements Server {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(ManagedServer.class);

    private enum State {
        NEW,
        STARTING,
        RUNNING,
        STOPPING,
        STOPPED,
        FAILED
    }

    private final ServerOwner owner;
    private final Server engine;
    private final Object lock = new Object();
    private volatile State state = State.NEW;
    private CompletableFuture<Void> shutdown;
    /** The future of a shutdown that was asked for from inside start, which start completes. */
    private CompletableFuture<Void> requestedWhileStarting;

    private ManagedServer(ServerOwner owner, Server engine) {
        this.owner = owner;
        this.engine = engine;
    }

    /**
     * Claims the configuration, creates its pipeline, and wraps the server the engine makes for that pipeline.
     *
     * @param engine makes the engine's own server, which is not started, for the pipeline
     * @throws IllegalStateException if the configuration already backs something
     */
    public static Server create(ServerConfig config, Function<ServerPipeline, Server> engine) {
        var owner = ServerOwner.claim(Objects.requireNonNull(config, "config"), "a server", null);
        return of(owner, Objects.requireNonNull(engine.apply(owner.pipeline()), "engine"));
    }

    static Server of(ServerOwner owner, Server engine) {
        return new ManagedServer(owner, engine);
    }

    @Override
    public void start() {
        synchronized (lock) {
            if (state != State.NEW) {
                throw new IllegalStateException("A server starts once, and this one is "
                        + state.name().toLowerCase(java.util.Locale.ROOT));
            }
            state = State.STARTING;
            try {
                owner.startLifecycles(() -> shutdown != null);
                if (shutdown == null) {
                    engine.start();
                }
            } catch (RuntimeException | Error e) {
                state = State.FAILED;
                settle(undoStart(), e);
                throw e;
            }
            if (shutdown != null) {
                // Something this start called, a lifecycle most likely, shut the server down. It does not go on
                // to serve: what did start is undone, and the shutdown that was asked for is then complete.
                var failure = new IllegalStateException("The server was shut down while it was starting");
                state = State.STOPPED;
                settle(undoStart(), failure);
                throw failure;
            }
            state = State.RUNNING;
        }
        logStarted();
    }

    /**
     * Undoes a start that did not finish. First the engine, which was constructed and may hold threads and
     * sockets even if it never bound: its shutdown completes before any plugin resource goes away, so that no
     * listener accepts requests over stopped plugins. Then the lifecycles that had started, in reverse.
     *
     * @return what failed while undoing
     */
    private List<Throwable> undoStart() {
        var failures = new ArrayList<Throwable>();
        try {
            engine.shutdown().join();
        } catch (Throwable t) {
            failures.add(t);
        }
        failures.addAll(owner.stopLifecycles());
        return failures;
    }

    /**
     * Ends a start that was undone: what failed while undoing is attached to the failure the caller of start
     * gets, and a shutdown that was asked for from inside the start is completed, with those failures if there
     * were any. Whatever path a start ends on, a shutdown future that was handed out is settled.
     */
    private void settle(List<Throwable> cleanup, Throwable primary) {
        for (var failure : cleanup) {
            // An engine may throw from its shutdown the very exception it threw from its start.
            if (failure != primary) {
                primary.addSuppressed(failure);
            }
        }
        if (requestedWhileStarting == null) {
            return;
        }
        if (cleanup.isEmpty()) {
            requestedWhileStarting.complete(null);
        } else {
            var failure = new IllegalStateException(cleanup.size() + " failures while the server shut down");
            cleanup.forEach(failure::addSuppressed);
            requestedWhileStarting.completeExceptionally(failure);
        }
    }

    private void logStarted() {
        var assembly = owner.config().assembly();
        if (assembly == null) {
            return;
        }
        var policy = assembly.policy();
        if (policy.stated() != null) {
            LOGGER.info("Server started under policy {} {} ({}; stated by {}); assembly digest {}",
                    policy.stated(),
                    policy.version(),
                    policy.provider(),
                    String.join("; ", policy.statedBy()),
                    assembly.digest());
        } else {
            LOGGER.info("Server started; no policy id is stated; assembly digest {}", assembly.digest());
            if (!policy.notInEffect().isEmpty()) {
                LOGGER.warn("No policy id is stated, so no policy is in effect. Present and not in effect: {}. "
                        + "State one with the code generator's policy setting, ServerBuilder.policy(id) or "
                        + "-Dsmithy.java.server.policy=<id> if this server is meant to run under it.",
                        String.join(", ", policy.notInEffect()));
            }
        }
        LOGGER.debug("Server assembly:\n{}", assembly);
    }

    @Override
    public List<InetSocketAddress> localAddresses() {
        return engine.localAddresses();
    }

    @Override
    public AssemblyReport assembly() {
        return owner.config().assembly();
    }

    @Override
    public CompletableFuture<Void> shutdown() {
        // Waits for a start that is in progress: a shutdown acts on a server that has started or has failed.
        synchronized (lock) {
            if (shutdown != null) {
                return shutdown;
            }
            if (state == State.STARTING) {
                // Only the thread that is starting gets here: any other waits for the lock. The start sees the
                // request, goes no further, undoes what it did, and completes this.
                requestedWhileStarting = new CompletableFuture<>();
                shutdown = requestedWhileStarting;
                return shutdown;
            }
            if (state != State.RUNNING) {
                // Never started, or failed and already undone: there are no lifecycles to stop.
                if (state == State.NEW) {
                    state = State.STOPPED;
                }
                shutdown = engine.shutdown();
                return shutdown;
            }
            state = State.STOPPING;
            var result = new CompletableFuture<Void>();
            shutdown = result;
            owner.pipeline().stopping();
            long delay = owner.config().shutdownDelay().toNanos();
            CompletableFuture<Void> engineDone;
            if (delay > 0) {
                LOGGER.info("Shutting down in {}: health checks fail, requests are served",
                        owner.config().shutdownDelay());
                engineDone = CompletableFuture
                        .supplyAsync(this::shutdownEngine,
                                CompletableFuture.delayedExecutor(delay, TimeUnit.NANOSECONDS))
                        .thenCompose(done -> done);
            } else {
                engineDone = shutdownEngine();
            }
            // However the engine's shutdown completes, the lifecycles are stopped after it.
            engineDone.whenComplete((ignored, engineFailure) -> {
                var failures = owner.stopLifecycles();
                state = State.STOPPED;
                if (engineFailure != null) {
                    failures.forEach(engineFailure::addSuppressed);
                    result.completeExceptionally(engineFailure);
                } else if (!failures.isEmpty()) {
                    var failure = new IllegalStateException(failures.size()
                            + " of the server's lifecycles failed to stop");
                    failures.forEach(failure::addSuppressed);
                    result.completeExceptionally(failure);
                } else {
                    result.complete(null);
                }
            });
            return result;
        }
    }

    private CompletableFuture<Void> shutdownEngine() {
        try {
            return engine.shutdown();
        } catch (RuntimeException | Error e) {
            return CompletableFuture.failedFuture(e);
        }
    }
}
