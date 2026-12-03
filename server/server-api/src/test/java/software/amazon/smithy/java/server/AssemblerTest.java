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
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SchemaIndex;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.java.server.TestStructs.MockApiOperation;
import software.amazon.smithy.java.server.auth.Authorizer;
import software.amazon.smithy.java.server.interceptors.CompletionHook;
import software.amazon.smithy.java.server.interceptors.OperationRequestHook;
import software.amazon.smithy.java.server.interceptors.RequestHook;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.AssemblyReport;
import software.amazon.smithy.java.server.plugins.AssemblyReport.Placed;
import software.amazon.smithy.java.server.plugins.AssemblyReport.RuleOutcome;
import software.amazon.smithy.java.server.plugins.Band;
import software.amazon.smithy.java.server.plugins.Contributions;
import software.amazon.smithy.java.server.plugins.InterceptorBinding;
import software.amazon.smithy.java.server.plugins.InterceptorOrder;
import software.amazon.smithy.java.server.plugins.OperationScope;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.Rule;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
import software.amazon.smithy.java.server.plugins.Target;
import software.amazon.smithy.model.shapes.ShapeId;

/** The resolver for order: bands, rules, the tie key, waivers, the errors with their messages, and the report. */
class AssemblerTest {

    // ---- fixtures

    static final class MockService implements Service {
        private final Schema schema;
        private final List<Operation<?, ?>> operations = new ArrayList<>();

        MockService(String name, String... operationNames) {
            this.schema = Schema.createService(ShapeId.from("mock#" + name));
            for (var operation : operationNames) {
                operations
                        .add(Operation.of(operation, (input, context) -> input, new MockApiOperation(operation), this));
            }
        }

        @Override
        @SuppressWarnings("unchecked")
        public <I extends SerializableStruct, O extends SerializableStruct> Operation<I, O> getOperation(String name) {
            for (var operation : operations) {
                if (operation.name().equals(name)) {
                    return (Operation<I, O>) operation;
                }
            }
            throw new IllegalArgumentException(name);
        }

        @Override
        public List<Operation<? extends SerializableStruct, ? extends SerializableStruct>> getAllOperations() {
            return operations;
        }

        @Override
        public Schema schema() {
            return schema;
        }

        @Override
        public TypeRegistry typeRegistry() {
            return TypeRegistry.EMPTY;
        }

        @Override
        public SchemaIndex schemaIndex() {
            return null;
        }
    }

    static final ShapeId GET_MENU = ShapeId.from("mock#GetMenu");
    static final ShapeId CREATE_ORDER = ShapeId.from("mock#CreateOrder");
    static final ShapeId PURGE = ShapeId.from("mock#Purge");

    static Service shop() {
        return new MockService("Shop", "GetMenu", "CreateOrder", "Purge");
    }

    /** Takes part at MODIFY_BEFORE_TRANSMIT only. */
    static class Transmit implements ServerInterceptor {
        @Override
        public <ResponseT> ResponseT modifyBeforeTransmit(ResponseHook<?, ?, ?, ResponseT> hook) {
            return hook.response();
        }
    }

    /** Takes part at READ_AFTER_AUTHENTICATION only. */
    static class AfterAuthentication implements ServerInterceptor {
        @Override
        public void readAfterAuthentication(OperationRequestHook<?, ?, ?> hook) {}
    }

    /** Takes part at READ_AFTER_ROUTING only. */
    static class AfterRouting implements ServerInterceptor {
        @Override
        public void readAfterRouting(OperationRequestHook<?, ?, ?> hook) {}
    }

    /** Takes part at READ_AFTER_EXECUTION only. */
    static class AfterExecution implements ServerInterceptor {
        @Override
        public void readAfterExecution(CompletionHook hook) {}
    }

    /** Takes part at the first point and the last. */
    static class Edges implements ServerInterceptor {
        @Override
        public void readBeforeExecution(RequestHook<?> hook) {}

        @Override
        public void readAfterExecution(CompletionHook hook) {}
    }

    /** Overrides nothing. */
    static class Nothing implements ServerInterceptor {}

    static ServerPlugin plugin(String id, BiConsumer<PluginContext, Contributions> assemble) {
        var descriptor = PluginDescriptor.builder(id).build();
        return new ServerPlugin() {
            @Override
            public PluginDescriptor descriptor() {
                return descriptor;
            }

            @Override
            public void assemble(PluginContext context, Contributions out) {
                assemble.accept(context, out);
            }
        };
    }

    /** A plugin with one contribution at MODIFY_BEFORE_TRANSMIT. */
    static ServerPlugin transmit(String id, String localId, Consumer<InterceptorBinding> placement) {
        return plugin(id, (context, out) -> placement.accept(out.interceptor(localId, new Transmit())));
    }

    static ServerPlugin transmit(String id, String localId) {
        return transmit(id, localId, binding -> {});
    }

    static List<String> ids(AssemblyReport report, Point point) {
        return report.order(point).stream().map(Placed::id).toList();
    }

    static List<String> ids(InterceptorOrder order, Point point) {
        return order.at(point).stream().map(InterceptorOrder.Entry::id).toList();
    }

    static AssemblyReport.RuleReport rule(AssemblyReport report, String id) {
        return report.rules().stream().filter(rule -> rule.id().equals(id)).findFirst().orElseThrow();
    }

    // ---- the declared order, bands and rules

    @Test
    void withoutBandsOrRulesTheDeclaredOrderDecides() {
        var report = Server.builder()
                .addService(shop())
                .addPlugin(transmit("example.cache-headers", "headers"))
                .addPlugin(transmit("example.security-headers", "headers"))
                .resolve()
                .report();
        assertThat(ids(report, Point.MODIFY_BEFORE_TRANSMIT))
                .containsExactly("example.cache-headers/headers", "example.security-headers/headers");
        assertThat(report.whyBefore("example.cache-headers/headers",
                "example.security-headers/headers",
                Point.MODIFY_BEFORE_TRANSMIT)).isEqualTo("tie-break: declared 2nd and 3rd");

        var reversed = Server.builder()
                .addService(shop())
                .addPlugin(transmit("example.security-headers", "headers"))
                .addPlugin(transmit("example.cache-headers", "headers"))
                .resolve()
                .report();
        assertThat(ids(reversed, Point.MODIFY_BEFORE_TRANSMIT))
                .containsExactly("example.security-headers/headers", "example.cache-headers/headers");
        assertThat(reversed.digest()).isNotEqualTo(report.digest());
        // Asked the other way round, it says which runs first.
        assertThat(reversed.whyBefore("example.cache-headers/headers",
                "example.security-headers/headers",
                Point.MODIFY_BEFORE_TRANSMIT))
                .isEqualTo("no: example.security-headers/headers runs before example.cache-headers/headers at "
                        + "MODIFY_BEFORE_TRANSMIT (tie-break: declared 2nd and 3rd)");
    }

