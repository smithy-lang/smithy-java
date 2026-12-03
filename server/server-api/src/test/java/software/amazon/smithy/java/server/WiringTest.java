/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.metrics.MetricsWriterFactory;
import software.amazon.smithy.java.metrics.PropertyKey;
import software.amazon.smithy.java.server.AssemblerTest.AfterAuthentication;
import software.amazon.smithy.java.server.AssemblerTest.Edges;
import software.amazon.smithy.java.server.auth.AuthenticationRequest;
import software.amazon.smithy.java.server.auth.Authenticator;
import software.amazon.smithy.java.server.auth.Authorizer;
import software.amazon.smithy.java.server.interceptors.InputHook;
import software.amazon.smithy.java.server.plugins.AssemblyReport;
import software.amazon.smithy.java.server.plugins.Contributions;
import software.amazon.smithy.java.server.plugins.OperationScope;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
import software.amazon.smithy.java.server.plugins.ServerPolicy;
import software.amazon.smithy.java.server.plugins.ServerSetting;
import software.amazon.smithy.java.server.plugins.Slot;
import software.amazon.smithy.java.server.plugins.Target;
import software.amazon.smithy.model.shapes.ShapeId;

/** What a plugin contributes besides interceptors, and the things a server has one of. */
class WiringTest {

    static final ShapeId BEARER = ShapeId.from("smithy.api#httpBearerAuth");
    static final ShapeId API_KEY = ShapeId.from("smithy.api#httpApiKeyAuth");

    /** A plugin with a descriptor made here. Its class is always the same, so messages are fixed text. */
    record TestPlugin(PluginDescriptor descriptor, BiConsumer<PluginContext, Contributions> body)
            implements ServerPlugin {
        @Override
        public void assemble(PluginContext context, Contributions out) {
            body.accept(context, out);
        }
    }

    static final String PLUGIN = TestPlugin.class.getName();

    static ServerPlugin plugin(String id, BiConsumer<PluginContext, Contributions> body) {
        return new TestPlugin(PluginDescriptor.builder(id).build(), body);
    }

    static ServerPlugin plugin(
            String id,
            UnaryOperator<PluginDescriptor.Builder> descriptor,
            BiConsumer<PluginContext, Contributions> body
    ) {
        return new TestPlugin(descriptor.apply(PluginDescriptor.builder(id)).build(), body);
    }

    record Scheme(ShapeId schemeId) implements Authenticator {
        @Override
        public Identity authenticate(AuthenticationRequest request) {
            return null;
        }
    }

    record Allow(String name) implements Authorizer {
        @Override
        public void authorize(InputHook<?, ?, ?> hook) {}
    }

    static ServerBuilder builder() {
        return Server.builder().addService(AssemblerTest.shop());
    }

    static AssemblyReport.SlotReport slot(AssemblyReport report, Slot slot) {
        return report.slots().stream().filter(s -> s.slot().equals(slot.toString())).findFirst().orElseThrow();
    }

    // ---- slots

    @Test
    void theOnlyOfferOwnsTheSlot() {
        var authorizer = new Allow("rbac");
        var resolved = builder()
                .addPlugin(plugin("example.rbac", (context, out) -> out.authorizer("authorizer", authorizer)))
                .resolve();
        assertThat(resolved.config().authorizer()).isSameAs(authorizer);
        var report = slot(resolved.report(), Slot.AUTHORIZER);
        assertThat(report.owner()).isEqualTo("example.rbac/authorizer");
        assertThat(report.why()).isEqualTo("the only offer");
        assertThat(resolved.report().toString()).contains("Slots\n  Slot.AUTHORIZER   example.rbac/authorizer   "
                + "the only offer\n");
    }

