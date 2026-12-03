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
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.metrics.MetricsWriterFactory;
import software.amazon.smithy.java.server.AssemblerTest.AfterExecution;
import software.amazon.smithy.java.server.AssemblerTest.Edges;
import software.amazon.smithy.java.server.AssemblerTest.Transmit;
import software.amazon.smithy.java.server.ModelFeaturesTest.ModelService;
import software.amazon.smithy.java.server.plugins.AssemblyReport;
import software.amazon.smithy.java.server.plugins.Band;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.PluginEnvironment;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.PolicyContext;
import software.amazon.smithy.java.server.plugins.Rule;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
import software.amazon.smithy.java.server.plugins.ServerPolicy;
import software.amazon.smithy.java.server.plugins.ServerPolicyProvider;
import software.amazon.smithy.java.server.plugins.ServerSetting;
import software.amazon.smithy.java.server.plugins.Slot;
import software.amazon.smithy.java.server.plugins.Target;

/** Policies: which one a server runs under, and what it does to the assembly. */
class PolicyTest {

    /** A provider of a policy with the given id. It counts how often it is asked for its policy. */
    static final class Provider implements ServerPolicyProvider {
        private final String id;
        private final UnaryOperator<ServerPolicy.Builder> statements;
        int asked;

        Provider(String id, UnaryOperator<ServerPolicy.Builder> statements) {
            this.id = id;
            this.statements = statements;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public ServerPolicy policy(PolicyContext context) {
            asked++;
            assertThat(context.services()).isNotEmpty();
            return statements.apply(ServerPolicy.builder(id, "3")).build();
        }
    }

    /** A provider of another class, to stand for a second artifact. */
    record OtherProvider(String id) implements ServerPolicyProvider {
        @Override
        public ServerPolicy policy(PolicyContext context) {
            return ServerPolicy.builder(id, "1").build();
        }
    }

    static final String PROVIDER = Provider.class.getName();

    static Provider standard(UnaryOperator<ServerPolicy.Builder> statements) {
        return new Provider("example.standard", statements);
    }

    static PluginEnvironment environment(ServerPolicyProvider provider, ServerPlugin... plugins) {
        return PluginEnvironment.isolated(List.of(plugins), List.of(provider));
    }

    /** A builder that states the policy the tests use. */
    static ServerBuilder builder() {
        return Server.builder().addService(AssemblerTest.shop()).policy("example.standard");
    }

    static ServerPlugin edges(String id, String localId) {
        return WiringTest.plugin(id, d -> d, (context, out) -> out.interceptor(localId, new Edges()));
    }

    // ---- which policy is in effect

    @Test
    void aPolicyGovernsOnlyAServerThatStatesItsId() {
        var standard = standard(p -> p.require("example.trace"));
        var other = new OtherProvider("acme.standard");
        var environment =
                PluginEnvironment.isolated(List.of(edges("example.trace", "scope")), List.of(standard, other));
        // No id stated: no policy, whatever is present, and nothing it requires is bound.
        var open = Server.builder().addService(AssemblerTest.shop()).resolve(environment).report();
        assertThat(standard.asked).isZero();
        assertThat(open.plugins()).isEmpty();
        assertThat(open.policy().stated()).isNull();
        assertThat(open.policy().notInEffect()).hasSize(2);
        assertThat(open.toString()).contains("""
                Policy: none stated
                Present, not in effect: acme.standard   (%s, %s)
                Present, not in effect: example.standard   (%s, %s)
                """.formatted(OtherProvider.class.getName(), Instances.jar(other), PROVIDER, Instances.jar(standard)));
        // Stated: that one is the policy, and the other has no authority and is never asked.
        var governed = builder().resolve(environment).report();
        assertThat(standard.asked).isEqualTo(1);
        assertThat(governed.plugins()).hasSize(1);
        assertThat(governed.policy().stated()).isEqualTo("example.standard");
        assertThat(governed.policy().statedBy()).containsExactly("ServerBuilder.policy");
        assertThat(governed.policy().version()).isEqualTo("3");
        assertThat(governed.policy().notInEffect()).hasSize(1).first().asString().startsWith("acme.standard");
        assertThat(governed.toString()).startsWith("""
                Policy stated: example.standard   (ServerBuilder.policy)
                Policy in effect: example.standard 3   (%s, %s; explicit environment)
                  require example.trace   bound (given to the environment (%s))
                Present, not in effect: acme.standard   (%s, %s)
                """.formatted(PROVIDER,
                Instances.jar(standard),
                Instances.jar(standard),
                OtherProvider.class.getName(),
                Instances.jar(other)));
        // A server without any policy present says nothing about policies.
        assertThat(Server.builder()
                .addService(AssemblerTest.shop())
                .resolve(PluginEnvironment.isolated())
                .report()
                .toString())
                .doesNotContain("Policy");
    }

