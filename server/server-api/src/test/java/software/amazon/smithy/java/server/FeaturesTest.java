/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.server.AssemblerTest.AfterAuthentication;
import software.amazon.smithy.java.server.AssemblerTest.Edges;
import software.amazon.smithy.java.server.AssemblerTest.Transmit;
import software.amazon.smithy.java.server.plugins.AssemblyReport;
import software.amazon.smithy.java.server.plugins.Contributions;
import software.amazon.smithy.java.server.plugins.Feature;
import software.amazon.smithy.java.server.plugins.OperationScope;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.PluginEnvironment;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
import software.amazon.smithy.java.server.plugins.Target;

/** Features declared on the builder: the catalog, the provider of a feature, instances and their settings. */
class FeaturesTest {

    record LogSettings(String format) {}

    record TraceSettings(int sample) {}

    static final Feature<LogSettings> ACCESS_LOG =
            Feature.of("example.features#accessLog", LogSettings.class, new LogSettings("TEXT"));
    static final Feature<TraceSettings> TRACING =
            Feature.of("example.features#tracing", TraceSettings.class, new TraceSettings(100));

    static ServerPlugin plugin(
            String id,
            UnaryOperator<PluginDescriptor.Builder> descriptor,
            BiConsumer<PluginContext, Contributions> body
    ) {
        return WiringTest.plugin(id, descriptor, body);
    }

    /** A plugin of another class with a descriptor of its own, to stand for a second jar. */
    record OtherPlugin(PluginDescriptor descriptor) implements ServerPlugin {
        @Override
        public void assemble(PluginContext context, Contributions out) {}
    }

    static ServerPlugin accessLog(String id) {
        return plugin(id, d -> d.provides(ACCESS_LOG), (context, out) -> out.interceptor("write", new Transmit()));
    }

    static ServerBuilder builder() {
        return Server.builder().addService(AssemblerTest.shop());
    }

    static List<String> transmit(AssemblyReport report) {
        return AssemblerTest.ids(report, Point.MODIFY_BEFORE_TRANSMIT);
    }

    @Test
    void anEnabledFeatureActivatesTheOnePluginThatProvidesIt() {
        var seen = new ArrayList<Object>();
        var log = plugin("example.json-access-log", d -> d.provides(ACCESS_LOG), (context, out) -> {
            seen.add(context.declares(ACCESS_LOG));
            seen.add(context.settings(ACCESS_LOG));
            seen.add(context.isActive(ACCESS_LOG));
            seen.add(context.isActive(TRACING));
            out.interceptor("write", new Transmit());
        });
        var environment = PluginEnvironment.isolated(log, plugin("example.unused", d -> d, (context, out) -> {
            throw new AssertionError("A plugin that nothing declared is not assembled");
        }));
        var report = builder().enable(ACCESS_LOG).resolve(environment).report();
        assertThat(seen).containsExactly(true, new LogSettings("TEXT"), true, false);
        assertThat(transmit(report)).containsExactly("example.json-access-log/write");
        assertThat(report.features()).hasSize(1);
        assertThat(report.features().get(0).provider()).isEqualTo("example.json-access-log");
        assertThat(report.features().get(0).why()).isEqualTo("the only plugin that provides it");
        assertThat(report.plugins().get(0).origins())
                .containsExactly("ServerBuilder.enable(example.features#accessLog) (declaration 2)");
        assertThat(report.toString()).startsWith("Plugin environment: explicit, 2 available\n");
        assertThat(report.toString()).contains("""
                Features
                  example.features#accessLog   provided by example.json-access-log (the only plugin that provides it)
                      example.json-access-log   settings: LogSettings[format=TEXT] (the feature's defaults)
                """);

        seen.clear();
        builder().enable(ACCESS_LOG, new LogSettings("JSON")).resolve(environment);
        assertThat(seen.get(1)).isEqualTo(new LogSettings("JSON"));
        // Present and not declared: nothing is active.
        assertThat(builder().resolve(environment).report().plugins()).isEmpty();
    }

