/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.server.HealthStatus;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerBuilder;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.core.PipelineFixtures.MockService;
import software.amazon.smithy.java.server.plugins.Contributions;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.ServerLifecycle;
import software.amazon.smithy.java.server.plugins.ServerPlugin;

/** The start and stop of what a server's plugins acquire, around an engine. */
class ManagedServerTest {

    /** Everything that happened, in order. */
    private final List<String> events = new CopyOnWriteArrayList<>();

    /** A lifecycle that records, and fails where it is told to. */
    private final class Recording implements ServerLifecycle {
        private final String name;
        private final boolean failStart;
        private final boolean failStop;

        Recording(String name, boolean failStart, boolean failStop) {
            this.name = name;
            this.failStart = failStart;
            this.failStop = failStop;
        }

        @Override
        public void start() throws Exception {
            if (failStart) {
                events.add("start " + name + " fails");
                throw new IOException("cannot start " + name);
            }
            events.add("start " + name);
        }

        @Override
        public void stop() {
            events.add("stop " + name);
            if (failStop) {
                throw new IllegalStateException("cannot stop " + name);
            }
        }
    }

    /** An engine's own server that records, and whose shutdown completes when the test says. */
    private final class Engine implements Server {
        boolean failStart;
        CompletableFuture<Void> done = CompletableFuture.completedFuture(null);
        private CompletableFuture<Void> shutdown;
        final CountDownLatch shuttingDown = new CountDownLatch(1);

        @Override
        public void start() {
            if (failStart) {
                events.add("engine start fails");
                throw new IllegalStateException("cannot bind");
            }
            events.add("engine start");
        }

        @Override
        public List<InetSocketAddress> localAddresses() {
            return List.of();
        }

        @Override
        public CompletableFuture<Void> shutdown() {
            if (shutdown == null) {
                events.add("engine shutdown");
                shutdown = done.whenComplete((v, t) -> events.add("engine shut down"));
                shuttingDown.countDown();
            }
            return shutdown;
        }
    }

    private static ServerPlugin plugin(String id, List<ServerLifecycle> lifecycles) {
        var descriptor = PluginDescriptor.builder(id).build();
        return new ServerPlugin() {
            @Override
            public PluginDescriptor descriptor() {
                return descriptor;
            }

            @Override
            public void assemble(PluginContext context, Contributions out) {
                for (int i = 0; i < lifecycles.size(); i++) {
                    out.lifecycle("l" + i, lifecycles.get(i));
                }
            }
        };
    }

    private ServerBuilder builder(ServerLifecycle... lifecycles) {
        return Server.builder()
                .addService(new MockService("Shop", "GetMenu"))
                .addPlugin(plugin("example.p", List.of(lifecycles)));
    }

    private ServerConfig config(ServerLifecycle... lifecycles) {
        return builder(lifecycles).toConfig();
    }

    private Server managed(ServerConfig config, Engine engine) {
        // The pipeline is made with the test's protocols: an owner is claimed here as an engine provider does.
        var owner = ServerOwner.claim(config, "a server", PipelineFixtures.twoProtocols());
        return ManagedServer.of(owner, engine);
    }

    @Test
    void lifecyclesStartInOrderBeforeTheEngineAndStopInReverseAfterItHasShutDown() {
        var engine = new Engine();
        engine.done = new CompletableFuture<>();
        var server = managed(config(new Recording("a", false, false), new Recording("b", false, false)), engine);
        server.start();
        assertThat(events).containsExactly("start a", "start b", "engine start");
        var shutdown = server.shutdown();
        // The engine is still draining: nothing of the plugins is stopped yet.
        assertThat(events).containsExactly("start a", "start b", "engine start", "engine shutdown");
        assertThat(shutdown).isNotDone();
        assertThat(server.shutdown()).isSameAs(shutdown);
        engine.done.complete(null);
        shutdown.join();
        assertThat(events).containsExactly("start a",
                "start b",
                "engine start",
                "engine shutdown",
                "engine shut down",
                "stop b",
                "stop a");
        assertThatThrownBy(server::start).isInstanceOf(IllegalStateException.class)
                .hasMessage("A server starts once, and this one is stopped");
    }

