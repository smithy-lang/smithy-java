/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.core.util.MethodOverrides;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerBuilder;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InterceptorSet.Hook;
import software.amazon.smithy.java.server.core.PipelineFixtures.EarlyOnly;
import software.amazon.smithy.java.server.core.PipelineFixtures.Everything;
import software.amazon.smithy.java.server.core.PipelineFixtures.InputOnly;
import software.amazon.smithy.java.server.core.PipelineFixtures.MockService;
import software.amazon.smithy.java.server.core.PipelineFixtures.ResponseOnly;
import software.amazon.smithy.java.server.core.PipelineFixtures.Routed;
import software.amazon.smithy.java.server.core.PipelineFixtures.WrapperOnly;
import software.amazon.smithy.java.server.interceptors.InterceptorScope;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.Contributions;
import software.amazon.smithy.java.server.plugins.InterceptorOrder;
import software.amazon.smithy.java.server.plugins.OperationScope;
import software.amazon.smithy.java.server.plugins.Participation;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.ServerLifecycles;
import software.amazon.smithy.java.server.plugins.ServerPlugin;

/**
 * The arrays a request executes are the arrays the pipeline had before interceptors were ordered per point: for
 * interceptors registered by hand, the same objects in the same order at every hook a request reads.
 */
class InterceptorArraysTest {

    private static final long EARLY = Hook.READ_BEFORE_EXECUTION.bit | Hook.MODIFY_BEFORE_ROUTING.bit;
    private static final Set<Hook> UNROUTED = Set.of(
            Hook.READ_AFTER_SERIALIZATION,
            Hook.MODIFY_BEFORE_TRANSMIT,
            Hook.READ_BEFORE_TRANSMIT,
            Hook.READ_AFTER_TRANSMIT,
            Hook.READ_AFTER_EXECUTION);

    /**
     * What {@code InterceptorSet(List)} built before this change, kept here as the reference: for each hook the
     * interceptors of the list that override it, in list order; the wrappers in list order; the mask of both.
     */
    private record Reference(Map<Hook, List<ServerInterceptor>> byHook, List<ServerInterceptor> wrappers, long mask) {
        static Reference of(List<ServerInterceptor> interceptors) {
            Map<Hook, List<ServerInterceptor>> byHook = new EnumMap<>(Hook.class);
            long mask = 0;
            for (var hook : Hook.values()) {
                Method method = null;
                for (var candidate : ServerInterceptor.class.getMethods()) {
                    if (candidate.getName().equals(Point.valueOf(hook.name()).hookName())) {
                        method = candidate;
                    }
                }
                var selected = new ArrayList<ServerInterceptor>();
                for (var interceptor : interceptors) {
                    if (MethodOverrides.overrides(interceptor.getClass(), ServerInterceptor.class, method)) {
                        selected.add(interceptor);
                    }
                }
                byHook.put(hook, selected);
                if (!selected.isEmpty()) {
                    mask |= hook.bit;
                }
            }
            var wrappers = new ArrayList<ServerInterceptor>();
            for (var interceptor : interceptors) {
                if (interceptor.interceptCalls()) {
                    wrappers.add(interceptor);
                }
            }
            if (!wrappers.isEmpty()) {
                mask |= InterceptorSet.INTERCEPT_CALL;
            }
            return new Reference(byHook, wrappers, mask);
        }
    }

    private static ServerPipeline pipeline(ServerBuilder builder) {
        return ServerPipeline.create(builder.toConfig(), PipelineFixtures.twoProtocols());
    }

    /** Same objects in the same order: identity, not equals. */
    private static void assertSameElements(ServerInterceptor[] actual, List<ServerInterceptor> expected, String what) {
        assertThat(actual).as(what).hasSize(expected.size());
        for (int i = 0; i < actual.length; i++) {
            assertThat(actual[i]).as(what + " [" + i + "]").isSameAs(expected.get(i));
        }
    }