    @Test
    void handRegistrationsAndPluginsShareOneDeclaredOrder() {
        var resolved = Server.builder()
                .addService(shop())
                .addInterceptor(new Transmit())
                .addPlugin(transmit("example.a", "x"))
                .addInterceptor("named", new Transmit(), binding -> {})
                .addPlugin(plugin("example.b", (context, out) -> {
                    out.interceptor("first", new Transmit());
                    out.interceptor("second", new Transmit());
                }))
                .resolve();
        assertThat(ids(resolved.report(), Point.MODIFY_BEFORE_TRANSMIT)).containsExactly(
                "app/interceptor-2",
                "example.a/x",
                "app/named",
                "example.b/first",
                "example.b/second");
        assertThat(ids(resolved.config().interceptorOrder(), Point.MODIFY_BEFORE_TRANSMIT))
                .isEqualTo(ids(resolved.report(), Point.MODIFY_BEFORE_TRANSMIT));
        assertThat(resolved.report().whyBefore("example.b/first", "example.b/second", Point.MODIFY_BEFORE_TRANSMIT))
                .isEqualTo("tie-break: the 1st and 2nd contributions of example.b");
        assertThat(resolved.report().order(Point.MODIFY_BEFORE_TRANSMIT).get(0).why()).isNull();
        assertThat(resolved.report().order(Point.MODIFY_BEFORE_TRANSMIT).get(1).why())
                .isEqualTo("tie-break: declared 2nd and 3rd");
        assertThat(resolved.report().plugins()).extracting(AssemblyReport.PluginReport::id)
                .containsExactly("app", "example.a", "app", "example.b");
    }

    @Test
    void aRuleOverridesTheDeclaredOrder() {
        var integrity = transmit("example.integrity",
                "digest",
                binding -> binding.at(Point.MODIFY_BEFORE_TRANSMIT,
                        Rule.afterIfPresent(Target.plugin("example.compression"))));
        var report = Server.builder()
                .addService(shop())
                .addPlugin(integrity)
                .addPlugin(transmit("example.compression", "body"))
                .resolve()
                .report();
        assertThat(ids(report, Point.MODIFY_BEFORE_TRANSMIT))
                .containsExactly("example.compression/body", "example.integrity/digest");
        String id = "plugin:example.integrity/digest:MODIFY_BEFORE_TRANSMIT:after?:example.compression";
        assertThat(
                report.whyBefore("example.compression/body", "example.integrity/digest", Point.MODIFY_BEFORE_TRANSMIT))
                .isEqualTo("rule " + id);
        assertThat(rule(report, id).outcome()).isEqualTo(RuleOutcome.APPLIED);
        assertThat(rule(report, id).points().get(0).targets()).containsExactly("example.compression/body");

        // Without the target, a tolerant rule is dropped and reported.
        var alone = Server.builder().addService(shop()).addPlugin(integrity).resolve().report();
        assertThat(rule(alone, id).outcome()).isEqualTo(RuleOutcome.DROPPED);
        assertThat(rule(alone, id).detail()).isEqualTo("Plugin example.compression is not active");
    }