    @Test
    void aStatedPolicyThatIsNotPresentFailsTheBuild() {
        assertThatThrownBy(() -> builder()
                .resolve(PluginEnvironment.isolated(List.of(), List.of(new OtherProvider("acme.standard")))))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: this server runs under policy example.standard, stated by ServerBuilder.policy; no such policy is in the environment (present: acme.standard).
                                  Add the policy's artifact. A policy that a server states cannot be left out.""");
        // An explicit environment cannot take a stated id away.
        assertThatThrownBy(() -> builder().resolve(PluginEnvironment.isolated()))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("(present: none)");
    }

    @Test
    void twoProvidersWithOneIdFailTheBuildWhetherOrNotTheIdIsStated() {
        var two =
                PluginEnvironment.isolated(List.of(), List.of(standard(p -> p), new OtherProvider("example.standard")));
        for (var builder : List.of(builder(),
                Server.builder().addService(AssemblerTest.shop()),
                Server.builder().addService(AssemblerTest.shop()).policy("acme.standard"))) {
            assertThatThrownBy(() -> builder.resolve(two)).isInstanceOf(ServerAssemblyException.class)
                    .hasMessageStartingWith("Cannot build server: 2 policy providers have the id example.standard\n");
        }
    }

    @Test
    void twoProvidersOfOneClassWithOneIdAreAnErrorToo() {
        // Two objects of one class can make different policies: neither is chosen by the order they come in.
        var requires = standard(p -> p.require("example.trace"));
        var nothing = standard(p -> p);
        for (var providers : List.of(List.<ServerPolicyProvider>of(requires, nothing),
                List.<ServerPolicyProvider>of(nothing, requires),
                List.<ServerPolicyProvider>of(nothing, nothing))) {
            var environment = PluginEnvironment.isolated(List.of(), providers);
            for (var builder : List.of(builder(),
                    Server.builder().addService(AssemblerTest.shop()),
                    Server.builder().addService(AssemblerTest.shop()).policy("acme.standard"))) {
                assertThatThrownBy(() -> builder.resolve(environment)).isInstanceOf(ServerAssemblyException.class)
                        .hasMessageStartingWith(
                                "Cannot build server: 2 policy providers have the id example.standard\n");
            }
        }
        assertThat(requires.asked + nothing.asked).isZero();
    }

