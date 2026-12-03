/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.server.plugins.LifecycleBinding;
import software.amazon.smithy.java.server.plugins.OperationScope;
import software.amazon.smithy.java.server.plugins.PluginEnvironment;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerLifecycle;
import software.amazon.smithy.java.server.plugins.ServerLifecycles;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
import software.amazon.smithy.java.server.plugins.ServerPolicy;

/** The order lifecycles start in, as the resolver decides it. Starting and stopping is the core's. */
class LifecycleOrderTest {

    record Named(String name) implements ServerLifecycle {
        @Override
        public void start() {}

        @Override
        public void stop() {}
    }

    static ServerPlugin lifecycle(String id, String localId, Consumer<LifecycleBinding> placement) {
        return WiringTest.plugin(id, d -> d, (context, out) -> placement.accept(out.lifecycle(localId, new Named(id))));
    }

    static ServerBuilder builder() {
        return Server.builder().addService(AssemblerTest.shop());
    }

    @Test
    void lifecyclesStartInDeclaredOrderUnlessOneSaysItStartsAfterAnother() {
        var pool = lifecycle("example.pool", "connections", b -> {});
        var cache = lifecycle("example.cache", "warm", b -> b.startAfter("example.pool/connections"));
        var other = lifecycle("example.other", "x", b -> b.startAfterIfPresent("example.gone/y"));
        var resolved = builder().addPlugin(cache).addPlugin(other).addPlugin(pool).resolve();
        assertThat(resolved.report().lifecycleOrder())
                .containsExactly("example.other/x", "example.pool/connections", "example.cache/warm");
        assertThat(resolved.config().lifecycles().entries()).extracting(ServerLifecycles.Entry::id)
                .containsExactlyElementsOf(resolved.report().lifecycleOrder());
        assertThat(resolved.report().toString()).contains("""
                Lifecycles, in the order they start; they stop in the reverse
                  1 example.other/x
                  2 example.pool/connections
                  3 example.cache/warm
                """);
        // Without lifecycles a configuration still has a claim of its own.
        var plain = builder().resolve().config();
        assertThat(plain.lifecycles().isEmpty()).isTrue();
        assertThat(plain.lifecycles()).isNotSameAs(builder().resolve().config().lifecycles());
        assertThat(plain.assembly()).isNotNull();
    }

    @Test
    void aLifecycleThatIsToStartAfterOneThatIsNotContributedFailsTheBuild() {
        var cache = lifecycle("example.cache", "warm", b -> b.startAfter("example.pool/connections"));
        assertThatThrownBy(() -> builder().addPlugin(cache).resolve()).isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: a lifecycle is to start after one that is not contributed
                                  example.cache/warm   startAfter(example.pool/connections)   ServerBuilder.addPlugin (declaration 2)
                                  Lifecycles contributed: no other
                                  Naming a lifecycle activates nothing. Add the plugin that contributes it, or declare startAfterIfPresent
                                  if the order only matters when it is there.""");
    }

    @Test
    void aCycleInTheStartOrderFailsTheBuild() {
        var a = lifecycle("example.a", "x", b -> b.startAfter("example.b/x"));
        var b = lifecycle("example.b", "x", binding -> binding.startAfter("example.c/x"));
        var c = lifecycle("example.c", "x", binding -> binding.startAfter("example.a/x"));
        var downstream = lifecycle("example.d", "x", binding -> binding.startAfter("example.a/x"));
        assertThatThrownBy(() -> builder().addPlugin(downstream).addPlugin(c).addPlugin(b).addPlugin(a).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: the start order of lifecycles has a cycle
                          example.b/x starts after example.c/x
                          example.a/x starts after example.b/x
                          example.c/x starts after example.a/x
                          These cannot all hold. One of the plugins has to drop its startAfter.""");
    }

    @Test
    void aNamedInstanceMayContributeALifecycleAndARequiredPluginWithOnlyALifecycleTakesEffect() {
        var plugin = WiringTest.plugin("example.log",
                d -> d.provides(FeaturesTest.ACCESS_LOG),
                (context, out) -> out.lifecycle("flush", new Named(context.instanceName())));
        var report = builder()
                .enable("admin", FeaturesTest.ACCESS_LOG, new FeaturesTest.LogSettings("JSON"), OperationScope.ALL)
                .resolve(PluginEnvironment.isolated(plugin))
                .report();
        assertThat(report.lifecycleOrder()).containsExactly("example.log[admin]/flush");
        var policy = new PolicyTest.Provider("example.standard", p -> p.require("example.log"));
        var required = builder().policy("example.standard")
                .resolve(PluginEnvironment.isolated(List.of(plugin), List.of(policy)))
                .report();
        assertThat(required.lifecycleOrder()).containsExactly("example.log/flush");
        assertThat(ServerPolicy.builder("example.standard", "1").build().statements()).isEmpty();
    }

    @Test
    void aLifecyclesPlaceIsClosedOnceItsPluginHasAssembled() {
        var kept = new ArrayList<LifecycleBinding>();
        builder().addPlugin(lifecycle("example.a", "x", kept::add)).resolve();
        assertThatThrownBy(() -> kept.get(0).startAfter("example.b/x")).isInstanceOf(IllegalStateException.class);
    }
}