    /** A plan's set against the reference for the interceptors that apply to its operation. */
    private static void assertPlan(OperationPlan<?, ?> plan, Reference expected) {
        var set = plan.interceptors;
        for (var hook : Hook.values()) {
            if ((hook.bit & EARLY) != 0) {
                // No routed request reads these from a plan: the pipeline runs them before it has one.
                assertThat(set.of(hook)).as(plan + " " + hook).isEmpty();
                continue;
            }
            assertSameElements(set.of(hook), expected.byHook().get(hook), plan + " " + hook);
        }
        assertSameElements(set.wrappers, expected.wrappers(), plan + " wrappers");
        assertThat(set.mask).as(plan + " mask").isEqualTo(expected.mask() & ~EARLY);
    }

    /** The set for hooks without an operation against the references for the two domains it serves. */
    private static void assertWithoutOperation(InterceptorSet set, Reference beforeRouting, Reference unrouted) {
        long mask = 0;
        for (var hook : Hook.values()) {
            List<ServerInterceptor> expected;
            if ((hook.bit & EARLY) != 0) {
                expected = beforeRouting.byHook().get(hook);
            } else if (UNROUTED.contains(hook)) {
                expected = unrouted.byHook().get(hook);
            } else {
                expected = List.of();
            }
            assertSameElements(set.of(hook), expected, "without an operation, " + hook);
            if (!expected.isEmpty()) {
                mask |= hook.bit;
            }
        }
        assertThat(set.wrappers).as("no request without an operation reaches the handler").isEmpty();
        assertThat(set.mask).isEqualTo(mask);
    }

    @Test
    void theHooksOfTheCoreAreThePointsInOrderWithoutTheCallWrapper() {
        var names = new ArrayList<String>();
        for (var point : Point.values()) {
            if (point != Point.INTERCEPT_CALL) {
                names.add(point.name());
            }
        }
        assertThat(Hook.values()).extracting(Hook::name).containsExactlyElementsOf(names);
    }

    @Test
    void unscopedInterceptorsGiveTheArraysOfTheirListOrder() {
        var service = new MockService("Shop", "GetMenu", "CreateOrder");
        List<ServerInterceptor> interceptors = List.of(
                new Everything(),
                new EarlyOnly(),
                new InputOnly(),
                new WrapperOnly(),
                new ResponseOnly(),
                new Everything(),
                new WrapperOnly());
        var pipeline = pipeline(Server.builder()
                .addService(service)
                .interceptors(interceptors.toArray(ServerInterceptor[]::new)));
        var expected = Reference.of(interceptors);
        assertThat(pipeline.plans()).hasSize(4);
        for (var plan : pipeline.plans()) {
            assertPlan(plan, expected);
        }
        assertWithoutOperation(pipeline.serverInterceptors, expected, expected);
    }

    @Test
    void interceptorsContributedByPluginsWithoutBandsOrRulesGiveTheSameArraysAsByHand() {
        var service = new MockService("Shop", "GetMenu", "CreateOrder");
        List<ServerInterceptor> interceptors = List.of(
                new Everything(),
                new EarlyOnly(),
                new InputOnly(),
                new WrapperOnly(),
                new ResponseOnly(),
                new Everything());
        // The first two by hand, the next three from one plugin, the last from another.
        var pipeline = pipeline(Server.builder()
                .addService(service)
                .addInterceptor(interceptors.get(0))
                .addInterceptor(interceptors.get(1))
                .addPlugin(plugin("example.three", out -> {
                    out.interceptor("input", interceptors.get(2));
                    out.interceptor("wrapper", interceptors.get(3));
                    out.interceptor("response", interceptors.get(4));
                }))
                .addPlugin(plugin("example.one", out -> out.interceptor("everything", interceptors.get(5)))));
        var expected = Reference.of(interceptors);
        for (var plan : pipeline.plans()) {
            assertPlan(plan, expected);
        }
        assertWithoutOperation(pipeline.serverInterceptors, expected, expected);
        // The elements are the interceptors themselves: nothing stands between the pipeline and them.
        assertThat(pipeline.plans().get(0).interceptors.wrappers[1]).isSameAs(interceptors.get(3));
    }

    private static ServerPlugin plugin(String id, Consumer<Contributions> assemble) {
        var descriptor = PluginDescriptor.builder(id).build();
        return new ServerPlugin() {
            @Override
            public PluginDescriptor descriptor() {
                return descriptor;
            }

            @Override
            public void assemble(PluginContext context, Contributions out) {
                assemble.accept(out);
            }
        };
    }