    @Test
    void everyIdStatedMustBeTheSameOne() {
        var generated = new ModelService("CoffeeShop", "GetMenu") {
            @Override
            public String policyId() {
                return "example.standard";
            }
        };
        var billing = new ModelService("Billing", "Pay") {
            @Override
            public String policyId() {
                return "acme.standard";
            }
        };
        var plain = new ModelService("Plain", "Ping");
        var environment = environment(standard(p -> p));
        // A generated service states it; a service that states none can be hosted beside it.
        var report = Server.builder()
                .addService(generated)
                .addService(plain)
                .policy("example.standard")
                .resolve(environment)
                .report();
        assertThat(report.policy().statedBy())
                .containsExactly("generated service mock#CoffeeShop", "ServerBuilder.policy");
        assertThatThrownBy(() -> Server.builder().addService(generated).addService(billing).resolve(environment))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: 2 different policies are stated
                                  acme.standard   stated by generated service mock#Billing
                                  example.standard   stated by generated service mock#CoffeeShop
                                  A server runs under one policy. Services generated for different policies are two servers.""");
        assertThatThrownBy(() -> Server.builder().addService(generated).policy("acme.standard").resolve(environment))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("2 different policies are stated");
        assertThatThrownBy(() -> Server.builder().addService(plain).policy("").resolve(environment))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith(
                        "Cannot build server: a policy id is malformed\n  ''   stated by ServerBuilder.policy");
        // The system property states it for every server of the process.
        System.setProperty(PolicySelection.PROPERTY, "example.standard");
        try {
            var byProperty = Server.builder().addService(plain).resolve(environment).report();
            assertThat(byProperty.policy().statedBy()).containsExactly("-Dsmithy.java.server.policy");
            assertThatThrownBy(() -> Server.builder().addService(billing).resolve(environment))
                    .isInstanceOf(ServerAssemblyException.class)
                    .hasMessageContaining("2 different policies are stated");
        } finally {
            System.clearProperty(PolicySelection.PROPERTY);
        }
    }

    @Test
    void aProviderMakesThePolicyWhoseIdItHas() {
        ServerPolicyProvider wrong = new ServerPolicyProvider() {
            @Override
            public String id() {
                return "example.standard";
            }

            @Override
            public ServerPolicy policy(PolicyContext context) {
                return ServerPolicy.builder("acme.standard", "1").build();
            }
        };
        assertThatThrownBy(() -> builder().resolve(environment(wrong))).isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: the provider of policy example.standard made policy "
                        + "acme.standard\n");
    }

    // ---- what it binds

    @Test
    void requiredPluginsAreBoundAfterTheApplicationsAndCannotBeLeftOut() {
        var policy = standard(p -> p.require("example.trace")
                .bindIfAvailable("example.leak")
                .require("example.metrics")
                .bindIfAvailable("example.absent"));
        MetricsWriterFactory factory = () -> null;
        var trace = edges("example.trace", "scope");
        var leak = edges("example.leak", "scope");
        var metrics =
                WiringTest.plugin("example.metrics", d -> d, (context, out) -> out.metricsFactory("unit", factory));
        var report = builder().addInterceptor(new Edges()).resolve(environment(policy, leak, metrics, trace)).report();
        // The application's first, then the policy's in the policy's order.
        assertThat(AssemblerTest.ids(report, Point.READ_BEFORE_EXECUTION))
                .containsExactly("app/interceptor-2", "example.trace/scope", "example.leak/scope");
        assertThat(report.whyBefore("app/interceptor-2", "example.trace/scope", Point.READ_BEFORE_EXECUTION))
                .isEqualTo("tie-break: what the application declared comes before what only the policy added");
        assertThat(report.whyBefore("example.trace/scope", "example.leak/scope", Point.READ_BEFORE_EXECUTION))
                .isEqualTo("tie-break: added by the policy 1st and 2nd");
        assertThat(report.plugins().get(1).origins()).containsExactly("required by policy example.standard");
        assertThat(report.plugins().get(2).origins()).containsExactly("bound by policy example.standard (available)");
        assertThat(report.policy().statements().get(3)).isEqualTo("bindIfAvailable example.absent   not available");
        // The application also adds it: it keeps its place in the application's order.
        var declared = builder().addPlugin(trace)
                .addInterceptor(new Edges())
                .resolve(environment(policy, leak, metrics))
                .report();
        assertThat(AssemblerTest.ids(declared, Point.READ_BEFORE_EXECUTION))
                .containsExactly("example.trace/scope", "app/interceptor-3", "example.leak/scope");
        assertThatThrownBy(() -> builder().resolve(environment(policy, leak, metrics)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: policy example.standard requires plugin example.trace, "
                        + "which is not in the environment.\n  policy example.standard: require example.trace\n");
    }

    @Test
    void aRequiredPluginMustContributeSomethingThatTakesEffect() {
        var idle = WiringTest.plugin("example.trace",
                d -> d,
                (context, out) -> out.interceptor("scope", new Transmit()).scope((service, operation) -> false));
        assertThatThrownBy(() -> builder().resolve(environment(standard(p -> p.require("example.trace")), idle)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: policy example.standard requires plugin example.trace, "
                        + "and the plugin contributes nothing that takes effect\n");
    }

    @Test
    void aRequiredFeatureBindsItsProviderWithThePolicysSettings() {
        var seen = new ArrayList<Object>();
        var log = WiringTest.plugin("example.log", d -> d.provides(FeaturesTest.ACCESS_LOG), (context, out) -> {
            seen.add(context.settings(FeaturesTest.ACCESS_LOG));
            out.interceptor("write", new Transmit());
        });
        var json = new FeaturesTest.LogSettings("JSON");
        builder().resolve(environment(standard(p -> p.require(FeaturesTest.ACCESS_LOG)
                .settingsDefault(FeaturesTest.ACCESS_LOG, json)), log));
        assertThat(seen).containsExactly(json);
        // A default does not replace the application's settings; a lock refuses them.
        seen.clear();
        var xml = new FeaturesTest.LogSettings("XML");
        builder().enable(FeaturesTest.ACCESS_LOG, xml)
                .resolve(environment(standard(p -> p.settingsDefault(FeaturesTest.ACCESS_LOG, json)), log));
        assertThat(seen).containsExactly(xml);
        var locked = standard(p -> p.lock(FeaturesTest.ACCESS_LOG, json));
        assertThatThrownBy(() -> builder().enable(FeaturesTest.ACCESS_LOG, xml).resolve(environment(locked, log)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: the settings of feature example.features#accessLog are locked by the policy, and the application gave others
                                  policy example.standard: lock(example.features#accessLog, LogSettings[format=JSON])
                                  example.log   ServerBuilder.enable(example.features#accessLog) (declaration 2)   settings: LogSettings[format=XML]
                                  Remove the application's settings.""");
        seen.clear();
        builder().enable(FeaturesTest.ACCESS_LOG)
                .enable(FeaturesTest.ACCESS_LOG.id().isEmpty() ? null : "named",
                        FeaturesTest.ACCESS_LOG,
                        json,
                        software.amazon.smithy.java.server.plugins.OperationScope.ALL)
                .resolve(environment(locked, log));
        // The lock gives the settings of a declaration that gives none, and equal settings pass.
        assertThat(seen).containsExactly(json, json);
    }