    @Test
    void aStrictRuleWhoseTargetIsAbsentFailsTheBuild() {
        var integrity = transmit("example.integrity",
                "digest",
                binding -> binding.at(Point.MODIFY_BEFORE_TRANSMIT, Rule.after(Target.plugin("example.compression"))));
        assertThatThrownBy(() -> Server.builder().addService(shop()).addPlugin(integrity).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: ordering rule with nothing to order against at MODIFY_BEFORE_TRANSMIT
                                  rule plugin:example.integrity/digest:MODIFY_BEFORE_TRANSMIT:after:example.compression
                                    declared by example.integrity/digest   ServerBuilder.addPlugin (declaration 2), %s
                                  Plugin example.compression is not active.
                                  Add what the rule names, or declare the rule with afterIfPresent if the order only matters when it is there,
                                  or waive the rule by its id with ServerBuilder.waiveRule(id, reason)."""
                                .formatted(Transmit.class.getName()));

        // The plugin is there but contributes nothing at the point.
        var elsewhere = plugin("example.compression", (context, out) -> out.interceptor("early", new AfterRouting()));
        assertThatThrownBy(
                () -> Server.builder().addService(shop()).addPlugin(integrity).addPlugin(elsewhere).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("No contribution of plugin example.compression takes part at "
                        + "MODIFY_BEFORE_TRANSMIT.");

        // A contribution that does not exist.
        var misspelled = transmit("example.integrity",
                "digest",
                binding -> binding.before(Target.contribution("example.compresion/body")));
        assertThatThrownBy(() -> Server.builder()
                .addService(shop())
                .addPlugin(misspelled)
                .addPlugin(transmit("example.compression", "body"))
                .resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: ordering rule with nothing to order against\n"
                        + "  rule plugin:example.integrity/digest:*:before:example.compresion/body\n")
                .hasMessageContaining("There is no contribution example.compresion/body.")
                .hasMessageContaining("beforeIfPresent");
    }

    @Test
    void aRuleForEveryPointHoldsWhereBothTakePart() {
        var tracer = plugin("example.trace",
                (context, out) -> out.interceptor("scope", new Edges()).before(Target.plugin("example.audit")));
        var audit = plugin("example.audit", (context, out) -> {
            out.interceptor("start", new Edges());
            out.interceptor("transmit", new Transmit());
        });
        var report = Server.builder().addService(shop()).addPlugin(audit).addPlugin(tracer).resolve().report();
        assertThat(ids(report, Point.READ_BEFORE_EXECUTION)).containsExactly("example.trace/scope",
                "example.audit/start");
        assertThat(ids(report, Point.READ_AFTER_EXECUTION)).containsExactly("example.trace/scope",
                "example.audit/start");
        var applied = rule(report, "plugin:example.trace/scope:*:before:example.audit");
        assertThat(applied.points()).extracting(AssemblyReport.RuleAtPoint::point)
                .containsExactly(Point.READ_BEFORE_EXECUTION, Point.READ_AFTER_EXECUTION);

        // The strict form needs one common point at least; the tolerant one is dropped without.
        var onlyTransmit = transmit("example.audit", "transmit");
        assertThatThrownBy(
                () -> Server.builder().addService(shop()).addPlugin(onlyTransmit).addPlugin(tracer).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("No contribution of plugin example.audit takes part at any point where "
                        + "example.trace/scope takes part.");
        var tolerant = plugin("example.trace",
                (context, out) -> out.interceptor("scope", new Edges())
                        .beforeIfPresent(Target.plugin("example.audit")));
        var dropped =
                Server.builder().addService(shop()).addPlugin(onlyTransmit).addPlugin(tolerant).resolve().report();
        assertThat(rule(dropped, "plugin:example.trace/scope:*:before?:example.audit").outcome())
                .isEqualTo(RuleOutcome.DROPPED);
    }

    @Test
    void oneInterceptorCanBeFirstAtOnePointAndLastAtAnother() {
        var tracer = plugin("example.trace",
                (context, out) -> out.interceptor("scope", new Edges())
                        .at(Point.READ_BEFORE_EXECUTION, Rule.beforeIfPresent(Target.plugin("example.audit")))
                        .at(Point.READ_AFTER_EXECUTION, Rule.afterIfPresent(Target.plugin("example.audit"))));
        var audit = plugin("example.audit", (context, out) -> out.interceptor("capture", new Edges()));
        var report = Server.builder().addService(shop()).addPlugin(audit).addPlugin(tracer).resolve().report();
        assertThat(ids(report, Point.READ_BEFORE_EXECUTION)).containsExactly("example.trace/scope",
                "example.audit/capture");
        assertThat(ids(report, Point.READ_AFTER_EXECUTION)).containsExactly("example.audit/capture",
                "example.trace/scope");
    }

    @Test
    void bandsPartitionAPointAndARuleTheyImplyIsNoted() {
        var report = Server.builder()
                .addService(shop())
                .addPlugin(transmit("example.late", "x", binding -> binding.band(Band.LATE)))
                .addPlugin(transmit("example.normal", "x", binding -> binding.after(Target.plugin("example.early"))))
                .addPlugin(
                        transmit("example.early", "x", binding -> binding.at(Point.MODIFY_BEFORE_TRANSMIT, Band.EARLY)))
                .addInterceptor(new Transmit())
                .resolve()
                .report();
        assertThat(ids(report, Point.MODIFY_BEFORE_TRANSMIT))
                .containsExactly("example.early/x", "example.normal/x", "app/interceptor-5", "example.late/x");
        assertThat(report.order(Point.MODIFY_BEFORE_TRANSMIT)).extracting(Placed::band)
                .containsExactly(Band.EARLY, Band.NORMAL, Band.NORMAL, Band.LATE);
        assertThat(report.whyBefore("example.early/x", "example.normal/x", Point.MODIFY_BEFORE_TRANSMIT))
                .isEqualTo("band: example.early/x is in EARLY and example.normal/x is in NORMAL");
        var implied = rule(report, "plugin:example.normal/x:*:after:example.early");
        assertThat(implied.outcome()).isEqualTo(RuleOutcome.APPLIED);
        assertThat(implied.points().get(0).impliedByBands()).containsExactly("example.early/x");
    }

    @Test
    void aRuleAgainstABandFailsTheBuild() {
        var normalize = plugin("example.normalize",
                (context, out) -> out.interceptor("headers", new Transmit())
                        .at(Point.MODIFY_BEFORE_TRANSMIT, Rule.before(Target.plugin("example.signing"))));
        var signing = plugin("example.signing",
                (context, out) -> out.interceptor("metadata", new Transmit()).band(Band.EARLY));
        assertThatThrownBy(() -> Server.builder().addService(shop()).addPlugin(normalize).addPlugin(signing).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: ordering rule against a band at MODIFY_BEFORE_TRANSMIT
                                  rule plugin:example.normalize/headers:MODIFY_BEFORE_TRANSMIT:before:example.signing
                                    needs example.normalize/headers before example.signing/metadata
                                  but example.normalize/headers is in band NORMAL and example.signing/metadata is in band EARLY, and EARLY runs first.
                                  Change one of the bands, or remove or waive the rule.""");
    }

    @Test
    void aRuleCanMoveAThirdContributionAndTheReportCallsThatATieBreak() {
        // Declared A, B, C with "C before A": the order is B, C, A.
        var report = Server.builder()
                .addService(shop())
                .addPlugin(transmit("example.a", "x"))
                .addPlugin(transmit("example.b", "x"))
                .addPlugin(transmit("example.c", "x", binding -> binding.before(Target.plugin("example.a"))))
                .resolve()
                .report();
        assertThat(ids(report, Point.MODIFY_BEFORE_TRANSMIT))
                .containsExactly("example.b/x", "example.c/x", "example.a/x");
        assertThat(report.whyBefore("example.c/x", "example.a/x", Point.MODIFY_BEFORE_TRANSMIT))
                .isEqualTo("rule plugin:example.c/x:*:before:example.a");
        assertThat(report.whyBefore("example.b/x", "example.c/x", Point.MODIFY_BEFORE_TRANSMIT))
                .isEqualTo("tie-break: declared 3rd and 4th");
        // B before A is not something the rule requires: A was waiting for C.
        assertThat(report.whyBefore("example.b/x", "example.a/x", Point.MODIFY_BEFORE_TRANSMIT))
                .isEqualTo("tie-break: declared 3rd and 2nd; example.a/x was waiting for example.c/x "
                        + "(rule plugin:example.c/x:*:before:example.a)");
    }

    @Test
    void aPathOfRulesIsReportedRuleByRule() {
        var report = Server.builder()
                .addService(shop())
                .addPlugin(transmit("example.a", "x", binding -> binding.after(Target.plugin("example.b"))))
                .addPlugin(transmit("example.b", "x", binding -> binding.after(Target.plugin("example.c"))))
                .addPlugin(transmit("example.c", "x"))
                .resolve()
                .report();
        assertThat(ids(report, Point.MODIFY_BEFORE_TRANSMIT))
                .containsExactly("example.c/x", "example.b/x", "example.a/x");
        assertThat(report.whyBefore("example.c/x", "example.a/x", Point.MODIFY_BEFORE_TRANSMIT))
                .isEqualTo("rules plugin:example.b/x:*:after:example.c, then plugin:example.a/x:*:after:example.b");
    }