    @Test
    void eachKindOfInterceptorAloneGivesTheMasksARequestReads() {
        var service = new MockService("Shop", "GetMenu");
        for (ServerInterceptor only : List.of(new EarlyOnly(),
                new InputOnly(),
                new WrapperOnly(),
                new ResponseOnly())) {
            var pipeline = pipeline(Server.builder().addService(service).addInterceptor(only));
            var expected = Reference.of(List.of(only));
            for (var plan : pipeline.plans()) {
                assertPlan(plan, expected);
            }
            assertWithoutOperation(pipeline.serverInterceptors, expected, expected);
        }
        // A plan whose only interceptor is early-only has nothing left, and is the shared empty set.
        var early = pipeline(Server.builder().addService(service).addInterceptor(new EarlyOnly()));
        assertThat(early.plans().get(0).interceptors).isSameAs(InterceptorSet.EMPTY);
        var wrapper = pipeline(Server.builder().addService(service).addInterceptor(new WrapperOnly()));
        assertThat(wrapper.serverInterceptors).isSameAs(InterceptorSet.EMPTY);
    }

    @Test
    void scopedInterceptorsGiveEachOperationTheArraysOfItsOwnList() {
        var shop = new MockService("Shop", "GetMenu", "CreateOrder");
        var admin = new MockService("Admin", "GetMenu", "Purge");
        var everywhere = new Everything();
        var menu = new Routed();
        var orders = new Routed();
        var purge = new InputOnly();
        var last = new ResponseOnly();
        var pipeline = pipeline(Server.builder()
                .addService(shop)
                .addService(admin)
                .addInterceptor(menu, InterceptorScope.forOperations("GetMenu"))
                .addInterceptor(everywhere)
                .addInterceptor(orders, InterceptorScope.forOperations("CreateOrder"))
                .addInterceptor(purge, InterceptorScope.forOperations("Purge", "CreateOrder"))
                .addInterceptor(last));
        Map<String, List<ServerInterceptor>> byOperation = Map.of(
                "GetMenu",
                List.of(menu, everywhere, last),
                "CreateOrder",
                List.of(everywhere, orders, purge, last),
                "Purge",
                List.of(everywhere, purge, last));
        assertThat(pipeline.plans()).hasSize(8);
        for (var plan : pipeline.plans()) {
            assertPlan(plan, Reference.of(byOperation.get(plan.operation().name())));
        }
    }

    @Test
    void aScopedInterceptorIsBeforeRoutingAndInUnroutedRequestsOnlyWhereItAsked() {
        var service = new MockService("Shop", "GetMenu", "CreateOrder");
        var menu = OperationScope.operations(service.getOperation("GetMenu").getApiOperation().schema().id());
        var unscoped = new Everything();
        var earlyToo = new Everything();
        var unroutedToo = new Routed();
        var both = new Everything();
        var neither = new Routed();
        var wrapper = new WrapperOnly();
        var pipeline = pipeline(Server.builder()
                .addService(service)
                .addInterceptor(unscoped)
                .addInterceptor("early-too", earlyToo, b -> b.scope(menu).alsoBeforeRouting())
                .addInterceptor("unrouted-too", unroutedToo, b -> b.scope(menu).alsoUnrouted())
                .addInterceptor("both", both, b -> b.scope(menu).alsoBeforeRouting().alsoUnrouted())
                .addInterceptor(neither, menu)
                .addInterceptor("wrapper", wrapper, b -> b.scope(menu).alsoUnrouted()));
        assertWithoutOperation(pipeline.serverInterceptors,
                Reference.of(List.of(unscoped, earlyToo, both)),
                Reference.of(List.of(unscoped, unroutedToo, both)));
        for (var plan : pipeline.plans()) {
            // A routed operation's arrays are what they were: the interceptors whose scope selects it.
            assertPlan(plan,
                    Reference.of(plan.operation().name().equals("GetMenu")
                            ? List.of(unscoped, earlyToo, unroutedToo, both, neither, wrapper)
                            : List.of(unscoped)));
        }
    }