    @Test
    void twoOptionalOffersNeedAChoice() {
        var rbac = new Allow("rbac");
        var acl = new Allow("acl");
        var builder = builder()
                .addPlugin(plugin("example.rbac", (context, out) -> out.authorizer("authorizer", rbac).optional()))
                .addPlugin(plugin("example.tenant-acl",
                        (context, out) -> out.authorizer("authorizer", acl).optional()));
        assertThatThrownBy(builder::resolve).isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: 2 offers for the authorizer and nothing chooses between them
                                  example.rbac/authorizer   offered by plugin example.rbac (ServerBuilder.addPlugin (declaration 2)); optional
                                  example.tenant-acl/authorizer   offered by plugin example.tenant-acl (ServerBuilder.addPlugin (declaration 3)); optional
                                  A server has one authorizer. Choose with ServerBuilder.select(Slot.AUTHORIZER, "<id>"); an optional offer that is not chosen is dropped.""");

        var resolved = builder.select(Slot.AUTHORIZER, "example.tenant-acl/authorizer").resolve();
        assertThat(resolved.config().authorizer()).isSameAs(acl);
        var report = slot(resolved.report(), Slot.AUTHORIZER);
        assertThat(report.owner()).isEqualTo("example.tenant-acl/authorizer");
        assertThat(report.why()).startsWith("selected with ServerBuilder.select(Slot.AUTHORIZER, ");
        assertThat(report.dropped()).containsExactly("example.rbac/authorizer");
    }

    @Test
    void twoOffersThatMustOwnCannotBeCombinedAndNoChoiceIsSuggested() {
        var builder = builder()
                .addPlugin(plugin("example.rbac", (context, out) -> out.authorizer("authorizer", new Allow("a"))))
                .addPlugin(plugin("example.tenant-acl",
                        (context, out) -> out.authorizer("authorizer", new Allow("b"))));
        assertThatThrownBy(builder::resolve).isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: 2 plugins each need to be the authorizer
                                  example.rbac/authorizer   offered by plugin example.rbac (ServerBuilder.addPlugin (declaration 2)); must own
                                  example.tenant-acl/authorizer   offered by plugin example.tenant-acl (ServerBuilder.addPlugin (declaration 3)); must own
                                  A server has one authorizer and neither offer is optional, so no choice makes this valid. Remove one plugin.""");
        // Selecting one does not help: the other still must own.
        assertThatThrownBy(() -> builder.select(Slot.AUTHORIZER, "example.rbac/authorizer").resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: example.tenant-acl/authorizer needs to be the "
                        + "authorizer, and another owner was chosen\n  owner:  example.rbac/authorizer   offered by");
    }

    @Test
    void theApplicationsOwnValueWinsOverOptionalOffersAndNotOverOneThatMustOwn() {
        var own = new Allow("own");
        var resolved = builder()
                .addPlugin(plugin("example.rbac",
                        (context, out) -> out.authorizer("authorizer", new Allow("rbac")).optional()))
                .authorizer(own)
                .resolve();
        assertThat(resolved.config().authorizer()).isSameAs(own);
        var report = slot(resolved.report(), Slot.AUTHORIZER);
        assertThat(report.owner()).isEqualTo("app/authorizer-3");
        assertThat(report.why()).isEqualTo("the application's own");
        assertThat(report.dropped()).containsExactly("example.rbac/authorizer");

        assertThatThrownBy(() -> builder()
                .addPlugin(plugin("example.rbac", (context, out) -> out.authorizer("authorizer", new Allow("rbac"))))
                .authorizer(own)
                .resolve()).isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: example.rbac/authorizer needs to be the authorizer, and another owner was chosen
                                  owner:  app/authorizer-3   ServerBuilder.authorizer (declaration 3), %s   (the application's own)
                                  loses:  example.rbac/authorizer   offered by plugin example.rbac (ServerBuilder.addPlugin (declaration 2)); must own
                                  A server has one authorizer, and a plugin that must own it cannot be left without it. Remove the plugin, or let it be the owner."""
                                .formatted(Allow.class.getName()));
    }

    @Test
    void aSelectionMustNameAnOfferForItsSlotAndCannotContradictAValue() {
        assertThatThrownBy(() -> builder().select(Slot.AUTHORIZER, "example.rbac/authorizer").resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: a selection names no offer for the authorizer
                          ServerBuilder.select(Slot.AUTHORIZER, "example.rbac/authorizer") (call 1)
                          Offers for the authorizer: there are none.""");
        assertThatThrownBy(() -> builder()
                .addPlugin(plugin("example.rbac",
                        (context, out) -> out.authorizer("authorizer", new Allow("rbac")).optional()))
                .authorizer(new Allow("own"))
                .select(Slot.AUTHORIZER, "example.rbac/authorizer")
                .resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: the authorizer was given and another was selected\n");
    }

    @Test
    void authenticatorsHaveOneOwnerPerSchemeAndDifferentSchemesAddUp() {
        var bearer = new Scheme(BEARER);
        var apiKey = new Scheme(API_KEY);
        var resolved = builder()
                .addAuthenticator(bearer)
                .addPlugin(plugin("example.keys", (context, out) -> out.authenticator("keys", apiKey)))
                .resolve();
        assertThat(resolved.config().authenticators()).containsExactly(bearer, apiKey);
        assertThat(slot(resolved.report(), Slot.authenticator(API_KEY)).owner()).isEqualTo("example.keys/keys");
        assertThat(slot(resolved.report(), Slot.authenticator(BEARER)).owner()).isEqualTo("app/authenticator-2");

        assertThatThrownBy(() -> builder()
                .addPlugin(plugin("example.a", (context, out) -> out.authenticator("bearer", new Scheme(BEARER))))
                .addPlugin(plugin("example.b", (context, out) -> out.authenticator("bearer", new Scheme(BEARER))))
                .resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: 2 plugins each need to be the authenticator for "
                        + "scheme smithy.api#httpBearerAuth\n")
                .hasMessageEndingWith("A scheme has one authenticator and neither offer is optional, so no choice "
                        + "makes this valid. Remove one plugin.");
    }

    @Test
    void sinksAddUpInTieKeyOrderAndAFactoryExcludesThem() {
        MetricsSink first = record -> {};
        MetricsSink second = record -> {};
        MetricsSink third = record -> {};
        var key = CountKey.of("WiringTestThrottled");
        var resolved = builder()
                .addPlugin(plugin("example.emf", (context, out) -> {
                    out.metricsSink("emf", second);
                    out.metricKeys(key);
                    out.additionalProtocols(ShapeId.from("example#protocol"));
                }))
                .addMetricsSink(third)
                .resolve();
        assertThat(resolved.config().metricsSinks()).containsExactly(second, third);
        assertThat(resolved.config().metricKeys()).containsExactly(key);
        assertThat(resolved.config().additionalProtocols()).containsExactly(ShapeId.from("example#protocol"));
        assertThat(builder().addMetricsSink(first).addMetricsSink(third).resolve().config().metricsSinks())
                .containsExactly(first, third);

        MetricsWriterFactory factory = () -> null;
        assertThatThrownBy(() -> builder()
                .addPlugin(plugin("example.metrics", (context, out) -> out.metricsFactory("unit", factory)))
                .addMetricsSink(third)
                .resolve()).isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: a metrics sink cannot be combined with a metrics factory
                                  sink:     app/metrics-sink-3   ServerBuilder.addMetricsSink (declaration 3)
                                  factory:  example.metrics/unit   offered by plugin example.metrics (ServerBuilder.addPlugin (declaration 2)); must own   (the only offer)
                                  With a factory the server makes no MetricsRecord for a sink to receive. Write the access log from an
                                  interceptor, or use a writer that feeds both.""");
    }

    @Test
    void contributionsOfAllKindsShareAPluginsLocalIds() {
        assertThatThrownBy(() -> builder().addPlugin(plugin("example.two", (context, out) -> {
            out.interceptor("x", new Edges());
            out.authorizer("x", new Allow("x"));
        })).resolve()).isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: plugin example.two declared 2 contributions with "
                        + "the local id x\n");
    }

    // ---- settings

    @Test
    void aSettingIsTheApplicationsValueThenAPluginsDefaultThenTheServers() {
        var seen = new ArrayList<Object>();
        var plugin = plugin("example.limits",
                d -> d.settingDefault(ServerSetting.REQUEST_TIMEOUT, Duration.ofSeconds(5))
                        .settingDefault(ServerSetting.MAX_CONNECTIONS, 7),
                (context, out) -> {
                    seen.add(context.setting(ServerSetting.REQUEST_TIMEOUT));
                    seen.add(context.setting(ServerSetting.MAX_CONNECTIONS));
                    seen.add(context.setting(ServerSetting.MAX_HEADER_BYTES));
                });
        var resolved = builder().addPlugin(plugin).maxConnections(9).resolve();
        assertThat(resolved.config().requestTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(resolved.config().maxConnections()).isEqualTo(9);
        assertThat(resolved.config().maxHeaderBytes()).isEqualTo(16 * 1024);
        // A plugin sees the final values while it assembles.
        assertThat(seen).containsExactly(Duration.ofSeconds(5), 9, 16 * 1024);
        assertThat(resolved.report().toString()).contains("""
                Settings (the others have the server's defaults)
                  requestTimeout = PT5S   default of plugin example.limits
                  maxConnections = 9   the application
                """);
        // Without plugins, a configuration has the values it always had.
        var plain = builder().toConfig();
        assertThat(plain.requestTimeout()).isNull();
        assertThat(plain.maxRequestBodyBytes()).isEqualTo(8L * 1024 * 1024);
        assertThat(plain.idleTimeout()).isEqualTo(Duration.ofSeconds(60));
        assertThat(plain.headerReadTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(plain.maxConcurrentRequests()).isZero();
        assertThat(plain.shutdownGracePeriod()).isEqualTo(Duration.ofSeconds(10));
        assertThat(plain.authenticationDisabled()).isFalse();
        assertThat(builder().disableAuthentication().toConfig().authenticationDisabled()).isTrue();
    }

    @Test
    void twoPluginsWithDifferentDefaultsNeedTheApplicationToDecide() {
        var builder = builder()
                .addPlugin(plugin("example.b", d -> d.settingDefault(ServerSetting.MAX_CONNECTIONS, 7), (c, o) -> {}))
                .addPlugin(plugin("example.a", d -> d.settingDefault(ServerSetting.MAX_CONNECTIONS, 8), (c, o) -> {}));
        assertThatThrownBy(builder::resolve).isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: 2 plugins have different defaults for setting maxConnections
                                  example.a   8
                                  example.b   7
                                  A setting has one value, and the order of plugins does not choose it. Give the setting a value on the builder.""");
        assertThat(builder.maxConnections(3).resolve().config().maxConnections()).isEqualTo(3);
    }

    @Test
    void aPluginsRequirementIsCheckedAgainstTheFinalValue() {
        var plugin = plugin("example.strict",
                d -> d.settingRequirement(ServerSetting.AUTHENTICATION_DISABLED,
                        disabled -> !disabled,
                        "example.strict needs authentication: do not call disableAuthentication()."),
                (context, out) -> {});
        assertThat(builder().addPlugin(plugin).resolve().config().authenticationDisabled()).isFalse();
        assertThatThrownBy(() -> builder().addPlugin(plugin).disableAuthentication().resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: plugin example.strict does not accept the value of setting authenticationDisabled
                                  authenticationDisabled = true   (the application)
                                  example.strict needs authentication: do not call disableAuthentication().""");
    }

    @Test
    void noDeadlineIsAValueTheApplicationCanInsistOn() {
        var limits = plugin("example.limits",
                d -> d.settingDefault(ServerSetting.REQUEST_TIMEOUT, Duration.ofSeconds(1)),
                (context, out) -> {});
        assertThat(builder().addPlugin(limits).resolve().config().requestTimeout()).isEqualTo(Duration.ofSeconds(1));
        // An explicit null is the application's value, above a plugin's default.
        var resolved = builder().addPlugin(limits).requestTimeout(null).resolve();
        assertThat(resolved.config().requestTimeout()).isNull();
        assertThat(resolved.report().toString()).contains("  requestTimeout = none   the application\n");
        // A plugin can say "no deadline" too.
        var none = plugin("example.none", d -> d.settingDefault(ServerSetting.REQUEST_TIMEOUT, null), (c, o) -> {});
        assertThatThrownBy(() -> builder().addPlugin(limits).addPlugin(none).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("2 plugins have different defaults for setting requestTimeout");
    }

    @Test
    void aSettingAcceptsTheSameValuesWhoeverGivesThem() {
        assertThatThrownBy(() -> PluginDescriptor.builder("example.x")
                .settingDefault(ServerSetting.MAX_CONCURRENT_REQUESTS, -1)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Setting maxConcurrentRequests must not be negative: -1");
        assertThatThrownBy(() -> PluginDescriptor.builder("example.x")
                .settingDefault(ServerSetting.MAX_REQUEST_BODY_BYTES, 0L)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Setting maxRequestBodyBytes must be positive: 0");
        assertThatThrownBy(() -> PluginDescriptor.builder("example.x").settingDefault(ServerSetting.IDLE_TIMEOUT, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                () -> ServerPolicy.builder("example.standard", "1")
                        .lock(ServerSetting.MAX_CONNECTIONS, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theReportAndItsDigestAccountForSinksKeysAndProtocols() {
        var plain = builder().resolve().report();
        MetricsSink sink = record -> {};
        var withSink = builder().addMetricsSink(sink).resolve().report();
        assertThat(withSink.digest()).isNotEqualTo(plain.digest());
        assertThat(withSink.metricsSinks())
                .containsExactly("app/metrics-sink-2   ServerBuilder.addMetricsSink (declaration 2)");
        var key = CountKey.of("WiringTestAccounted");
        var withKey = builder().addMetricsSink(sink).addMetricKeys(key).resolve().report();
        assertThat(withKey.digest()).isNotEqualTo(withSink.digest());
        assertThat(withKey.metricKeys()).containsExactly("count WiringTestAccounted in ONE");
        // A key of another kind with the same name is another key.
        var property = PropertyKey.of("WiringTestAccounted");
        var withProperty = builder().addMetricsSink(sink).addMetricKeys(property).resolve().report();
        assertThat(withProperty.metricKeys()).containsExactly("property WiringTestAccounted");
        assertThat(withProperty.digest()).isNotEqualTo(withKey.digest());
        // Every setting's value is in the digest, the ones the text leaves out too.
        assertThat(plain.settings()).hasSize(ServerSetting.all().size());
        assertThat(builder().maxConnections(ServerSetting.MAX_CONNECTIONS.defaultValue()).resolve().report().settings())
                .extracting(AssemblyReport.SettingReport::value)
                .containsExactlyElementsOf(plain.settings().stream().map(AssemblyReport.SettingReport::value).toList());
        var withProtocol = builder().additionalProtocols(ShapeId.from("example#protocol")).resolve().report();
        assertThat(withProtocol.digest()).isNotEqualTo(plain.digest());
        assertThat(withProtocol.additionalProtocols()).containsExactly("example#protocol");
        // What a plugin contributes besides interceptors is listed under it.
        var report = builder().addPlugin(plugin("example.all", (context, out) -> {
            out.metricsSink("emf", sink);
            out.authorizer("rbac", new Allow("x")).optional();
            out.lifecycle("pool", new LifecycleOrderTest.Named("pool"));
        })).resolve().report();
        assertThat(report.plugins().get(0).others()).containsExactly(
                "example.all/rbac   offer for Slot.AUTHORIZER, optional",
                "example.all/emf   metrics sink",
                "example.all/pool   lifecycle");
        assertThat(report.toString()).contains("""
                      example.all/rbac   offer for Slot.AUTHORIZER, optional
                      example.all/emf   metrics sink
                      example.all/pool   lifecycle
                """).contains("""
                Metrics sinks, in the order they are handed a record
                  1 example.all/emf   plugin example.all (ServerBuilder.addPlugin (declaration 2))
                """);
    }

    @Test
    void aPluginNeverChoosesTheEngine() {
        assertThatThrownBy(() -> PluginDescriptor.builder("example.x").settingDefault(ServerSetting.ENGINE, "netty"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- the engine

    private static Declarations declarations() {
        var declarations = new Declarations();
        declarations.services.add(AssemblerTest.shop());
        return declarations;
    }

    @Test
    void theEngineIsTheHighestPriorityAndATieIsAnError() {
        var low = new TestEngine("low", 1);
        var high = new TestEngine("high", 5);
        var assembly = Assembler.resolve(declarations(), List.of(low, high));
        assertThat(assembly.engine().provider()).isSameAs(high);
        assertThat(assembly.report().engine().why()).isEqualTo("the highest priority found");
        // The order they are found in decides nothing.
        assertThat(Assembler.resolve(declarations(), List.of(high, low)).engine().provider()).isSameAs(high);
        assertThatThrownBy(() -> Assembler.resolve(declarations(), List.of(new TestEngine("b", 5), high)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: 2 server engines share the highest priority (5)
                          b (%1$s, priority 5), high (%1$s, priority 5)
                          Choose one by name with ServerBuilder.engine(name).""".formatted(TestEngine.class.getName()));
    }

    @Test
    void anEngineChosenByNameMustBeFoundOnce() {
        var declarations = declarations();
        declarations.settings.put(ServerSetting.ENGINE, "low");
        var low = new TestEngine("low", 1);
        var assembly = Assembler.resolve(declarations, List.of(new TestEngine("high", 5), low));
        assertThat(assembly.engine().provider()).isSameAs(low);
        assertThat(assembly.report().engine().why()).isEqualTo("named by the application");
        assertThatThrownBy(() -> Assembler.resolve(declarations, List.of(new TestEngine("high", 5))))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: no server engine is named 'low'\n");
        assertThatThrownBy(() -> Assembler.resolve(declarations, List.of(low, new TestEngine("low", 2))))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: 2 server engines are named 'low'\n");
    }

    @Test
    void buildUsesTheEngineThatWasResolvedAndASuppliedOneCountsUnderItsName() {
        var supplied = new TestEngine("mine", 0);
        var resolved = builder().engine(supplied).resolve();
        assertThat(resolved.report().engine().name()).isEqualTo("mine");
        assertThat(resolved.report().engine().why()).isEqualTo("supplied by the application");
        var server = (TestEngine.Created) resolved.build();
        assertThat(server.config()).isSameAs(resolved.config());
        // Found on the test classpath.
        assertThat(builder().resolve().report().engine().name()).isEqualTo("test");
    }

    @Test
    void resolvingNeedsAnEngineAndAConfigurationAloneDoesNot() {
        var assembly = Assembler.resolve(declarations(), List.of());
        assertThat(assembly.engine().provider()).isNull();
        assertThat(assembly.report().engine().why()).isEqualTo("none found");
        assertThat(assembly.engine().missing()).startsWith("No server engine found on the classpath.");
    }

    // ---- requires and conflicts

    @Test
    void aRequiredPluginMustBeAvailableAndItsOriginsAreReported() {
        var tenant = plugin("example.tenant", (context, out) -> out.interceptor("context", new AfterAuthentication()));
        var active = new ArrayList<Boolean>();
        var audit = plugin("example.audit", d -> d.requires("example.tenant"), (context, out) -> {
            active.add(context.isActive("example.tenant"));
            active.add(context.isActive("example.other"));
            assertThat(context.instanceName()).isEmpty();
            assertThat(context.scope()).isSameAs(OperationScope.ALL);
        });
        assertThatThrownBy(() -> builder().addPlugin(audit).resolve()).isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: plugin example.audit requires plugin example.tenant, which is not available
                          example.audit   ServerBuilder.addPlugin (declaration 2), %s
                          plugins found on the classpath: example.audit (provides no feature)
                          Add a dependency on the plugin it requires.""".formatted(PLUGIN));
        var report = builder().addPlugin(audit).addPlugin(tenant).resolve().report();
        assertThat(active).containsExactly(true, false);
        var tenantReport = report.plugins()
                .stream()
                .filter(p -> p.id().equals("example.tenant"))
                .findFirst()
                .orElseThrow();
        assertThat(tenantReport.origins())
                .containsExactly("ServerBuilder.addPlugin (declaration 3)", "required by example.audit");
    }

    @Test
    void conflictingPluginsCannotBothBeActive() {
        var a = plugin("example.a", d -> d.conflictsWith("example.b"), (context, out) -> {});
        var b = plugin("example.b", (context, out) -> {});
        assertThatThrownBy(() -> builder().addPlugin(b).addPlugin(a).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: plugin example.a cannot be combined with plugin example.b
                          example.a   ServerBuilder.addPlugin (declaration 3)
                          example.b   ServerBuilder.addPlugin (declaration 2)
                          example.a declares the conflict. Remove one of the two.""");
        assertThat(builder().addPlugin(a).resolve().report().plugins()).hasSize(1);
    }

    // ---- coverage

    @Test
    void requiresWhereverChecksThatTheTargetRunsWhereverTheBindingDoes() {
        var tenantEverywhere =
                plugin("example.tenant", (context, out) -> out.interceptor("context", new AfterAuthentication()));
        var tenantForMenu = plugin("example.tenant",
                (context, out) -> out.interceptor("context", new AfterAuthentication())
                        .scope(OperationScope.operations(AssemblerTest.GET_MENU)));
        var budget = plugin("example.budget",
                (context, out) -> out.interceptor("check", new AfterAuthentication())
                        .requiresWherever(Target.plugin("example.tenant"), Point.READ_AFTER_AUTHENTICATION));
        builder().addPlugin(budget).addPlugin(tenantEverywhere).resolve();
        assertThatThrownBy(() -> builder().addPlugin(budget).addPlugin(tenantForMenu).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: example.budget/check needs example.tenant at READ_AFTER_AUTHENTICATION wherever it runs itself
                                  requiresWherever(example.tenant, READ_AFTER_AUTHENTICATION) declared by example.budget/check   ServerBuilder.addPlugin (declaration 2), %s
                                  not covered: mock#CreateOrder, mock#Purge
                                  What it names runs for fewer requests than example.budget/check does. Widen its scope, or narrow the scope of example.budget/check."""
                                .formatted(AfterAuthentication.class.getName()));
        // It activates nothing and orders nothing: without the target at all, it is not covered anywhere.
        assertThatThrownBy(() -> builder().addPlugin(budget).resolve()).isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("not covered: mock#GetMenu, mock#CreateOrder, mock#Purge\n")
                .hasMessageEndingWith("Nothing of example.tenant takes part at READ_AFTER_AUTHENTICATION.");
        // Both scoped alike is covered; and the unrouted domain counts.
        var budgetForMenu = plugin("example.budget",
                (context, out) -> out.interceptor("check", new AfterAuthentication())
                        .scope(OperationScope.operations(AssemblerTest.GET_MENU))
                        .requiresWherever(Target.contribution("example.tenant/context"),
                                Point.READ_AFTER_AUTHENTICATION));
        builder().addPlugin(budgetForMenu).addPlugin(tenantForMenu).resolve();
        var endEverywhere = plugin("example.end",
                (context, out) -> out.interceptor("end", new Edges())
                        .requiresWherever(Target.plugin("example.tenant"), Point.READ_AFTER_EXECUTION));
        var tenantEnd = plugin("example.tenant",
                (context, out) -> out.interceptor("end", new AssemblerTest.AfterExecution())
                        .scope((service, operation) -> true));
        assertThatThrownBy(() -> builder().addPlugin(endEverywhere).addPlugin(tenantEnd).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("not covered: requests that are never routed\n");
    }
}