    @Test
    void targetsNameAPluginOrOneContributionAndNeverTheDeclaringOne() {
        var report = Server.builder()
                .addService(shop())
                .addInterceptor("first", new Transmit(), binding -> {})
                .addPlugin(plugin("example.two", (context, out) -> {
                    out.interceptor("a", new Transmit());
                    // Names its own plugin: ordered against its siblings, not against itself.
                    out.interceptor("b", new Transmit()).before(Target.plugin("example.two"));
                    out.interceptor("c", new Transmit());
                }))
                .addInterceptor("last", new Transmit(), binding -> binding.before(Target.contribution("example.two/c")))
                .addInterceptor("before-all-by-hand",
                        new Transmit(),
                        binding -> binding.before(Target.plugin("app")))
                .resolve()
                .report();
        assertThat(ids(report, Point.MODIFY_BEFORE_TRANSMIT)).containsExactly(
                "example.two/b",
                "example.two/a",
                "app/before-all-by-hand",
                "app/first",
                "app/last",
                "example.two/c");
        assertThat(rule(report, "plugin:example.two/b:*:before:example.two").points().get(0).targets())
                .containsExactly("example.two/a", "example.two/c");
        assertThat(rule(report, "plugin:app/before-all-by-hand:*:before:app").points().get(0).targets())
                .containsExactly("app/first", "app/last");
    }

    // ---- cycles