    @Test
    void aFeatureWithoutAProviderOrWithSeveralFailsTheBuild() {
        var tracing = plugin("example.otel-tracing", d -> d.provides(TRACING), (context, out) -> {});
        assertThatThrownBy(
                () -> builder().enable(TRACING).enable(ACCESS_LOG).resolve(PluginEnvironment.isolated(tracing)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: no plugin provides feature example.features#accessLog
                          declared at ServerBuilder.enable(example.features#accessLog) (declaration 3)
                          plugins in the environment: example.otel-tracing (provides example.features#tracing)
                          Add a dependency on a plugin that provides the feature.""");

        var one = accessLog("example.json-access-log");
        var other = new OtherPlugin(PluginDescriptor.builder("acme.access-log").provides(ACCESS_LOG).build());
        var both = PluginEnvironment.isolated(one, other);
        String jar = Instances.jar(one);
        assertThatThrownBy(() -> builder().enable(ACCESS_LOG).resolve(both)).isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: 2 plugins provide feature example.features#accessLog
                          acme.access-log   (given to the environment (%1$s))
                          example.json-access-log   (given to the environment (%1$s))
                          declared at ServerBuilder.enable(example.features#accessLog) (declaration 2)
                          Choose one: ServerBuilder.provider(<the feature>, "acme.access-log")""".formatted(jar));
        var report =
                builder().enable(ACCESS_LOG).provider(ACCESS_LOG, "example.json-access-log").resolve(both).report();
        assertThat(report.features().get(0).provider()).isEqualTo("example.json-access-log");
        assertThat(report.features().get(0).why()).startsWith("chosen with ServerBuilder.provider(");
        // A choice must name an available plugin that provides the feature.
        assertThatThrownBy(() -> builder().enable(ACCESS_LOG).provider(ACCESS_LOG, "example.gone").resolve(both))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: the provider chosen for feature "
                        + "example.features#accessLog is not available\n");
        assertThatThrownBy(() -> builder().enable(ACCESS_LOG)
                .provider(ACCESS_LOG, "example.otel-tracing")
                .resolve(PluginEnvironment.isolated(one, tracing)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: the provider chosen for feature "
                        + "example.features#accessLog does not provide it\n");
    }

    @Test
    void aNamedInstanceIsScopedAndRunsBesideTheServerWideOne() {
        var seen = new ArrayList<String>();
        var log = plugin("example.log", d -> d.provides(ACCESS_LOG), (context, out) -> {
            seen.add(context.instanceName() + ":" + context.settings(ACCESS_LOG).format());
            out.interceptor("write", new Transmit());
        });
        var resolved = builder()
                .enable("menu", ACCESS_LOG, new LogSettings("JSON"), OperationScope.operations(AssemblerTest.GET_MENU))
                .enable(ACCESS_LOG)
                .resolve(PluginEnvironment.isolated(log));
        assertThat(seen).containsExactly("menu:JSON", ":TEXT");
        var report = resolved.report();
        assertThat(transmit(report)).containsExactly("example.log[menu]/write", "example.log/write");
        var named = report.participation("example.log[menu]/write");
        assertThat(named.everyOperation()).isFalse();
        assertThat(named.operations()).hasSize(1);
        assertThat(named.unrouted()).isFalse();
        assertThat(report.participation("example.log/write").everyOperation()).isTrue();
        assertThat(report.plugins()).extracting(AssemblyReport.PluginReport::instance).containsExactly("menu", "");
        // A named instance over everything is scoped all the same.
        var all = builder().enable("all", ACCESS_LOG, new LogSettings("JSON"), OperationScope.ALL)
                .resolve(PluginEnvironment.isolated(log))
                .report();
        assertThat(all.participation("example.log[all]/write").everyOperation()).isFalse();
        assertThat(all.participation("example.log[all]/write").operations()).hasSize(3);
    }

    @Test
    void aNamedInstanceCannotContributeWhatActsOnTheWholeServerNorAnEarlyHookWithoutSayingSo() {
        var authorizing = plugin("example.rbac",
                d -> d.provides(ACCESS_LOG),
                (context, out) -> out.authorizer("authorizer", new WiringTest.Allow("x")));
        assertThatThrownBy(() -> builder()
                .enable("admin", ACCESS_LOG, new LogSettings("JSON"), OperationScope.ALL)
                .resolve(PluginEnvironment.isolated(authorizing))).isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: example.rbac[admin] contributes an authorizer, which only a plugin's instance for the whole server can
                                  example.rbac[admin]   ServerBuilder.enable("admin", example.features#accessLog) (declaration 2)
                                  A server has one authorizer, for every operation. Enable the feature without a name and a scope.""");
        var early = plugin("example.early",
                d -> d.provides(ACCESS_LOG),
                (context, out) -> out.interceptor("x", new Edges()));
        assertThatThrownBy(() -> builder()
                .enable("admin", ACCESS_LOG, new LogSettings("JSON"), OperationScope.ALL)
                .resolve(PluginEnvironment.isolated(early))).isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: example.early[admin]/x is scoped and overrides "
                        + "readBeforeExecution\n");
    }

    @Test
    void aFeatureIsEnabledForTheWholeServerOnceAndANameIsUsedOnce() {
        var log = accessLog("example.log");
        assertThatThrownBy(() -> builder().enable(ACCESS_LOG)
                .enable(ACCESS_LOG, new LogSettings("JSON"))
                .resolve(PluginEnvironment.isolated(log))).isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: feature example.features#accessLog is enabled twice for the whole server
                                  ServerBuilder.enable(example.features#accessLog) (declaration 2)
                                  ServerBuilder.enable(example.features#accessLog) (declaration 3)
                                  A feature is enabled for the whole server once. To enable it again for some operations, give the
                                  second a name and a scope: enable(name, feature, settings, scope).""");
        assertThatThrownBy(() -> builder()
                .enable("a", ACCESS_LOG, new LogSettings("JSON"), OperationScope.ALL)
                .enable("a", ACCESS_LOG, new LogSettings("TEXT"), OperationScope.ALL)
                .resolve(PluginEnvironment.isolated(log))).isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: 2 instances of plugin example.log are named a\n");
        assertThatThrownBy(() -> builder().enable("model:x", ACCESS_LOG, new LogSettings("JSON"), OperationScope.ALL))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aPluginWithTwoFeaturesContributesForWhatWasDeclaredAndIsPlacedOnce() {
        var seen = new ArrayList<Object>();
        var both = plugin("example.both", d -> d.provides(ACCESS_LOG).provides(TRACING), (context, out) -> {
            seen.add(context.declares(ACCESS_LOG));
            seen.add(context.declares(TRACING));
            seen.add(context.settings(TRACING));
            if (context.declares(ACCESS_LOG)) {
                out.interceptor("log", new Transmit());
            }
            if (context.declares(TRACING)) {
                out.interceptor("trace", new Transmit());
            }
        });
        var environment = PluginEnvironment.isolated(both);
        assertThat(transmit(builder().enable(ACCESS_LOG).resolve(environment).report()))
                .containsExactly("example.both/log");
        // Never null, also for the feature that was not declared.
        assertThat(seen).containsExactly(true, false, new TraceSettings(100));
        // Enabled around a registration made by hand: the instance is placed at the first, so both of its
        // contributions come before the interceptor.
        var report = builder().enable(ACCESS_LOG)
                .addInterceptor(new Transmit())
                .enable(TRACING)
                .resolve(environment)
                .report();
        assertThat(transmit(report)).containsExactly("example.both/log", "example.both/trace", "app/interceptor-3");
        assertThat(report.plugins().get(0).origins()).containsExactly(
                "ServerBuilder.enable(example.features#accessLog) (declaration 2)",
                "ServerBuilder.enable(example.features#tracing) (declaration 4)");
        // Added as a plugin: every feature it provides is declared.
        seen.clear();
        builder().addPlugin(both).resolve(PluginEnvironment.isolated());
        assertThat(seen.subList(0, 2)).containsExactly(true, true);
    }

    @Test
    void activatingAPluginByIdDoesNotMakeItTheProvider() {
        var p = accessLog("example.p");
        var q = new OtherPlugin(PluginDescriptor.builder("example.q").provides(ACCESS_LOG).build());
        assertThatThrownBy(() -> builder().provider(ACCESS_LOG, "example.p")
                .enable(ACCESS_LOG)
                .addPlugin(q)
                .resolve(PluginEnvironment.isolated(p))).isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: feature example.features#accessLog is declared on plugin example.q, which is not its provider
                                  provider:  example.p   (chosen with ServerBuilder.provider(example.features#accessLog, "example.p") (call 1))
                                  example.q   ServerBuilder.addPlugin (declaration 3)
                                  Activating a plugin by id declares every feature it provides. Make example.q the provider with
                                  ServerBuilder.provider(<the feature>, "example.q"), or enable its other features by feature instead.""");
        // The same whichever comes first: R requires Q by id, and the application enables the feature.
        var r = plugin("example.r", d -> d.requires("example.q"), (context, out) -> {});
        assertThatThrownBy(() -> builder().provider(ACCESS_LOG, "example.p")
                .addPlugin(r)
                .enable(ACCESS_LOG)
                .resolve(PluginEnvironment.isolated(p, q))).isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("is declared on plugin example.q, which is not its provider")
                .hasMessageContaining("example.q   required by example.r");
    }

    @Test
    void whatAPluginRequiresIsActivatedForTheWholeServerAndComesAfterTheApplicationsInATie() {
        var seen = new ArrayList<Object>();
        var log = plugin("example.log", d -> d.provides(ACCESS_LOG), (context, out) -> {
            seen.add(context.declares(ACCESS_LOG));
            out.interceptor("write", new Transmit());
        });
        var base = plugin("example.base", d -> d, (context, out) -> out.interceptor("base", new Transmit()));
        var needs = plugin("example.needs",
                d -> d.requires(ACCESS_LOG).requires("example.base"),
                (context, out) -> out.interceptor("x", new Transmit()));
        var report = builder().addPlugin(needs)
                .addInterceptor(new Transmit())
                .resolve(PluginEnvironment.isolated(log, base))
                .report();
        assertThat(seen).containsExactly(true);
        // Declared by the application first, in its order; then what exists only because it is required, by id.
        assertThat(transmit(report))
                .containsExactly("example.needs/x", "app/interceptor-3", "example.base/base", "example.log/write");
        assertThat(report.whyBefore("example.base/base", "example.log/write", Point.MODIFY_BEFORE_TRANSMIT))
                .isEqualTo("tie-break: neither was declared by the application; by plugin id");
        assertThat(report.whyBefore("app/interceptor-3", "example.base/base", Point.MODIFY_BEFORE_TRANSMIT))
                .isEqualTo("tie-break: what the application declared comes before what is only required");
        assertThat(report.plugins().get(3).origins())
                .containsExactly("feature example.features#accessLog required by example.needs");
        // The application also declares it: it keeps its place in the application's order.
        var declared = builder().enable(ACCESS_LOG)
                .addPlugin(needs)
                .resolve(PluginEnvironment.isolated(log, base))
                .report();
        assertThat(transmit(declared)).containsExactly("example.log/write", "example.needs/x", "example.base/base");
    }

    @Test
    void everyDeclarationsFeatureIsCheckedAgainstTheContractInWhateverOrder() {
        var log = accessLog("example.log");
        var sameId = Feature.of("example.features#accessLog", TraceSettings.class, new TraceSettings(1));
        var json = new LogSettings("JSON");
        // The valid declaration first, then the one with another settings type; and the other way round.
        assertThatThrownBy(() -> builder().enable("a", ACCESS_LOG, json, OperationScope.ALL)
                .enable("b", sameId, new TraceSettings(2), OperationScope.ALL)
                .resolve(PluginEnvironment.isolated(log))).isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: feature example.features#accessLog is declared with "
                        + "settings type ");
        assertThatThrownBy(() -> builder().enable("b", sameId, new TraceSettings(2), OperationScope.ALL)
                .enable("a", ACCESS_LOG, json, OperationScope.ALL)
                .resolve(PluginEnvironment.isolated(log))).isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: feature example.features#accessLog is declared with "
                        + "settings type ");
        // A descriptor's requirement that arrives after a valid declaration is checked too.
        var needs = plugin("example.needs", d -> d.requires(sameId), (context, out) -> {});
        assertThatThrownBy(() -> builder().enable(ACCESS_LOG).addPlugin(needs).resolve(PluginEnvironment.isolated(log)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("is declared with settings type");
    }

    @Test
    void theCatalogHasOnePluginForEachId() {
        var one = accessLog("example.log");
        var other = new OtherPlugin(PluginDescriptor.builder("example.log").build());
        assertThatThrownBy(() -> builder().resolve(PluginEnvironment.isolated(one, other)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: 2 plugins have the id example.log\n");
        // An object of the same class takes the place of the available one.
        var mine = new ArrayList<String>();
        var supplied = plugin("example.log", d -> d.provides(ACCESS_LOG), (context, out) -> mine.add("supplied"));
        var replaced = builder().addPlugin(supplied).resolve(PluginEnvironment.isolated(one)).report();
        assertThat(mine).containsExactly("supplied");
        // The report says which plugin provides the feature, and that it took the place of the one found.
        assertThat(replaced.features().get(0).why()).isEqualTo("the only plugin that provides it");
        assertThat(replaced.plugins().get(0).implementation())
                .isEqualTo(WiringTest.PLUGIN + ", in place of the one given to the environment (" + Instances.jar(one)
                        + ")");
        assertThatThrownBy(() -> builder().addPlugin(other).resolve(PluginEnvironment.isolated(one)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: plugin example.log was added, and another plugin "
                        + "with that id is available\n");
    }

    @Test
    void aTargetCanNameTheProviderOfAFeature() {
        var log = accessLog("example.log");
        var digest = plugin("example.digest",
                d -> d,
                (context, out) -> out.interceptor("digest", new Transmit())
                        .beforeIfPresent(Target.providerOf(ACCESS_LOG)));
        var with = builder().enable(ACCESS_LOG).addPlugin(digest).resolve(PluginEnvironment.isolated(log)).report();
        assertThat(transmit(with)).containsExactly("example.digest/digest", "example.log/write");
        assertThat(with.whyBefore("example.digest/digest", "example.log/write", Point.MODIFY_BEFORE_TRANSMIT))
                .isEqualTo("rule plugin:example.digest/digest:*:before?:providerOf(example.features#accessLog)");
        // Not declared: the provider is on the classpath, and the target is empty all the same.
        var without = builder().addPlugin(digest).resolve(PluginEnvironment.isolated(log)).report();
        assertThat(without.rules().get(0).detail()).isEqualTo("Feature example.features#accessLog is not declared");
    }

    @Test
    void theOrderPluginsAreFoundInDecidesNothing() {
        var plugins = new ArrayList<ServerPlugin>();
        plugins.add(accessLog("example.log"));
        plugins.add(plugin("example.trace",
                d -> d.provides(TRACING).requires("example.base"),
                (context, out) -> out.interceptor("trace", new AfterAuthentication())));
        plugins.add(plugin("example.base", d -> d, (context, out) -> out.interceptor("base", new Transmit())));
        plugins.add(plugin("example.unused", d -> d, (context, out) -> {}));
        Set<String> texts = new HashSet<>();
        var random = new Random(3);
        for (int i = 0; i < 100; i++) {
            Collections.shuffle(plugins, random);
            texts.add(builder().enable(TRACING)
                    .enable(ACCESS_LOG)
                    .resolve(PluginEnvironment.isolated(plugins))
                    .report()
                    .toString());
        }
        assertThat(texts).hasSize(1);
    }

    @Test
    void aFeaturesIdAndSettingsTypeAreItsContract() {
        assertThatThrownBy(() -> Feature.of("accessLog", LogSettings.class, new LogSettings("x")))
                .isInstanceOf(IllegalArgumentException.class);
        var sameId = Feature.of("example.features#accessLog", TraceSettings.class, new TraceSettings(1));
        assertThat(sameId).isNotEqualTo(ACCESS_LOG);
        assertThatThrownBy(() -> builder().enable(sameId).resolve(PluginEnvironment.isolated(accessLog("example.log"))))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: feature example.features#accessLog is declared with "
                        + "settings type ");
    }
}
