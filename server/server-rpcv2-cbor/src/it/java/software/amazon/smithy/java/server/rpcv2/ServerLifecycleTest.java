/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.cbor.Rpcv2CborCodec;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsGroup;
import software.amazon.smithy.java.metrics.MetricsWriter;
import software.amazon.smithy.java.metrics.MetricsWriterFactory;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.InProcessServer;
import software.amazon.smithy.java.server.interceptors.CompletionHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.Contributions;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.ServerLifecycle;
import software.amazon.smithy.java.server.plugins.ServerPlugin;

/** A plugin's start and stop hooks around a real engine, and around an in-process server. */
class ServerLifecycleTest {

    private final List<String> events = new CopyOnWriteArrayList<>();

    /** A plugin whose lifecycle acquires what its interceptor would use. */
    private final class Pool implements ServerPlugin {
        private final PluginDescriptor descriptor = PluginDescriptor.builder("example.pool").build();

        @Override
        public PluginDescriptor descriptor() {
            return descriptor;
        }

        @Override
        public void assemble(PluginContext context, Contributions out) {
            out.lifecycle("connections", new ServerLifecycle() {
                @Override
                public void start() {
                    events.add("pool started");
                }

                @Override
                public void stop() {
                    events.add("pool stopped");
                }
            });
        }
    }