    @Test
    void aShutdownDelayFailsTheHealthChecksAtOnceAndShutsTheEngineDownLater() throws Exception {
        var engine = new Engine();
        var config = builder(new Recording("a", false, false))
                .addHealthCheck("/ping", HealthStatus::healthy)
                .shutdownDelay(Duration.ofMillis(300))
                .toConfig();
        var owner = ServerOwner.claim(config, "a server", PipelineFixtures.twoProtocols());
        var server = ManagedServer.of(owner, engine);
        server.start();
        assertThat(ping(owner.pipeline())).isEqualTo(200);
        var shutdown = server.shutdown();
        assertThat(ping(owner.pipeline())).isEqualTo(503);
        assertThat(server.shutdown()).isSameAs(shutdown);
        assertThat(shutdown).isNotDone();
        assertThat(events).containsExactly("start a", "engine start");
        shutdown.get(20, TimeUnit.SECONDS);
        assertThat(events).containsExactly("start a", "engine start", "engine shutdown", "engine shut down", "stop a");
    }

    private static int ping(ServerPipeline pipeline) {
        return InProcessExchange.call(pipeline,
                HttpRequest.create().setMethod("GET").setUri(SmithyUri.of("http://localhost/ping"))).statusCode();
    }

    @Test
    void aLifecycleThatFailsToStartStopsTheOnesThatStartedAndShutsTheEngineDown() {
        var engine = new Engine();
        var server = managed(config(new Recording("a", false, false),
                new Recording("b", true, false),
                new Recording("c", false, false)), engine);
        assertThatThrownBy(server::start).isInstanceOf(IllegalStateException.class)
                .hasMessage("Lifecycle example.p/l1 failed to start")
                .hasRootCauseMessage("cannot start b");
        // The engine never started, and is shut down all the same: it was constructed and may hold resources.
        // Its shutdown completes before what the plugins had started is stopped.
        assertThat(events).containsExactly("start a", "start b fails", "engine shutdown", "engine shut down", "stop a");
        assertThatThrownBy(server::start).isInstanceOf(IllegalStateException.class)
                .hasMessage("A server starts once, and this one is failed");
        // Shutdown is accepted in any state, and stops nothing twice.
        server.shutdown().join();
        assertThat(events).hasSize(5);
    }

