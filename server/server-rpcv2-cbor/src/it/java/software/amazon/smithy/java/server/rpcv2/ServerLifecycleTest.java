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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.InProcessServer;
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
}