    @Test
    void aBuiltServerStartsItsPluginsBeforeItListensAndStopsThemAfterItHasShutDown() throws Exception {
        Server server = Server.builder()
                .addService(ServerPipelineTest.service())
                .addPlugin(new Pool())
                .listen(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
                .build();
        assertThat(events).isEmpty();
        server.start();
        assertThat(events).containsExactly("pool started");
        assertThat(server.localAddresses()).hasSize(1);
        // The report of the resolution is the running server's.
        assertThat(server.assembly().lifecycleOrder()).containsExactly("example.pool/connections");
        assertThat(server.assembly().engine().name()).isEqualTo("smithy");
        server.shutdown().get(30, TimeUnit.SECONDS);
        assertThat(events).containsExactly("pool started", "pool stopped");
    }

    @Test
    void aServerThatCannotBindItsListenersStopsWhatItStarted() throws Exception {
        try (var taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Server server = Server.builder()
                    .addService(ServerPipelineTest.service())
                    .addPlugin(new Pool())
                    .listen(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
                    .listen(new InetSocketAddress(InetAddress.getLoopbackAddress(), taken.getLocalPort()))
                    .build();
            assertThatThrownBy(server::start).isInstanceOf(RuntimeException.class);
            assertThat(events).containsExactly("pool started", "pool stopped");
            assertThat(server.localAddresses()).isEmpty();
            server.shutdown().get(30, TimeUnit.SECONDS);
            assertThat(events).hasSize(2);
        }
    }

    @Test
    void anInProcessServerRunsTheSamePipelineWithThePluginsStarted() {
        var builder = Server.builder().addService(ServerPipelineTest.service()).addPlugin(new Pool());
        try (var server = InProcessServer.start(builder.toConfig())) {
            assertThat(events).containsExactly("pool started");
            assertThat(InProcessExchange.call(server.pipeline(), ServerPipelineTest.scalars("x")).statusCode())
                    .isEqualTo(200);
        }
        assertThat(events).containsExactly("pool started", "pool stopped");
    }

    // ---- request code that is still running when the plugins stop

    /** A plugin whose resource can be used at any moment: after stop it says so, and breaks nothing. */
    private final class Leased implements ServerPlugin {
        private final PluginDescriptor descriptor = PluginDescriptor.builder("example.leased").build();
        private volatile boolean open;

        @Override
        public PluginDescriptor descriptor() {
            return descriptor;
        }

        @Override
        public void assemble(PluginContext context, Contributions out) {
            out.lifecycle("resource", new ServerLifecycle() {
                @Override
                public void start() {
                    open = true;
                    events.add("resource started");
                }

                @Override
                public void stop() {
                    open = false;
                    events.add("resource stopped");
                }
            });
        }

        String use() {
            return open ? "open" : "stopped";
        }
    }

    private static HttpRequest call(Server server) {
        var body = Rpcv2CborCodec.builder()
                .build()
                .serialize(smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesInput.builder()
                        .stringValue("x")
                        .build());
        byte[] bytes = new byte[body.remaining()];
        body.get(bytes);
        return HttpRequest
                .newBuilder(java.net.URI.create("http://127.0.0.1:" + server.localAddresses().get(0).getPort()
                        + "/service/RpcV2Protocol/operation/SimpleScalarProperties"))
                .header("smithy-protocol", "rpc-v2-cbor")
                .header("content-type", "application/cbor")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
    }

    @Test
    void aHandlerThatOutlivesTheGracePeriodFindsThePluginStoppedAndBreaksNothing() throws Exception {
        var plugin = new Leased();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var output =
                smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesOutput.builder().stringValue("x").build();
        Server server = Server.builder()
                .addService(ServerPipelineTest.service((input, context) -> {
                    entered.countDown();
                    try {
                        release.await(30, TimeUnit.SECONDS);
                        events.add("handler found the resource " + plugin.use());
                        return output;
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    } finally {
                        finished.countDown();
                    }
                }, (input, context) -> smithy.protocoltests.rpcv2Cbor.model.GreetingWithErrorsOutput.builder().build()))
                .addPlugin(plugin)
                .shutdownGracePeriod(Duration.ofMillis(200))
                .listen(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
                .build();
        server.start();
        try (var client = HttpClient.newHttpClient()) {
            client.sendAsync(call(server), HttpResponse.BodyHandlers.discarding());
            assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue();
            // The engine waits for the grace period and then closes what is left. The handler is still running.
            server.shutdown().get(30, TimeUnit.SECONDS);
            assertThat(events).containsExactly("resource started", "resource stopped");
            release.countDown();
            assertThat(finished.await(30, TimeUnit.SECONDS)).isTrue();
        }
        // A call made after stop completed, and corrupted nothing.
        assertThat(events)
                .containsExactly("resource started", "resource stopped", "handler found the resource stopped");
    }

    @Test
    void workARequestDoesAfterItsResponseCanFollowTheStopOfThePlugins() throws Exception {
        var plugin = new Leased();
        var inHook = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var hookDone = new CountDownLatch(1);
        var closes = new AtomicInteger();
        var afterResponse = new ServerInterceptor() {
            @Override
            public void readAfterExecution(CompletionHook hook) {
                inHook.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                events.add("completion hook found the resource " + plugin.use());
                hookDone.countDown();
            }
        };
        // The request's unit of work is open across the stop, and is closed once by the server all the same.
        MetricsWriterFactory factory =
                () -> new MetricsWriter() {
                    @Override
                    public void addCount(
                            String name,
                            double sum,
                            MetricUnit unit,
                            int samples
                    ) {}

                    @Override
                    public void addTimeNanos(String name, long totalNanos, int samples) {}

                    @Override
                    public void addLevel(
                            String name,
                            double sum,
                            MetricUnit unit,
                            int samples
                    ) {}

                    @Override
                    public void addProperty(String name, Object value) {}

                    @Override
                    public MetricsWriter newChild() {
                        return this;
                    }

                    @Override
                    public MetricsWriter newChild(MetricsGroup group) {
                        return this;
                    }

                    @Override
                    public MetricsWriter newUnitOfWork() {
                        return this;
                    }

                    @Override
                    public void close() {
                        closes.incrementAndGet();
                        events.add("unit of work closed");
                    }
                };
        Server server = Server.builder()
                .addService(ServerPipelineTest.service())
                .addPlugin(plugin)
                .addInterceptor(afterResponse)
                .metricsFactory(factory)
                .shutdownGracePeriod(Duration.ofMillis(200))
                .listen(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
                .build();
        server.start();
        try (var client = HttpClient.newHttpClient()) {
            // The response arrives while the completion hook has not returned.
            var response = client.send(call(server), HttpResponse.BodyHandlers.discarding());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(inHook.await(30, TimeUnit.SECONDS)).isTrue();
            server.shutdown().get(30, TimeUnit.SECONDS);
            assertThat(events).containsExactly("resource started", "resource stopped");
            assertThat(closes).hasValue(0);
            release.countDown();
            assertThat(hookDone.await(30, TimeUnit.SECONDS)).isTrue();
        }
        for (int i = 0; i < 300 && closes.get() == 0; i++) {
            Thread.sleep(10);
        }
        assertThat(events).containsExactly("resource started",
                "resource stopped",
                "completion hook found the resource stopped",
                "unit of work closed");
        assertThat(closes).hasValue(1);
    }
}