    @Test
    void aFailedStartWaitsForTheEngineToShutDownBeforeItStopsALifecycle() throws Exception {
        var engine = new Engine();
        engine.done = new CompletableFuture<>();
        var server = managed(config(new Recording("a", false, false), new Recording("b", true, false)), engine);
        var starting = CompletableFuture.runAsync(server::start);
        try {
            // The engine's shutdown is pending: nothing of the plugins is stopped while it is.
            assertThat(engine.shuttingDown.await(30, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(50);
            assertThat(events).containsExactly("start a", "start b fails", "engine shutdown");
        } finally {
            engine.done.complete(null);
        }
        assertThatThrownBy(starting::join).hasRootCauseMessage("cannot start b");
        assertThat(events).containsExactly("start a", "start b fails", "engine shutdown", "engine shut down", "stop a");
    }

    @Test
    void aShutdownAskedForFromInsideAStartUndoesTheStart() {
        var engine = new Engine();
        var server = new AtomicReference<Server>();
        var shutdown = new AtomicReference<CompletableFuture<Void>>();
        ServerLifecycle decides = new ServerLifecycle() {
            @Override
            public void start() {
                events.add("start decides");
                // It finds that the server should not run after all.
                shutdown.set(server.get().shutdown());
            }

            @Override
            public void stop() {
                events.add("stop decides");
            }
        };
        server.set(managed(config(new Recording("a", false, false), decides, new Recording("never", false, false)),
                engine));
        assertThatThrownBy(() -> server.get().start()).isInstanceOf(IllegalStateException.class)
                .hasMessage("The server was shut down while it was starting");
        // No later lifecycle and no engine start; what did start is stopped, after the engine's shutdown.
        assertThat(events).containsExactly("start a",
                "start decides",
                "engine shutdown",
                "engine shut down",
                "stop decides",
                "stop a");
        assertThat(shutdown.get()).isCompleted();
        assertThat(server.get().shutdown()).isSameAs(shutdown.get());
        assertThatThrownBy(() -> server.get().start()).isInstanceOf(IllegalStateException.class)
                .hasMessage("A server starts once, and this one is stopped");
    }

    @Test
    void aShutdownAskedForFromInsideAStartIsSettledWhateverBecomesOfTheStart() {
        // The lifecycle asks for a shutdown and then fails; an earlier one fails to stop.
        var server = new AtomicReference<Server>();
        var shutdown = new AtomicReference<CompletableFuture<Void>>();
        ServerLifecycle asksAndFails = new ServerLifecycle() {
            @Override
            public void start() throws Exception {
                shutdown.set(server.get().shutdown());
                throw new IOException("initialization failed");
            }

            @Override
            public void stop() {
                events.add("stop asks");
            }
        };
        server.set(managed(config(new Recording("a", false, false), asksAndFails), new Engine()));
        assertThatThrownBy(() -> server.get().start()).isInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("initialization failed");
        // Undone and settled: the future that was handed out is complete, and stays the server's shutdown.
        assertThat(shutdown.get()).isCompleted();
        assertThat(server.get().shutdown()).isSameAs(shutdown.get());
        assertThat(events).containsExactly("start a", "engine shutdown", "engine shut down", "stop a");

        events.clear();
        ServerLifecycle asks = new ServerLifecycle() {
            @Override
            public void start() {
                shutdown.set(server.get().shutdown());
            }

            @Override
            public void stop() {
                events.add("stop asks");
            }
        };
        server.set(managed(config(new Recording("a", false, true), asks), new Engine()));
        assertThatThrownBy(() -> server.get().start()).isInstanceOf(IllegalStateException.class)
                .hasMessage("The server was shut down while it was starting")
                .satisfies(e -> assertThat(e.getSuppressed()).hasSize(1));
        // What failed while undoing reaches whoever holds the shutdown's future.
        assertThat(shutdown.get()).isCompletedExceptionally();
        assertThatThrownBy(() -> shutdown.get().join()).hasStackTraceContaining("cannot stop a");
        assertThat(events).containsExactly("start a", "engine shutdown", "engine shut down", "stop asks", "stop a");
        server.get().shutdown();
        assertThat(events).hasSize(5);

        // The engine's shutdown fails after a shutdown was asked for from inside the start.
        events.clear();
        var engine = new Engine();
        engine.done = CompletableFuture.failedFuture(new IllegalStateException("engine broke"));
        server.set(managed(config(asks), engine));
        assertThatThrownBy(() -> server.get().start()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> shutdown.get().join()).hasStackTraceContaining("engine broke");
        assertThat(events).containsExactly("engine shutdown", "engine shut down", "stop asks");
    }

    @Test
    void anEngineThatFailsToStartIsShutDownBeforeTheLifecyclesAreStopped() {
        var engine = new Engine();
        engine.failStart = true;
        var server = managed(config(new Recording("a", false, false), new Recording("b", false, true)), engine);
        assertThatThrownBy(server::start).isInstanceOf(IllegalStateException.class)
                .hasMessage("cannot bind")
                .satisfies(e -> assertThat(e.getSuppressed()).hasSize(1)
                        .allSatisfy(s -> assertThat(s).hasMessage("Lifecycle example.p/l1 failed to stop")));
        // No listener may accept requests over stopped plugin resources: the engine's shutdown completes first.
        assertThat(events).containsExactly("start a",
                "start b",
                "engine start fails",
                "engine shutdown",
                "engine shut down",
                "stop b",
                "stop a");
    }

    @Test
    void anEngineThatThrowsTheSameExceptionFromItsStartAndItsShutdownIsStillUndone() {
        var broken = new IllegalStateException("engine broke");
        Server engine = new Server() {
            @Override
            public void start() {
                throw broken;
            }

            @Override
            public List<InetSocketAddress> localAddresses() {
                return List.of();
            }

            @Override
            public CompletableFuture<Void> shutdown() {
                throw broken;
            }
        };
        var owner = ServerOwner.claim(config(new Recording("a", false, false)),
                "a server",
                PipelineFixtures.twoProtocols());
        var server = ManagedServer.of(owner, engine);
        // The caller gets the engine's failure, and the lifecycle is stopped all the same.
        assertThatThrownBy(server::start).isSameAs(broken);
        assertThat(broken.getSuppressed()).isEmpty();
        assertThat(events).containsExactly("start a", "stop a");
    }

    @Test
    void everyStopIsAttemptedAndTheFailuresAreReportedAfterAllOfThem() {
        var engine = new Engine();
        var server = managed(config(new Recording("a", false, true), new Recording("b", false, true)), engine);
        server.start();
        assertThatThrownBy(() -> server.shutdown().join()).isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(IllegalStateException.class)
                .satisfies(e -> assertThat(e.getCause()).hasMessage("2 of the server's lifecycles failed to stop"))
                .satisfies(e -> assertThat(e.getCause().getSuppressed()).hasSize(2));
        assertThat(events).endsWith("stop b", "stop a");
    }

    @Test
    void lifecyclesAreStoppedHoweverTheEnginesShutdownCompletes() {
        var engine = new Engine();
        engine.done = new CompletableFuture<>();
        var server = managed(config(new Recording("a", false, false)), engine);
        server.start();
        var shutdown = server.shutdown();
        engine.done.completeExceptionally(new IllegalStateException("engine broke"));
        assertThatThrownBy(shutdown::join).hasRootCauseMessage("engine broke");
        assertThat(events).endsWith("stop a");
    }

    @Test
    void aServerThatWasNeverStartedShutsItsEngineDownAndStopsNothing() {
        var engine = new Engine();
        var server = managed(config(new Recording("a", false, false)), engine);
        server.shutdown().join();
        assertThat(events).containsExactly("engine shutdown", "engine shut down");
        assertThatThrownBy(server::start).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aShutdownThatRacesAStartActsOnAServerThatHasStarted() throws Exception {
        var inStart = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        ServerLifecycle slow = new ServerLifecycle() {
            @Override
            public void start() throws InterruptedException {
                inStart.countDown();
                release.await(10, TimeUnit.SECONDS);
                synchronized (events) {
                    events.add("start slow");
                }
            }

            @Override
            public void stop() {
                synchronized (events) {
                    events.add("stop slow");
                }
            }
        };
        var server = managed(config(slow), new Engine());
        var starting = Thread.ofVirtual().start(server::start);
        assertThat(inStart.await(10, TimeUnit.SECONDS)).isTrue();
        var stopping = CompletableFuture.supplyAsync(server::shutdown);
        release.countDown();
        starting.join();
        stopping.join().join();
        assertThat(events).containsExactly("start slow",
                "engine start",
                "engine shutdown",
                "engine shut down",
                "stop slow");
    }

    @Test
    void aConfigurationBacksOneServer() {
        var config = config(new Recording("a", false, false));
        managed(config, new Engine());
        assertThatThrownBy(() -> managed(config, new Engine())).isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("This configuration already backs a server, and cannot also back a server");
        assertThatThrownBy(() -> InProcessServer.start(config, PipelineFixtures.twoProtocols()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot also back an in-process server");
        // A configuration without lifecycles is claimed too; a pipeline alone claims nothing.
        var plain = Server.builder().addService(new MockService("Shop", "GetMenu")).toConfig();
        ServerPipeline.create(plain, PipelineFixtures.twoProtocols());
        ServerPipeline.create(plain, PipelineFixtures.twoProtocols());
        managed(plain, new Engine());
        assertThatThrownBy(() -> managed(plain, new Engine())).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aLifecycleObjectIsStartedByOneServerAtATime() {
        // A plugin that hands out the same lifecycle object in two resolutions.
        var shared = new Recording("shared", false, false);
        var builder = builder(shared);
        var first = managed(builder.toConfig(), new Engine());
        var second = managed(builder.toConfig(), new Engine());
        first.start();
        assertThatThrownBy(second::start).isInstanceOf(IllegalStateException.class)
                .hasMessage("Lifecycle example.p/l0 is already started by another server. A lifecycle object "
                        + "belongs to one server: a plugin constructs its lifecycles in assemble, anew each time.");
        first.shutdown().join();
        // Stopped, it can be started again by another.
        var third = managed(builder.toConfig(), new Engine());
        third.start();
        third.shutdown().join();
    }

    @Test
    void aPipelineOnItsOwnIsNotMadeForAConfigurationWithLifecycles() {
        var config = config(new Recording("a", false, false));
        assertThatThrownBy(() -> ServerPipeline.create(config, PipelineFixtures.twoProtocols()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("This configuration has lifecycles [example.p/l0], which a pipeline on its own would "
                        + "never start or stop. Use InProcessServer.start(config), which starts them and gives the "
                        + "pipeline, or build the server.");
        assertThatThrownBy(() -> ServerPipeline.create(config)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void anInProcessServerStartsTheLifecyclesAndStopsThemWhenItIsClosed() {
        var builder = builder(new Recording("a", false, false), new Recording("b", false, false));
        try (var server = InProcessServer.start(builder.toConfig(), PipelineFixtures.twoProtocols())) {
            assertThat(events).containsExactly("start a", "start b");
            assertThat(server.pipeline().plans()).hasSize(2);
            assertThat(server.assembly().lifecycleOrder()).containsExactly("example.p/l0", "example.p/l1");
        }
        assertThat(events).containsExactly("start a", "start b", "stop b", "stop a");
        // A start that fails leaves nothing started.
        events.clear();
        var failing = builder(new Recording("a", false, false), new Recording("b", true, false)).toConfig();
        assertThatThrownBy(() -> InProcessServer.start(failing, PipelineFixtures.twoProtocols()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Lifecycle example.p/l1 failed to start");
        assertThat(events).containsExactly("start a", "start b fails", "stop a");
    }

    @Test
    void aStartedServerGivesTheReportOfItsResolution() {
        var builder = builder(new Recording("a", false, false));
        var config = builder.toConfig();
        var server = managed(config, new Engine());
        assertThat(server.assembly()).isSameAs(config.assembly());
        assertThat(server.assembly().plugins()).hasSize(1);
    }
}