    @Test
    void operationsWithTheSameInterceptorsShareOneSet() {
        var service = MockService.withOperations("Big", 500);
        var pipeline = pipeline(Server.builder()
                .addService(service)
                .addInterceptor(new Everything())
                .addInterceptor(new Routed(),
                        InterceptorScope.whereTrait(
                                software.amazon.smithy.model.traits.DocumentationTrait.class).negate()::test));
        assertThat(pipeline.plans()).hasSize(1000);
        Set<InterceptorSet> sets = Collections.newSetFromMap(new IdentityHashMap<>());
        for (var plan : pipeline.plans()) {
            sets.add(plan.interceptors);
        }
        assertThat(sets).hasSize(1);
        assertThat(sets.iterator().next().of(Hook.READ_AFTER_ROUTING)).hasSize(2);
    }

    @Test
    void operationsThatDifferOnlyInWrappersOrOnlyInTheOrderAtOnePointDoNotShare() {
        var service = new MockService("Shop", "First", "Second", "Third");
        var first = service.getAllOperations().get(0);
        var second = service.getAllOperations().get(1);
        var third = service.getAllOperations().get(2);
        var a = new Routed();
        var b = new Routed();
        var wrapper = new WrapperOnly();
        var onFirst = Participation.of(false, false, List.of(new Participation.RoutedOperation(service, first)));
        var onSecond = Participation.of(false, false, List.of(new Participation.RoutedOperation(service, second)));
        var onThird = Participation.of(false, false, List.of(new Participation.RoutedOperation(service, third)));
        Map<Point, List<InterceptorOrder.Entry>> entries = new EnumMap<>(Point.class);
        for (var point : Point.of(a)) {
            if (point == Point.READ_AFTER_ROUTING) {
                // First runs a then b here; Second and Third run b then a.
                entries.put(point,
                        List.of(new InterceptorOrder.Entry("app/a-first", a, onFirst),
                                new InterceptorOrder.Entry("app/b", b, Participation.everywhere()),
                                new InterceptorOrder.Entry("app/a-second", a, onSecond),
                                new InterceptorOrder.Entry("app/a-third", a, onThird)));
            } else if (point == Point.INTERCEPT_CALL) {
                entries.put(point,
                        List.of(new InterceptorOrder.Entry("app/b", b, Participation.everywhere()),
                                new InterceptorOrder.Entry("app/a", a, Participation.everywhere()),
                                new InterceptorOrder.Entry("app/wrapper", wrapper, onThird)));
            } else {
                entries.put(point,
                        List.of(new InterceptorOrder.Entry("app/b", b, Participation.everywhere()),
                                new InterceptorOrder.Entry("app/a", a, Participation.everywhere())));
            }
        }
        var order = InterceptorOrder.of(List.of(service), entries);
        var sets = new InterceptorSets(config(List.of(service), order));
        var firstSet = sets.of(service, first);
        var secondSet = sets.of(service, second);
        var thirdSet = sets.of(service, third);
        assertThat(firstSet.of(Hook.READ_AFTER_ROUTING)).containsExactly(a, b);
        assertThat(secondSet.of(Hook.READ_AFTER_ROUTING)).containsExactly(b, a);
        assertThat(firstSet).isNotSameAs(secondSet);
        assertThat(thirdSet.wrappers).containsExactly(b, a, wrapper);
        assertThat(secondSet.wrappers).containsExactly(b, a);
        assertThat(thirdSet).isNotSameAs(secondSet);
        assertThat(sets.of(service, second)).isSameAs(secondSet);
    }