    @Test
    void thePolicyChoosesTheProviderOfAFeature() {
        var p = FeaturesTest.accessLog("example.p");
        var q = new FeaturesTest.OtherPlugin(PluginDescriptor
                .builder("example.q")
                .provides(FeaturesTest.ACCESS_LOG)
                .build());
        var byDefault = standard(s -> s.providerDefault(FeaturesTest.ACCESS_LOG, "example.p"));
        var report = builder().enable(FeaturesTest.ACCESS_LOG).resolve(environment(byDefault, p, q)).report();
        assertThat(report.features().get(0).provider()).isEqualTo("example.p");
        // The application's choice comes before a default, and not before a lock.
        assertThat(builder().enable(FeaturesTest.ACCESS_LOG)
                .provider(FeaturesTest.ACCESS_LOG, "example.q")
                .resolve(environment(byDefault, p, q))
                .report()
                .features()
                .get(0)
                .provider()).isEqualTo("example.q");
        var locked = standard(s -> s.provider(FeaturesTest.ACCESS_LOG, "example.p"));
        assertThatThrownBy(() -> builder().enable(FeaturesTest.ACCESS_LOG)
                .provider(FeaturesTest.ACCESS_LOG, "example.q")
                .resolve(environment(locked, p, q))).isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: the policy chooses the provider of feature "
                        + "example.features#accessLog, and the application chose another\n"
                        + "  policy example.standard: provider(example.features#accessLog, example.p)\n");
    }

    @Test
    void whatThePolicyForbidsCannotBeActivatedByAnyRoute() {
        var debug = edges("example.debug", "x");
        var needs = WiringTest.plugin("example.needs", d -> d.requires("example.debug"), (context, out) -> {});
        var forbidsPlugin = standard(p -> p.forbid("example.debug"));
        assertThatThrownBy(() -> builder().addPlugin(needs).resolve(environment(forbidsPlugin, debug)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: policy example.standard forbids plugin example.debug
                          policy example.standard: forbid example.debug
                          example.debug   required by example.needs
                          Remove what activates the plugin.""");
        // Present and not active is not forbidden.
        builder().resolve(environment(forbidsPlugin, debug));
        var forbidsFeature = standard(p -> p.forbid(FeaturesTest.ACCESS_LOG.id()));
        var log = FeaturesTest.accessLog("example.log");
        assertThatThrownBy(() -> builder().addPlugin(log).resolve(environment(forbidsFeature)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: policy example.standard forbids feature "
                        + "example.features#accessLog\n");
    }

    // ---- where it places

    @Test
    void thePolicyPinsContributionsFirstAndLastInItsOwnOrder() {
        var policy = standard(p -> p.require("example.trace")
                .bindIfAvailable("example.leak")
                .enclose(Point.READ_BEFORE_EXECUTION,
                        Point.READ_AFTER_EXECUTION,
                        "example.trace/scope",
                        "example.leak/scope"));
        var trace = edges("example.trace", "scope");
        var leak = edges("example.leak", "scope");
        var early = WiringTest.plugin("example.early",
                d -> d,
                (context, out) -> out.interceptor("x", new Edges()).band(Band.EARLY));
        var late = WiringTest.plugin("example.late",
                d -> d,
                (context, out) -> out.interceptor("x", new AfterExecution()).band(Band.LATE));
        var report = builder().addPlugin(early).addPlugin(late).resolve(environment(policy, trace, leak)).report();
        assertThat(AssemblerTest.ids(report, Point.READ_BEFORE_EXECUTION))
                .containsExactly("example.trace/scope", "example.leak/scope", "example.early/x");
        assertThat(AssemblerTest.ids(report, Point.READ_AFTER_EXECUTION))
                .containsExactly("example.early/x", "example.late/x", "example.leak/scope", "example.trace/scope");
        assertThat(report.order(Point.READ_AFTER_EXECUTION)).extracting(AssemblyReport.Placed::partition)
                .containsExactly("EARLY", "LATE", "suffix", "suffix");
        assertThat(report.whyBefore("example.late/x", "example.leak/scope", Point.READ_AFTER_EXECUTION))
                .isEqualTo("band: example.late/x is in LATE and example.leak/scope is in suffix");
        assertThat(report.whyBefore("example.leak/scope", "example.trace/scope", Point.READ_AFTER_EXECUTION))
                .isEqualTo("rule policy:example.standard:enclose(READ_BEFORE_EXECUTION, READ_AFTER_EXECUTION, "
                        + "example.trace/scope, example.leak/scope)");
        // Without the plugin that is bound only if available, its place is skipped and reported.
        var without = builder().resolve(environment(policy, trace)).report();
        assertThat(AssemblerTest.ids(without, Point.READ_BEFORE_EXECUTION)).containsExactly("example.trace/scope");
        assertThat(without.policy().statements().get(2)).endsWith(
                "skipped for example.leak/scope: plugin example.leak is not available");
        // A name that matches nothing is an error.
        var misspelled =
                standard(p -> p.require("example.trace").pinFirst(Point.READ_BEFORE_EXECUTION, "example.trace/scoop"));
        assertThatThrownBy(() -> builder().resolve(environment(misspelled, trace)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: a placement of the policy names nothing at READ_BEFORE_EXECUTION
                                  policy example.standard: pinFirst(READ_BEFORE_EXECUTION, example.trace/scoop)
                                  example.trace/scoop: there is no such contribution
                                  A placement names a contribution that takes part at its point, so that a misspelled name cannot pass. The policy has to be corrected.""");
    }

    @Test
    void aPinComesBeforeABandOfThePolicyWhicheverIsStatedFirst() {
        var trace = WiringTest.plugin("example.trace", d -> d, (context, out) -> out.interceptor("x", new Transmit()));
        var other = WiringTest.plugin("example.other",
                d -> d,
                (context, out) -> out.interceptor("x", new Transmit()).band(Band.LATE));
        for (UnaryOperator<ServerPolicy.Builder> statements : List.<UnaryOperator<ServerPolicy.Builder>>of(
                p -> p.band(Point.MODIFY_BEFORE_TRANSMIT, "example.trace/x", Band.EARLY)
                        .pinLast(Point.MODIFY_BEFORE_TRANSMIT, "example.trace/x"),
                p -> p.pinLast(Point.MODIFY_BEFORE_TRANSMIT, "example.trace/x")
                        .band(Point.MODIFY_BEFORE_TRANSMIT, "example.trace/x", Band.EARLY))) {
            var report = builder().addPlugin(trace)
                    .addPlugin(other)
                    .resolve(environment(standard(p -> statements.apply(p.require("example.trace")))))
                    .report();
            assertThat(AssemblerTest.ids(report, Point.MODIFY_BEFORE_TRANSMIT))
                    .containsExactly("example.other/x", "example.trace/x");
            assertThat(report.order(Point.MODIFY_BEFORE_TRANSMIT).get(1).partition()).isEqualTo("suffix");
        }
        // First and last at one point is still refused.
        var both = standard(p -> p.require("example.trace")
                .pinFirst(Point.MODIFY_BEFORE_TRANSMIT, "example.trace/x")
                .pinLast(Point.MODIFY_BEFORE_TRANSMIT, "example.trace/x"));
        assertThatThrownBy(() -> builder().resolve(environment(both, trace)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: the policy pins example.trace/x both first and last "
                        + "at MODIFY_BEFORE_TRANSMIT\n");
        // An end of a point is declared once, even with the same list.
        var twice = standard(p -> p.require("example.trace")
                .pinFirst(Point.MODIFY_BEFORE_TRANSMIT, "example.trace/x")
                .pinFirst(Point.MODIFY_BEFORE_TRANSMIT, "example.trace/x"));
        assertThatThrownBy(() -> builder().resolve(environment(twice, trace)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("states the first at MODIFY_BEFORE_TRANSMIT twice");
    }

    @Test
    void noDeadlineIsCheckedAgainstThePolicyLikeAnyValue() {
        var byDefault = standard(p -> p.settingDefault(ServerSetting.REQUEST_TIMEOUT, Duration.ofSeconds(30)));
        assertThat(builder().requestTimeout(null).resolve(environment(byDefault)).config().requestTimeout()).isNull();
        var locked = standard(p -> p.lock(ServerSetting.REQUEST_TIMEOUT, Duration.ofSeconds(30)));
        assertThatThrownBy(() -> builder().requestTimeout(null).resolve(environment(locked)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("setting requestTimeout is locked by the policy");
        // A policy can lock "no deadline".
        var none = standard(p -> p.lock(ServerSetting.REQUEST_TIMEOUT, null));
        assertThat(builder().resolve(environment(none)).config().requestTimeout()).isNull();
        assertThatThrownBy(() -> builder().requestTimeout(Duration.ofSeconds(1)).resolve(environment(none)))
                .isInstanceOf(ServerAssemblyException.class);
    }

    @Test
    void aPluginsRuleCannotReachIntoThePolicysPrefix() {
        var policy =
                standard(p -> p.require("example.trace").pinFirst(Point.READ_BEFORE_EXECUTION, "example.trace/scope"));
        var pushy = WiringTest.plugin("example.pushy",
                d -> d,
                (context, out) -> out.interceptor("x", new Edges())
                        .at(Point.READ_BEFORE_EXECUTION, Rule.before(Target.plugin("example.trace"))));
        assertThatThrownBy(
                () -> builder().addPlugin(pushy).resolve(environment(policy, edges("example.trace", "scope"))))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: ordering rule against a band at READ_BEFORE_EXECUTION
                                  rule plugin:example.pushy/x:READ_BEFORE_EXECUTION:before:example.trace
                                    needs example.pushy/x before example.trace/scope
                                  but example.pushy/x is in band NORMAL and example.trace/scope is in the policy's prefix, and the prefix runs first.
                                  Change one of the bands, or remove or waive the rule.""");
    }

    @Test
    void thePolicyOverridesABandAndAddsRulesThatCannotBeWaived() {
        var a = WiringTest.plugin("example.a", d -> d, (context, out) -> out.interceptor("x", new Transmit()));
        var b = WiringTest.plugin("example.b",
                d -> d,
                (context, out) -> out.interceptor("x", new Transmit()).before(Target.plugin("example.c")));
        var c = WiringTest.plugin("example.c", d -> d, (context, out) -> out.interceptor("x", new Transmit()));
        var policy = standard(p -> p.band(Point.MODIFY_BEFORE_TRANSMIT, "example.c/x", Band.LATE)
                .rule(Point.MODIFY_BEFORE_TRANSMIT, "example.b/x", Rule.before(Target.plugin("example.a")))
                .forbidWaivers("example.b"));
        var builder = builder().addPlugin(a).addPlugin(c).addPlugin(b);
        var report = builder.resolve(environment(policy)).report();
        assertThat(AssemblerTest.ids(report, Point.MODIFY_BEFORE_TRANSMIT))
                .containsExactly("example.b/x", "example.a/x", "example.c/x");
        String rule = "policy:example.standard:example.b/x:MODIFY_BEFORE_TRANSMIT:before:example.a";
        assertThat(report.whyBefore("example.b/x", "example.a/x", Point.MODIFY_BEFORE_TRANSMIT))
                .isEqualTo("rule " + rule);
        assertThat(report.order(Point.MODIFY_BEFORE_TRANSMIT).get(2).band()).isEqualTo(Band.LATE);
        assertThatThrownBy(() -> builder.waiveRule(rule, "no").resolve(environment(policy)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: a rule of the policy cannot be waived\n");
        assertThatThrownBy(() -> builder().addPlugin(a)
                .addPlugin(c)
                .addPlugin(b)
                .waiveRule("plugin:example.b/x:*:before:example.c", "no")
                .resolve(environment(policy))).isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: the policy forbids waiving this rule
                          ServerBuilder.waiveRule("plugin:example.b/x:*:before:example.c", "no") (call 1)
                          policy example.standard: forbidWaivers(example.b)
                          Remove the waiver.""");
    }

    // ---- slots and settings

    @Test
    void thePolicyNamesTheOwnerOfASlot() {
        MetricsWriterFactory factory = () -> null;
        var metrics =
                WiringTest.plugin("example.metrics", d -> d, (context, out) -> out.metricsFactory("unit", factory));
        var other = WiringTest.plugin("example.other",
                d -> d,
                (context, out) -> out.metricsFactory("unit", () -> null).optional());
        var policy = standard(p -> p.require("example.metrics").slot(Slot.METRICS_FACTORY, "example.metrics/unit"));
        var resolved = builder().addPlugin(other).resolve(environment(policy, metrics));
        assertThat(resolved.config().metricsFactory()).isSameAs(factory);
        var slot = WiringTest.slot(resolved.report(), Slot.METRICS_FACTORY);
        assertThat(slot.why())
                .isEqualTo("pinned by policy example.standard: slot(Slot.METRICS_FACTORY, example.metrics/unit)");
        assertThat(slot.dropped()).containsExactly("example.other/unit");
        assertThatThrownBy(() -> builder().metricsFactory(() -> null).resolve(environment(policy, metrics)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: the policy chooses the metrics factory, and the "
                        + "application chose another\n  policy example.standard: slot(Slot.METRICS_FACTORY, "
                        + "example.metrics/unit)\n");
        // The sink the owner of the service adds cannot be combined with the factory the policy pins.
        assertThatThrownBy(() -> builder().addMetricsSink(record -> {}).resolve(environment(policy, metrics)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("a metrics sink cannot be combined with a metrics factory")
                .hasMessageContaining(
                        "(pinned by policy example.standard: slot(Slot.METRICS_FACTORY, example.metrics/unit))");
        var wrong = standard(p -> p.slot(Slot.AUTHORIZER, "example.metrics/unit"));
        assertThatThrownBy(() -> builder().addPlugin(metrics).resolve(environment(wrong)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: the policy's owner of the authorizer is not an offer "
                        + "for it\n");
    }

    @Test
    void thePolicyDefaultsAndLocksSettings() {
        var limits = WiringTest.plugin("example.limits",
                d -> d.settingDefault(ServerSetting.REQUEST_TIMEOUT, Duration.ofSeconds(5))
                        .settingDefault(ServerSetting.MAX_CONNECTIONS, 7),
                (context, out) -> {});
        var policy = standard(p -> p.settingDefault(ServerSetting.REQUEST_TIMEOUT, Duration.ofSeconds(30))
                .settingDefault(ServerSetting.IDLE_TIMEOUT, Duration.ofSeconds(9))
                .lock(ServerSetting.AUTHENTICATION_DISABLED, false)
                .lock(ServerSetting.ENGINE, "test"));
        var resolved = builder().addPlugin(limits).idleTimeout(Duration.ofSeconds(2)).resolve(environment(policy));
        // A lock; the application's value; the policy's default; a plugin's default; the server's default.
        assertThat(resolved.config().authenticationDisabled()).isFalse();
        assertThat(resolved.config().idleTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(resolved.config().requestTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(resolved.config().maxConnections()).isEqualTo(7);
        assertThat(resolved.report().toString()).contains("""
                Settings (the others have the server's defaults)
                  requestTimeout = PT30S   default of policy example.standard
                  idleTimeout = PT2S   the application
                  maxConnections = 7   default of plugin example.limits
                  authenticationDisabled = false   locked by policy example.standard
                  engine = test   locked by policy example.standard
                """);
        assertThat(resolved.report().engine().why()).isEqualTo("named by locked by policy example.standard");
        assertThatThrownBy(() -> builder().disableAuthentication().resolve(environment(policy)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: setting authenticationDisabled is locked by the policy, and the application gave another value
                                  policy example.standard: lock(authenticationDisabled, false)
                                  the application: authenticationDisabled = true
                                  Remove the application's value.""");
        // A supplied engine counts under its name.
        assertThatThrownBy(() -> builder().engine(new TestEngine("mine", 0)).resolve(environment(policy)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("setting engine is locked by the policy");
    }

    // ---- model-declared features under a policy

    @Test
    void aPolicyCanForbidOptingOutAndLocksTheSettingsOfInstancesThatExist() {
        var environmentPlugins = ModelFeaturesTest.rateLimitPlugin();
        var noOptOut = standard(p -> p.forbidModelOptOut());
        assertThatThrownBy(() -> Server.builder()
                .addService(ModelFeaturesTest.coffeeShop())
                .policy("example.standard")
                .disableModelFeature(ModelFeaturesTest.RATE_LIMIT)
                .resolve(environment(noOptOut, environmentPlugins))).isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: policy example.standard forbids opting out of model-declared features
                          ServerBuilder.disableModelFeature(example.features#rateLimit) (declaration 2)
                          policy example.standard: forbidModelOptOut()
                          Remove the call.""");
        var locked = standard(p -> p.lock(ModelFeaturesTest.RATE_LIMIT, new ModelFeaturesTest.RateLimit(200, 200)));
        // The trait on CreateOrder gives other settings than the lock.
        assertThatThrownBy(() -> Server.builder()
                .addService(ModelFeaturesTest.coffeeShop())
                .policy("example.standard")
                .resolve(environment(locked, environmentPlugins))).isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("are locked by the policy, and the application gave others")
                .hasMessageContaining("declared by the model: @example#rateLimit on operation mock#CreateOrder");
        // Superseded by the builder with the locked settings, the model's other settings are not checked.
        Server.builder()
                .addService(ModelFeaturesTest.coffeeShop())
                .policy("example.standard")
                .enable(ModelFeaturesTest.RATE_LIMIT, new ModelFeaturesTest.RateLimit(200, 200))
                .resolve(environment(locked, environmentPlugins));
        // A forbidden feature that the model declares is an error unless it is opted out.
        var forbids = standard(p -> p.forbid(ModelFeaturesTest.RATE_LIMIT.id()));
        assertThatThrownBy(() -> Server.builder()
                .addService(ModelFeaturesTest.coffeeShop())
                .policy("example.standard")
                .resolve(environment(forbids, environmentPlugins))).isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("forbids feature example.features#rateLimit");
        Server.builder()
                .addService(ModelFeaturesTest.coffeeShop())
                .policy("example.standard")
                .disableModelFeature(ModelFeaturesTest.RATE_LIMIT)
                .resolve(environment(forbids, environmentPlugins));
    }

    @Test
    void aPolicyStatesOneThingAboutOneSubject() {
        var twice = standard(p -> p.lock(ServerSetting.MAX_CONNECTIONS, 1).lock(ServerSetting.MAX_CONNECTIONS, 2));
        assertThatThrownBy(() -> builder().resolve(environment(twice))).isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: policy example.standard states the lock of setting "
                        + "maxConnections twice\n");
        var ends = standard(p -> p.pinFirst(Point.READ_BEFORE_EXECUTION, "a/x")
                .enclose(Point.READ_BEFORE_EXECUTION, Point.READ_AFTER_EXECUTION, "b/x"));
        assertThatThrownBy(() -> builder().resolve(environment(ends))).isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("states the first at READ_BEFORE_EXECUTION twice");
    }

    @Test
    void aPluginSeesNothingOfThePolicyButItsEffects() {
        var seen = new ArrayList<Object>();
        var plugin = WiringTest.plugin("example.reads", d -> d, (context, out) -> {
            seen.add(context.setting(ServerSetting.MAX_CONNECTIONS));
            out.interceptor("x", new Transmit());
        });
        builder().resolve(
                environment(standard(p -> p.require("example.reads").lock(ServerSetting.MAX_CONNECTIONS, 12)), plugin));
        assertThat(seen).containsExactly(12);
    }
}