    @Test
    void aCycleFailsTheBuildAndNamesEveryRuleOnIt() {
        var audit = plugin("example.audit",
                (context, out) -> out.interceptor("capture", new AfterAuthentication())
                        .at(Point.READ_AFTER_AUTHENTICATION, Rule.before(Target.plugin("example.tenant"))));
        var tenant = plugin("example.tenant",
                (context, out) -> out.interceptor("context", new AfterAuthentication())
                        .at(Point.READ_AFTER_AUTHENTICATION, Rule.before(Target.plugin("example.audit"))));
        assertThatThrownBy(() -> Server.builder().addService(shop()).addPlugin(audit).addPlugin(tenant).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: ordering cycle at READ_AFTER_AUTHENTICATION (band NORMAL)
                          example.audit/capture before example.tenant/context
                              rule plugin:example.audit/capture:READ_AFTER_AUTHENTICATION:before:example.tenant
                          example.tenant/context before example.audit/capture
                              rule plugin:example.tenant/context:READ_AFTER_AUTHENTICATION:before:example.audit
                          These rules cannot all hold in one order. The order the plugins were declared in is only a
                          tie-break and cannot settle it. Remove one of the plugins, or waive one rule by its id
                          with ServerBuilder.waiveRule(id, reason).""");
    }

    @Test
    void theWitnessOfACycleIsACycleEvenIfTheSmallestKeyIsOnlyDownstreamOfIt() {
        // A is declared first and is only downstream of the cycle between B and C.
        var a = plugin("example.a", (context, out) -> out.interceptor("x", new AfterRouting()));
        var b = plugin("example.b",
                (context, out) -> out.interceptor("x", new AfterRouting()).before(Target.plugin("example.c")));
        var c = plugin("example.c",
                (context, out) -> out.interceptor("x", new AfterRouting())
                        .before(Target.plugin("example.b"))
                        .before(Target.plugin("example.a")));
        assertThatThrownBy(() -> Server.builder().addService(shop()).addPlugin(a).addPlugin(b).addPlugin(c).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("""
                        Cannot build server: ordering cycle at READ_AFTER_ROUTING (band NORMAL)
                          example.b/x before example.c/x
                              rule plugin:example.b/x:*:before:example.c
                          example.c/x before example.b/x
                              rule plugin:example.c/x:*:before:example.b
                          These rules""")
                .hasMessageNotContaining("example.a");
    }

    @Test
    void aCycleAmongContributionsThatNeverMeetStillFailsAndSaysSo() {
        var a = plugin("example.a",
                (context, out) -> out.interceptor("x", new AfterRouting())
                        .scope(OperationScope.operations(GET_MENU))
                        .before(Target.plugin("example.b")));
        var b = plugin("example.b",
                (context, out) -> out.interceptor("x", new AfterRouting()).before(Target.plugin("example.c")));
        var c = plugin("example.c",
                (context, out) -> out.interceptor("x", new AfterRouting())
                        .scope(OperationScope.operations(CREATE_ORDER, PURGE))
                        .before(Target.plugin("example.a")));
        assertThatThrownBy(() -> Server.builder().addService(shop()).addPlugin(a).addPlugin(b).addPlugin(c).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: ordering cycle at READ_AFTER_ROUTING (band NORMAL)\n"
                        + "  example.a/x before example.b/x\n")
                .hasMessageEndingWith("  with ServerBuilder.waiveRule(id, reason).\n"
                        + "  No operation runs all of these (scopes: example.a/x: routed: 1 operation (mock#GetMenu); "
                        + "not before routing; not unrouted; example.b/x: every request; example.c/x: routed: 2 "
                        + "operations (mock#CreateOrder, mock#Purge); not before routing; not unrouted); the server "
                        + "still needs one order per point.");
    }

    // ---- waivers

    @Test
    void aWaiverRemovesOneRuleAndTheReportShowsIt() {
        var audit = plugin("example.audit",
                (context, out) -> out.interceptor("capture", new AfterAuthentication())
                        .at(Point.READ_AFTER_AUTHENTICATION, Rule.before(Target.plugin("example.tenant"))));
        var tenant = plugin("example.tenant",
                (context, out) -> out.interceptor("context", new AfterAuthentication())
                        .at(Point.READ_AFTER_AUTHENTICATION, Rule.before(Target.plugin("example.audit"))));
        String waived = "plugin:example.tenant/context:READ_AFTER_AUTHENTICATION:before:example.audit";
        var report = Server.builder()
                .addService(shop())
                .addPlugin(audit)
                .addPlugin(tenant)
                .waiveRule(waived, "audit must see the tenant's decision")
                .resolve()
                .report();
        assertThat(ids(report, Point.READ_AFTER_AUTHENTICATION))
                .containsExactly("example.audit/capture", "example.tenant/context");
        assertThat(rule(report, waived).outcome()).isEqualTo(RuleOutcome.WAIVED);
        assertThat(rule(report, waived).detail()).isEqualTo("audit must see the tenant's decision");
        assertThat(report.toString()).contains(waived + "   waived with ServerBuilder.waiveRule: audit must see");
    }

    @Test
    void aWaivedStrictRuleWhoseTargetIsAbsentDoesNotFail() {
        var integrity =
                transmit("example.integrity", "digest", binding -> binding.after(Target.plugin("example.gone")));
        var report = Server.builder()
                .addService(shop())
                .addPlugin(integrity)
                .waiveRule("plugin:example.integrity/digest:*:after:example.gone", "the plugin was retired")
                .resolve()
                .report();
        assertThat(report.rules()).extracting(AssemblyReport.RuleReport::outcome).containsExactly(RuleOutcome.WAIVED);
    }

    @Test
    void aWaiverThatMatchesNoDeclaredRuleFailsTheBuild() {
        var integrity = transmit("example.integrity",
                "digest",
                binding -> binding.afterIfPresent(Target.plugin("example.compression")));
        // Written for the strict rule; the rule is tolerant now, which is another id.
        assertThatThrownBy(() -> Server.builder()
                .addService(shop())
                .addPlugin(integrity)
                .waiveRule("plugin:example.integrity/digest:*:after:example.compression", "old")
                .resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: a waiver matches no declared rule
                                  ServerBuilder.waiveRule("plugin:example.integrity/digest:*:after:example.compression", "old") (call 1)
                                  A waiver names one declared rule by its whole id, and a rule that changed has another id. Remove the waiver,
                                  or name one of the declared rules:
                                    plugin:example.integrity/digest:*:after?:example.compression""");
        assertThatThrownBy(() -> Server.builder().addService(shop()).waiveRule("plugin:x/y:*:after:z", "old").resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageEndingWith("or name one of the declared rules: there are none.");
        assertThatThrownBy(() -> Server.builder()
                .addService(shop())
                .addPlugin(integrity)
                .waiveRule("plugin:example.integrity/digest:*:after?:example.compression", "one")
                .waiveRule("plugin:example.integrity/digest:*:after?:example.compression", "two")
                .resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: a rule is waived twice\n");
    }

    @Test
    void aRuleOfABindingThatTakesPartNowhereCanBeWaivedAndIsOtherwiseDropped() {
        var nowhere = plugin("example.nowhere",
                (context, out) -> out.interceptor("x", new AfterRouting())
                        .scope((service, operation) -> false)
                        .after(Target.plugin("example.gone")));
        String id = "plugin:example.nowhere/x:*:after:example.gone";
        var dropped = Server.builder().addService(shop()).addPlugin(nowhere).resolve().report();
        assertThat(rule(dropped, id).outcome()).isEqualTo(RuleOutcome.DROPPED);
        assertThat(rule(dropped, id).detail()).isEqualTo("example.nowhere/x takes part in no request");
        assertThat(dropped.ineffective()).hasSize(1)
                .first()
                .asString()
                .startsWith("example.nowhere/x: no request reaches");
        assertThat(dropped.order(Point.READ_AFTER_ROUTING)).isEmpty();
        var waived = Server.builder().addService(shop()).addPlugin(nowhere).waiveRule(id, "unused").resolve().report();
        assertThat(rule(waived, id).outcome()).isEqualTo(RuleOutcome.WAIVED);
    }

    @Test
    void aContributionThatTakesPartNowhereIsNoTarget() {
        var nowhere = plugin("example.nowhere",
                (context, out) -> out.interceptor("x", new AfterRouting()).scope((service, operation) -> false));
        var nothing = plugin("example.nothing", (context, out) -> out.interceptor("x", new Nothing()));
        var strict = plugin("example.strict",
                (context, out) -> out.interceptor("x", new AfterRouting()).after(Target.plugin("example.nowhere")));
        assertThatThrownBy(() -> Server.builder().addService(shop()).addPlugin(nowhere).addPlugin(strict).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("Plugin example.nowhere has no other contribution that takes part in a request.");
        var report = Server.builder().addService(shop()).addPlugin(nothing).resolve().report();
        assertThat(report.ineffective())
                .containsExactly("example.nothing/x: its interceptor overrides no hook and wraps no call");
    }

    @Test
    void aRuleAtAPointWhereItsOwnScopeLeavesNothingIsDropped() {
        // Overrides the completion hook, is scoped to nothing routed, and asked only for the hooks before routing.
        var scoped = plugin("example.scoped",
                (context, out) -> out.interceptor("x", new Edges())
                        .scope((service, operation) -> false)
                        .alsoBeforeRouting()
                        .at(Point.READ_AFTER_EXECUTION, Rule.after(Target.plugin("example.gone"))));
        var report = Server.builder().addService(shop()).addPlugin(scoped).resolve().report();
        var dropped = rule(report, "plugin:example.scoped/x:READ_AFTER_EXECUTION:after:example.gone");
        assertThat(dropped.outcome()).isEqualTo(RuleOutcome.DROPPED);
        assertThat(dropped.detail()).isEqualTo("example.scoped/x takes part in no request at READ_AFTER_EXECUTION");
        assertThat(ids(report, Point.READ_BEFORE_EXECUTION)).containsExactly("example.scoped/x");
        assertThat(report.participation("example.scoped/x").beforeRouting()).isTrue();
        assertThat(report.participation("example.scoped/x").unrouted()).isFalse();
    }

    // ---- what a plugin may not declare

    @Test
    void twoPluginsWithOneIdAreRefused() {
        var first = transmit("example.audit", "x");
        var second = transmit("example.audit", "y");
        assertThatThrownBy(() -> Server.builder().addService(shop()).addPlugin(first).addPlugin(second).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: 2 plugins were added with the id example.audit
                          ServerBuilder.addPlugin (declaration 2), %s
                          ServerBuilder.addPlugin (declaration 3), %s
                          A plugin is added once, and an id names one plugin. Remove one of the calls."""
                        .formatted(first.getClass().getName(), second.getClass().getName()));
        assertThatThrownBy(() -> Server.builder().addService(shop()).addPlugin(first).addPlugin(first).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("2 plugins were added with the id example.audit");
    }

    @Test
    void aPluginsLocalIdsAreUniqueAndItsIdIsNotTheApplications() {
        var twice = plugin("example.audit", (context, out) -> {
            out.interceptor("capture", new Transmit());
            out.interceptor("capture", new AfterRouting());
        });
        assertThatThrownBy(() -> Server.builder().addService(shop()).addPlugin(twice).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: plugin example.audit declared 2 contributions with the local id capture
                          ServerBuilder.addPlugin (declaration 2), %s
                          A local id names one contribution of a plugin.""".formatted(twice.getClass().getName()));
        assertThatThrownBy(() -> PluginDescriptor.builder("app")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PluginDescriptor.builder("Example.Audit"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PluginDescriptor.builder("example/audit"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(PluginDescriptor.builder("example.otel-tracing").build().id()).isEqualTo("example.otel-tracing");
    }

    @Test
    void aRuleAtAPointTheInterceptorDoesNotTakePartInIsRefused() {
        var wrong = plugin("example.audit",
                (context, out) -> out.interceptor("capture", new Transmit())
                        .at(Point.INTERCEPT_CALL, Rule.beforeIfPresent(Target.plugin("example.other"))));
        assertThatThrownBy(() -> Server.builder().addService(shop()).addPlugin(wrong).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: example.audit/capture names a point it does not take part in
                                  example.audit/capture   ServerBuilder.addPlugin (declaration 2), %s
                                  at(INTERCEPT_CALL, before?:example.other): the interceptor does not wrap calls (interceptCalls() is false)
                                  It takes part in: [MODIFY_BEFORE_TRANSMIT]."""
                                .formatted(Transmit.class.getName()));
    }

    @Test
    void aPluginsScopedContributionFollowsTheScopeRule() {
        var early = plugin("example.early",
                (context, out) -> out.interceptor("x", new Edges()).scope(OperationScope.operations(GET_MENU)));
        assertThatThrownBy(() -> Server.builder().addService(shop()).addPlugin(early).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: example.early/x is scoped and overrides "
                        + "readBeforeExecution\n  example.early/x   ServerBuilder.addPlugin (declaration 2), ");
    }

    @Test
    void aBindingIsClosedOnceItsPlacementOrItsPluginsAssembleHasRun() {
        var kept = new ArrayList<InterceptorBinding>();
        var keptOut = new ArrayList<Contributions>();
        var builder = Server.builder()
                .addService(shop())
                .addInterceptor("named", new Transmit(), kept::add)
                .addPlugin(plugin("example.keeps", (context, out) -> {
                    keptOut.add(out);
                    kept.add(out.interceptor("x", new Transmit()));
                }));
        builder.resolve();
        for (var binding : kept) {
            assertThatThrownBy(() -> binding.band(Band.LATE)).isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> keptOut.get(0).interceptor("y", new Transmit()))
                .isInstanceOf(IllegalStateException.class);
    }

    // ---- resolving twice, and determinism

    @Test
    void everyResolutionAssemblesAgainAndGivesTheSameDecisions() {
        var made = new ArrayList<ServerInterceptor>();
        var byHand = new Transmit();
        var builder = Server.builder()
                .addService(shop())
                .addInterceptor(byHand)
                .addPlugin(plugin("example.fresh", (context, out) -> {
                    assertThat(context.services()).hasSize(1);
                    var interceptor = new Transmit();
                    made.add(interceptor);
                    out.interceptor("x", interceptor);
                }));
        var first = builder.resolve();
        var second = builder.resolve();
        assertThat(made).hasSize(2);
        assertThat(first.report().digest()).isEqualTo(second.report().digest());
        assertThat(first.report().toString()).isEqualTo(second.report().toString());
        // What the plugin made is new each time; what the application handed in is shared, as it always was.
        var firstOrder = first.config().interceptorOrder().at(Point.MODIFY_BEFORE_TRANSMIT);
        var secondOrder = second.config().interceptorOrder().at(Point.MODIFY_BEFORE_TRANSMIT);
        assertThat(firstOrder.get(0).interceptor()).isSameAs(byHand).isSameAs(secondOrder.get(0).interceptor());
        assertThat(firstOrder.get(1).interceptor()).isSameAs(made.get(0));
        assertThat(secondOrder.get(1).interceptor()).isSameAs(made.get(1));
        // toConfig() is one more resolution.
        builder.toConfig();
        assertThat(made).hasSize(3);
    }

    /** Resolves declarations given as lists, which may be in any order. */
    private static Assembler.Assembly resolve(
            Service service,
            List<Assembler.Hand> hands,
            List<Assembler.PluginDecl> plugins,
            List<Assembler.Waiver> waivers
    ) {
        var declarations = new Declarations();
        declarations.services.add(service);
        declarations.hands.addAll(hands);
        declarations.plugins.addAll(plugins);
        declarations.waivers.addAll(waivers);
        return Assembler.resolve(declarations, List.of());
    }

    /** A server with bands, rules for one point and for all, scopes, a waiver, a dropped and an implied rule. */
    private static List<Object> declarations(Service service) {
        var hands = new ArrayList<Assembler.Hand>();
        var plugins = new ArrayList<Assembler.PluginDecl>();
        var waivers = new ArrayList<Assembler.Waiver>();
        for (int i = 2; i <= 9; i++) {
            var binding = new BindingImpl();
            if (i % 3 == 0) {
                binding.band(i % 2 == 0 ? Band.EARLY : Band.LATE);
            }
            if (i == 4) {
                binding.scope(OperationScope.operations(GET_MENU)).alsoBeforeRouting();
            }
            if (i == 5) {
                binding.before(Target.contribution("app/interceptor-2")).afterIfPresent(Target.plugin("example.gone"));
            }
            hands.add(new Assembler.Hand(i,
                    null,
                    "ServerBuilder.addInterceptor (declaration " + i + ")",
                    i % 2 == 0 ? new Edges() : new Transmit(),
                    binding.close()));
        }
        String[] ids = {"example.d", "example.a", "example.c", "example.b", "example.e"};
        for (int i = 0; i < ids.length; i++) {
            int n = i;
            plugins.add(new Assembler.PluginDecl(10 + i, plugin(ids[i], (context, out) -> {
                var edges = out.interceptor("edges", new Edges());
                var transmit = out.interceptor("transmit", new Transmit());
                if (n == 1) {
                    transmit.before(Target.plugin("example.d")).after(Target.plugin("example.e"));
                    edges.at(Point.READ_AFTER_EXECUTION,
                            Rule.after(Target.plugin("app")),
                            Rule.after(Target.plugin("example.c")));
                }
                if (n == 2) {
                    transmit.band(Band.EARLY).before(Target.plugin("example.b"));
                    edges.at(Point.READ_BEFORE_EXECUTION, Rule.before(Target.plugin("example.a")));
                }
                if (n == 3) {
                    edges.before(Target.plugin("example.a"));
                }
            })));
        }
        waivers.add(new Assembler.Waiver(1, "plugin:example.b/edges:*:before:example.a", "contradicts example.c"));
        waivers.add(new Assembler.Waiver(2, "plugin:app/interceptor-5:*:before:app/interceptor-2", "not needed"));
        return List.of(hands, plugins, waivers);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theOrderItsInputsArriveInDecidesNothing() {
        var service = shop();
        var declarations = declarations(service);
        var hands = new ArrayList<>((List<Assembler.Hand>) declarations.get(0));
        var plugins = new ArrayList<>((List<Assembler.PluginDecl>) declarations.get(1));
        var waivers = new ArrayList<>((List<Assembler.Waiver>) declarations.get(2));
        var expected = resolve(service, hands, plugins, waivers).report();
        // Something of everything is in play.
        assertThat(expected.rules()).extracting(AssemblyReport.RuleReport::outcome)
                .contains(RuleOutcome.APPLIED, RuleOutcome.DROPPED, RuleOutcome.WAIVED);
        assertThat(expected.order(Point.MODIFY_BEFORE_TRANSMIT)).extracting(Placed::band)
                .contains(Band.EARLY, Band.NORMAL, Band.LATE);
        Set<String> digests = new HashSet<>();
        Set<String> texts = new HashSet<>();
        var random = new Random(7);
        for (int i = 0; i < 500; i++) {
            Collections.shuffle(hands, random);
            Collections.shuffle(plugins, random);
            Collections.shuffle(waivers, random);
            var report = resolve(service, hands, plugins, waivers).report();
            digests.add(report.digest());
            texts.add(report.toString());
        }
        assertThat(digests).containsExactly(expected.digest());
        assertThat(texts).containsExactly(expected.toString());
    }

    @Test
    void theSortOfAPointDependsOnNeitherTheOrderOfItsNodesNorOfItsEdges() {
        // Three cycles and a node that is only downstream of them: one message, whatever order things come in.
        var service = shop();
        var plugins = new ArrayList<Assembler.PluginDecl>();
        String[][] before = {{"b", "c"}, {"a", "c"}, {"a", "d"}, {"c"}, {}};
        String[] names = {"a", "b", "c", "d", "e"};
        for (int i = 0; i < names.length; i++) {
            var targets = before[i];
            plugins.add(new Assembler.PluginDecl(2 + i, plugin("example." + names[i], (context, out) -> {
                var binding = out.interceptor("x", new AfterRouting());
                var shuffled = new ArrayList<>(List.of(targets));
                Collections.shuffle(shuffled);
                for (var target : shuffled) {
                    binding.before(Target.plugin("example." + target));
                }
            })));
        }
        Set<String> messages = new HashSet<>();
        var random = new Random(11);
        for (int i = 0; i < 500; i++) {
            Collections.shuffle(plugins, random);
            try {
                resolve(service, List.of(), plugins, List.of());
            } catch (ServerAssemblyException e) {
                messages.add(e.getMessage());
            }
        }
        assertThat(messages).hasSize(1);
        assertThat(messages.iterator().next()).startsWith("""
                Cannot build server: ordering cycle at READ_AFTER_ROUTING (band NORMAL)
                  example.a/x before example.b/x
                      rule plugin:example.a/x:*:before:example.b
                  example.b/x before example.a/x
                      rule plugin:example.b/x:*:before:example.a
                """);
    }

    @Test
    void rulesAndWaiversDeclaredInAnotherOrderGiveTheSameDigest() {
        var one = Server.builder()
                .addService(shop())
                .addPlugin(transmit("example.a", "x"))
                .addPlugin(transmit("example.b", "x"))
                .addInterceptor("mine",
                        new Transmit(),
                        binding -> binding.before(Target.plugin("example.a"))
                                .at(Point.MODIFY_BEFORE_TRANSMIT, Rule.after(Target.plugin("example.b")))
                                .afterIfPresent(Target.plugin("example.gone"))
                                .band(Band.LATE))
                .addPlugin(transmit("example.late", "x", binding -> binding.band(Band.LATE)))
                .waiveRule("plugin:app/mine:*:before:example.a", "one")
                .waiveRule("plugin:app/mine:*:after?:example.gone", "two")
                .resolve()
                .report();
        var other = Server.builder()
                .waiveRule("plugin:app/mine:*:after?:example.gone", "two")
                .addService(shop())
                .addPlugin(transmit("example.a", "x"))
                .waiveRule("plugin:app/mine:*:before:example.a", "one")
                .addPlugin(transmit("example.b", "x"))
                .addInterceptor("mine",
                        new Transmit(),
                        binding -> binding.band(Band.LATE)
                                .afterIfPresent(Target.plugin("example.gone"))
                                .at(Point.MODIFY_BEFORE_TRANSMIT, Rule.after(Target.plugin("example.b")))
                                .before(Target.plugin("example.a"))
                                // The same rule declared twice is one rule.
                                .before(Target.plugin("example.a")))
                .addPlugin(transmit("example.late", "x", binding -> binding.band(Band.LATE)))
                .resolve()
                .report();
        assertThat(other.digest()).isEqualTo(one.digest());
        assertThat(other.toString()).isEqualTo(one.toString());
    }

    @Test
    void twoHostedServicesWithOneShapeIdAreToldApartInTheReportAndTheDigest() {
        var first = new MockService("Same", "GetMenu");
        var second = new MockService("Same", "GetMenu");
        var onFirst = Server.builder()
                .addService(first)
                .addService(second)
                .addInterceptor("scoped",
                        new AfterRouting(),
                        binding -> binding.scope((service, operation) -> service == first))
                .resolve();
        var onSecond = Server.builder()
                .addService(first)
                .addService(second)
                .addInterceptor("scoped",
                        new AfterRouting(),
                        binding -> binding.scope((service, operation) -> service == second))
                .resolve();
        var operation = first.getAllOperations().get(0);
        assertThat(onFirst.config().interceptorOrder().routed(first, operation).get(Point.READ_AFTER_ROUTING.ordinal()))
                .hasSize(1);
        assertThat(
                onSecond.config().interceptorOrder().routed(first, operation).get(Point.READ_AFTER_ROUTING.ordinal()))
                .isEmpty();
        assertThat(onFirst.report().digest()).isNotEqualTo(onSecond.report().digest());
        assertThat(onFirst.report().toString())
                .contains(
                        "(routed: 1 operation (mock#GetMenu of mock#Same (service 1)); not before routing; not unrouted)");
        assertThat(onSecond.report().toString())
                .contains(
                        "(routed: 1 operation (mock#GetMenu of mock#Same (service 2)); not before routing; not unrouted)");
        // The same declarations again give the same digest: no identity of an object is in it.
        var again = Server.builder()
                .addService(new MockService("Same", "GetMenu"))
                .addService(second)
                .addInterceptor("scoped",
                        new AfterRouting(),
                        binding -> binding.scope((service, op) -> service != second))
                .resolve();
        assertThat(again.report().digest()).isEqualTo(onFirst.report().digest());
    }

    @Test
    void aMessageNamesALambdasClassWithoutWhatTheVirtualMachineAddsToIt() {
        Authorizer first = hook -> {};
        Authorizer second = hook -> {};
        assertThat(first.getClass().getName()).contains("$$Lambda").contains("/0x");
        assertThatThrownBy(() -> Server.builder().addService(shop()).authorizer(first).authorizer(second).resolve())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: 2 different authorizers were given
                                  app/authorizer-2   ServerBuilder.authorizer (declaration 2), software.amazon.smithy.java.server.AssemblerTest$$Lambda
                                  app/authorizer-3   ServerBuilder.authorizer (declaration 3), software.amazon.smithy.java.server.AssemblerTest$$Lambda
                                  A server has one authorizer, and a second call does not replace the first. Remove one of the calls.""");
        assertThat(Assembler.typeName(new Transmit())).isEqualTo(Transmit.class.getName());
    }

    @Test
    void theReportIsReadableText() {
        var service = shop();
        var tracer = plugin("example.trace",
                (context, out) -> out.interceptor("scope", new Edges())
                        .at(Point.READ_BEFORE_EXECUTION, Band.EARLY)
                        .at(Point.READ_AFTER_EXECUTION, Rule.afterIfPresent(Target.plugin("app"))));
        var limit = plugin("example.rate-limit",
                (context, out) -> out.interceptor("limit", new AfterAuthentication())
                        .scope(OperationScope.operations(GET_MENU, CREATE_ORDER))
                        .afterIfPresent(Target.plugin("example.tenant")));
        var report = Server.builder()
                .addService(service)
                .addInterceptor("report", new AfterExecution(), binding -> {})
                .addPlugin(tracer)
                .addPlugin(limit)
                .resolve()
                .report();
        assertThat(report.toString()).isEqualTo(
                """
                        Plugins and registrations
                          app   ServerBuilder.addInterceptor (declaration 2), %1$s
                              app/report   %1$s   (every request)
                          example.trace   ServerBuilder.addPlugin (declaration 3), %2$s
                              example.trace/scope   %3$s   (every request)
                          example.rate-limit   ServerBuilder.addPlugin (declaration 4), %4$s
                              example.rate-limit/limit   %5$s   (routed: 2 operations (mock#GetMenu, mock#CreateOrder); not before routing; not unrouted)
                        Engine: test, software.amazon.smithy.java.server.TestEngine; the highest priority found
                        READ_BEFORE_EXECUTION
                          1 example.trace/scope   EARLY   ServerBuilder.addPlugin (declaration 3)
                        READ_AFTER_AUTHENTICATION
                          1 example.rate-limit/limit   NORMAL   ServerBuilder.addPlugin (declaration 4)
                        READ_AFTER_EXECUTION
                          1 app/report   NORMAL   ServerBuilder.addInterceptor (declaration 2)
                          2 example.trace/scope   NORMAL   ServerBuilder.addPlugin (declaration 3)   rule plugin:example.trace/scope:READ_AFTER_EXECUTION:after?:app
                        Rules
                          plugin:example.rate-limit/limit:*:after?:example.tenant   dropped: Plugin example.tenant is not active
                          plugin:example.trace/scope:READ_AFTER_EXECUTION:after?:app   applied at READ_AFTER_EXECUTION [app/report]
                        Digest %6$s
                        """
                        .formatted(AfterExecution.class.getName(),
                                tracer.getClass().getName(),
                                Edges.class.getName(),
                                limit.getClass().getName(),
                                AfterAuthentication.class.getName(),
                                report.digest()));
        assertThat(report.digest()).matches("[0-9a-f]{64}");
        assertThatThrownBy(() -> report.whyBefore("app/report", "example.rate-limit/limit", Point.READ_AFTER_EXECUTION))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("example.rate-limit/limit does not take part at READ_AFTER_EXECUTION");
        assertThatThrownBy(() -> report.participation("app/nope")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aServerWithoutInterceptorsHasAnEmptyOrderAndReport() {
        var resolved = Server.builder().addService(shop()).resolve();
        assertThat(resolved.config().interceptorOrder().isEmpty()).isTrue();
        assertThat(resolved.report().plugins()).isEmpty();
        assertThat(resolved.report().rules()).isEmpty();
        for (var point : Point.values()) {
            assertThat(resolved.report().order(point)).isEmpty();
        }
    }

    /** Not an assertion about speed: prints what resolving a large server costs, once, when it is built. */
    @Test
    void resolvingFiftyContributionsOverFiveHundredOperations() {
        var names = new String[500];
        for (int i = 0; i < names.length; i++) {
            names[i] = "Operation" + i;
        }
        var service = new MockService("Big", names);
        var builder = Server.builder().addService(service);
        for (int i = 0; i < 25; i++) {
            int n = i;
            builder.addPlugin(plugin("example.p" + i, (context, out) -> {
                var edges = out.interceptor("edges", new Edges());
                var transmit = out.interceptor("transmit", new Transmit())
                        .scope((hosted, operation) -> operation.schema().id().getName().hashCode() % 3 != n % 3);
                if (n > 0) {
                    transmit.afterIfPresent(Target.plugin("example.p" + (n - 1)));
                    edges.at(Point.READ_AFTER_EXECUTION, Rule.before(Target.plugin("example.p" + (n - 1))));
                }
                if (n % 5 == 0) {
                    edges.at(Point.READ_BEFORE_EXECUTION, Band.EARLY);
                }
            }));
        }
        long best = Long.MAX_VALUE;
        AssemblyReport report = null;
        for (int round = 0; round < 20; round++) {
            long start = System.nanoTime();
            report = builder.resolve().report();
            best = Math.min(best, System.nanoTime() - start);
        }
        assertThat(report.order(Point.MODIFY_BEFORE_TRANSMIT)).hasSize(25);
        assertThat(report.order(Point.READ_AFTER_EXECUTION)).hasSize(25);
        assertThat(report.order(Point.READ_AFTER_EXECUTION).get(0).id()).isEqualTo("example.p24/edges");
        System.out.println("RESOLVE 50 contributions, 500 operations: best of 20 resolutions "
                + best / 1_000 + " microseconds");
    }
}