    @Test
    void anOrderResolvedForOtherOperationsIsRefused() {
        var service = new MockService("Shop", "GetMenu");
        var other = new MockService("Shop", "GetMenu");
        // A scope was evaluated over the first service's operations: for another's it would select nothing.
        var scoped = Participation.of(false,
                false,
                List.of(new Participation.RoutedOperation(service, service.getAllOperations().get(0))));
        var entry = new InterceptorOrder.Entry("app/input", new InputOnly(), scoped);
        var order = InterceptorOrder.of(List.of(service), Map.of(Point.READ_AFTER_DESERIALIZATION, List.of(entry)));
        assertThatThrownBy(() -> order.routed(other, other.getAllOperations().get(0)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("was not resolved for");
        var config = config(List.of(other), order);
        assertThatThrownBy(() -> ServerPipeline.create(config, PipelineFixtures.twoProtocols()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theEmptyOrderServesAnyServices() {
        var service = new MockService("Shop", "GetMenu");
        assertThat(InterceptorOrder.empty().isEmpty()).isTrue();
        assertThat(InterceptorOrder.of(List.of(service), Map.of())).isSameAs(InterceptorOrder.empty());
        assertThat(InterceptorOrder.empty().routed(service, service.getAllOperations().get(0)))
                .hasSize(Point.values().length)
                .allMatch(List::isEmpty);
        var pipeline = ServerPipeline.create(config(List.of(service), InterceptorOrder.empty()),
                PipelineFixtures.twoProtocols());
        assertThat(pipeline.plans()).hasSize(2).allMatch(plan -> plan.interceptors == InterceptorSet.EMPTY);
        assertThat(pipeline.serverInterceptors).isSameAs(InterceptorSet.EMPTY);
    }

    @Test
    void anInterceptorListedWhereItDoesNotTakePartIsRefused() {
        var service = new MockService("Shop", "GetMenu");
        var entry = new InterceptorOrder.Entry("app/input", new InputOnly(), Participation.everywhere());
        assertThatThrownBy(
                () -> InterceptorOrder.of(List.of(service), Map.of(Point.READ_AFTER_EXECUTION, List.of(entry))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("app/input is listed at READ_AFTER_EXECUTION")
                .hasMessageContaining("does not override readAfterExecution");
    }

    /**
     * Nothing a request touches knows about the ordering: the classes of the request path hold interceptors,
     * and never name a type of the plugins package. A class file names every type it refers to in its constant
     * pool, so this covers fields, locals, calls and casts alike.
     */
    @Test
    void theClassesOfTheRequestPathNeverNameAPluginsType() throws Exception {
        var classes = List.of(ServerPipeline.class,
                ServerCall.class,
                OperationPlan.class,
                InterceptorSet.class,
                CallMeter.class);
        for (var type : classes) {
            for (Field field : type.getDeclaredFields()) {
                assertThat(field.getGenericType().getTypeName()).as(type.getSimpleName() + "." + field.getName())
                        .doesNotContain("server.plugins");
            }
        }
        var directory = Path.of(ServerPipeline.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .resolve("software/amazon/smithy/java/server/core");
        int checked = 0;
        try (var files = Files.list(directory)) {
            for (var file : files.toList()) {
                var name = file.getFileName().toString();
                boolean requestPath = false;
                for (var type : classes) {
                    requestPath |= name.equals(type.getSimpleName() + ".class")
                            || name.startsWith(type.getSimpleName() + "$");
                }
                if (requestPath) {
                    checked++;
                    assertThat(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1)).as(name)
                            .doesNotContain("server/plugins");
                }
            }
        }
        assertThat(checked).isGreaterThanOrEqualTo(classes.size());
        // The one class that reads the order does name it, so the check above can fail.
        assertThat(new String(Files.readAllBytes(directory.resolve("InterceptorSets.class")),
                StandardCharsets.ISO_8859_1)).contains("server/plugins");
    }

    private static ServerConfig config(List<Service> services, InterceptorOrder order) {
        var base = Server.builder().addService(services.get(0)).toConfig();
        return new ServerConfig(
                services,
                order,
                base.metricsSinks(),
                base.metricKeys(),
                base.metricsChildGrace(),
                base.authenticators(),
                base.authenticationDisabled(),
                base.authorizer(),
                base.additionalProtocols(),
                base.listeners(),
                base.maxRequestBodyBytes(),
                base.maxHeaderBytes(),
                base.idleTimeout(),
                base.headerReadTimeout(),
                base.requestTimeout(),
                base.maxConnections(),
                base.maxConcurrentRequests(),
                base.shutdownGracePeriod(),
                base.requestIdHeader(),
                base.healthChecks(),
                base.shutdownDelay(),
                base.tls(),
                ServerLifecycles.of(List.of()),
                null);
    }
}
