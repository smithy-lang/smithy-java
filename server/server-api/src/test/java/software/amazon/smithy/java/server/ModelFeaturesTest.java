/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SchemaIndex;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.server.AssemblerTest.AfterAuthentication;
import software.amazon.smithy.java.server.TestStructs.MockApiOperation;
import software.amazon.smithy.java.server.plugins.AssemblyReport;
import software.amazon.smithy.java.server.plugins.AssemblyReport.ModelFeatureOutcome;
import software.amazon.smithy.java.server.plugins.Feature;
import software.amazon.smithy.java.server.plugins.PluginEnvironment;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
import software.amazon.smithy.model.shapes.ShapeId;

/** Features declared by the models of the hosted services. */
class ModelFeaturesTest {

    record RateLimit(int requestsPerSecond, int burst) {
        RateLimit {
            if (requestsPerSecond <= 0) {
                throw new IllegalArgumentException("requestsPerSecond must be positive");
            }
        }

        static RateLimit fromTrait(Document value) {
            var burst = value.getMember("burst");
            int rate = value.getMember("requestsPerSecond").asInteger();
            return new RateLimit(rate, burst == null ? rate : burst.asInteger());
        }
    }

    static final ShapeId RATE_LIMIT_TRAIT = ShapeId.from("example#rateLimit");
    static final Feature<RateLimit> RATE_LIMIT =
            Feature.builder("example.features#rateLimit", RateLimit.class, new RateLimit(100, 100))
                    .modelTrait(RATE_LIMIT_TRAIT, RateLimit::fromTrait)
                    .build();
    static final ShapeId HEADERS_TRAIT = ShapeId.from("example#securityHeaders");
    static final Feature<String> HEADERS = Feature.builder("example.features#securityHeaders", String.class, "DENY")
            .modelTrait(HEADERS_TRAIT, Document::asString)
            .modelServerWide()
            .build();

    /** A service with operations and with the features its model declares. */
    static final class ModelService implements Service {
        private final Schema schema;
        private final List<Operation<?, ?>> operations = new ArrayList<>();
        final List<ModelFeature> features = new ArrayList<>();

        ModelService(String name, String... operationNames) {
            this.schema = Schema.createService(ShapeId.from("mock#" + name));
            for (var operation : operationNames) {
                operations
                        .add(Operation.of(operation, (input, context) -> input, new MockApiOperation(operation), this));
            }
        }

        ModelService declares(ModelFeature feature) {
            features.add(feature);
            return this;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <I extends SerializableStruct, O extends SerializableStruct> Operation<I, O> getOperation(String name) {
            throw new UnsupportedOperationException();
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

        @Override
        public List<ModelFeature> modelFeatures() {
            return features;
        }
    }

    static Document rate(int requestsPerSecond) {
        return Document.of(Map.of("requestsPerSecond", Document.of(requestsPerSecond)));
    }

    static ModelFeature rateLimit(String shape, int requestsPerSecond, String... operations) {
        var ids = new ArrayList<ShapeId>();
        for (var operation : operations) {
            ids.add(ShapeId.from("mock#" + operation));
        }
        return new ModelFeature(RATE_LIMIT
                .id(), RATE_LIMIT_TRAIT, ShapeId.from("mock#" + shape), rate(requestsPerSecond), ids);
    }

    /** The 7.8 service: the trait on the service, and with another value on one operation. */
    static ModelService coffeeShop() {
        return new ModelService("CoffeeShop", "GetMenu", "GetOrder", "CreateOrder")
                .declares(rateLimit("CoffeeShop", 200, "GetMenu", "GetOrder"))
                .declares(rateLimit("CreateOrder", 20, "CreateOrder"));
    }

    static final List<RateLimit> ASSEMBLED = new ArrayList<>();

    static ServerPlugin rateLimitPlugin() {
        return WiringTest.plugin("example.rate-limit", d -> d.provides(RATE_LIMIT), (context, out) -> {
            ASSEMBLED.add(context.settings(RATE_LIMIT));
            out.interceptor("limit", new AfterAuthentication());
        });
    }

    static PluginEnvironment environment() {
        return PluginEnvironment.isolated(rateLimitPlugin());
    }

    static AssemblyReport.ModelFeatureReport declaration(AssemblyReport report, int index) {
        return report.modelFeatures().get(index);
    }

    @Test
    void aModelsDeclarationsBindTheProviderOnceForEachCarryingShape() {
        ASSEMBLED.clear();
        var shop = coffeeShop();
        var resolved = Server.builder().addService(shop).resolve(environment());
        var report = resolved.report();
        assertThat(ASSEMBLED).containsExactly(new RateLimit(200, 200), new RateLimit(20, 20));
        String onService = "example.rate-limit[model:example.features#rateLimit@mock#CoffeeShop]";
        String onOperation = "example.rate-limit[model:example.features#rateLimit@mock#CoffeeShop:mock#CreateOrder]";
        assertThat(AssemblerTest.ids(report, Point.READ_AFTER_AUTHENTICATION))
                .containsExactly(onService + "/limit", onOperation + "/limit");
        // Each operation's plan has exactly one of the two interceptor objects.
        var order = resolved.config().interceptorOrder();
        for (var operation : shop.getAllOperations()) {
            assertThat(order.routed(shop, operation).get(Point.READ_AFTER_AUTHENTICATION.ordinal())).hasSize(1);
        }
        assertThat(report.participation(onOperation + "/limit").operations()).hasSize(1);
        assertThat(report.participation(onService + "/limit").unrouted()).isFalse();
        assertThat(report.toString()).contains(
                """
                        Model-declared features
                          example.features#rateLimit   @example#rateLimit on service mock#CoffeeShop
                                bound: example.rate-limit[model:example.features#rateLimit@mock#CoffeeShop]   operations: GetMenu, GetOrder
                                settings from the trait: RateLimit[requestsPerSecond=200, burst=200]
                          example.features#rateLimit   @example#rateLimit on operation mock#CreateOrder of service mock#CoffeeShop
                                bound: example.rate-limit[model:example.features#rateLimit@mock#CoffeeShop:mock#CreateOrder]   operations: CreateOrder
                                settings from the trait: RateLimit[requestsPerSecond=20, burst=20]
                        """);
        assertThat(report.plugins().get(0).origins())
                .containsExactly("declared by the model: @example#rateLimit on service mock#CoffeeShop");
    }

    @Test
    void aModelsDeclarationIsPlacedWhereItsServiceWasAdded() {
        var other = WiringTest
                .plugin("example.other", d -> d, (context, out) -> out.interceptor("x", new AfterAuthentication()));
        var plain = new ModelService("Plain", "Ping");
        var report = Server.builder()
                .addPlugin(other)
                .addService(coffeeShop())
                .addInterceptor(new AfterAuthentication())
                .addService(plain)
                .resolve(environment())
                .report();
        assertThat(AssemblerTest.ids(report, Point.READ_AFTER_AUTHENTICATION)).containsExactly(
                "example.other/x",
                "example.rate-limit[model:example.features#rateLimit@mock#CoffeeShop]/limit",
                "example.rate-limit[model:example.features#rateLimit@mock#CoffeeShop:mock#CreateOrder]/limit",
                "app/interceptor-3");
        // The other service's requests do not meet it.
        assertThat(report.participation("example.rate-limit[model:example.features#rateLimit@mock#CoffeeShop]/limit")
                .routed(plain, plain.getAllOperations().get(0))).isFalse();
    }

    @Test
    void aMissingProviderIsAnErrorAndOptingOutIsTheWayOut() {
        assertThatThrownBy(() -> Server.builder().addService(coffeeShop()).resolve(PluginEnvironment.isolated()))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: no plugin provides feature example.features#rateLimit
                          declared by the model: @example#rateLimit on service mock#CoffeeShop
                          plugins in the environment: none
                          Add a dependency on a plugin that provides the feature, or opt this declaration out with
                          ServerBuilder.disableModelFeature("example.features#rateLimit").""");
        var report = Server.builder()
                .addService(coffeeShop())
                .disableModelFeature("example.features#rateLimit")
                .resolve(PluginEnvironment.isolated())
                .report();
        assertThat(report.plugins()).isEmpty();
        assertThat(report.modelFeatures()).extracting(AssemblyReport.ModelFeatureReport::outcome)
                .containsExactly(ModelFeatureOutcome.OPTED_OUT, ModelFeatureOutcome.OPTED_OUT);
        assertThat(declaration(report, 0).detail())
                .isEqualTo("ServerBuilder.disableModelFeature(example.features#rateLimit) (declaration 2)");
        // For one service only.
        var two = Server.builder()
                .addService(coffeeShop())
                .addService(new ModelService("Other", "Ping").declares(rateLimit("Other", 5, "Ping")))
                .disableModelFeature(RATE_LIMIT, ShapeId.from("mock#CoffeeShop"))
                .resolve(environment())
                .report();
        assertThat(two.modelFeatures()).extracting(AssemblyReport.ModelFeatureReport::outcome)
                .containsExactly(ModelFeatureOutcome.OPTED_OUT,
                        ModelFeatureOutcome.OPTED_OUT,
                        ModelFeatureOutcome.BOUND);
    }

    @Test
    void anOptOutThatMatchesNothingIsAnError() {
        assertThatThrownBy(() -> Server.builder()
                .addService(coffeeShop())
                .disableModelFeature("example.features#gone")
                .resolve(environment())).isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: an opt-out matches no declaration of a model
                                  ServerBuilder.disableModelFeature(example.features#gone) (declaration 2)
                                  declared by the models:
                                    example.features#rateLimit   @example#rateLimit on service mock#CoffeeShop
                                    example.features#rateLimit   @example#rateLimit on operation mock#CreateOrder of service mock#CoffeeShop
                                  Remove the call: an opt-out that turns nothing off would hide a mistake.""");
    }

    @Test
    void theBuilderSupersedesTheModel() {
        ASSEMBLED.clear();
        var report = Server.builder()
                .addService(coffeeShop())
                .enable(RATE_LIMIT, new RateLimit(200, 200))
                .resolve(environment())
                .report();
        assertThat(ASSEMBLED).containsExactly(new RateLimit(200, 200));
        assertThat(AssemblerTest.ids(report, Point.READ_AFTER_AUTHENTICATION))
                .containsExactly("example.rate-limit/limit");
        assertThat(report.modelFeatures()).extracting(AssemblyReport.ModelFeatureReport::outcome)
                .containsExactly(ModelFeatureOutcome.SUPERSEDED, ModelFeatureOutcome.SUPERSEDED);
        assertThat(declaration(report, 0).detail())
                .isEqualTo("ServerBuilder.enable(example.features#rateLimit) (declaration 2); the settings are equal");
        assertThat(declaration(report, 1).detail()).isEqualTo("ServerBuilder.enable(example.features#rateLimit) "
                + "(declaration 2); the builder's settings are RateLimit[requestsPerSecond=200, burst=200]");
        // Adding the provider as a plugin declares the feature for the whole server too.
        var added = Server.builder()
                .addService(coffeeShop())
                .addPlugin(rateLimitPlugin())
                .resolve(PluginEnvironment.isolated())
                .report();
        assertThat(declaration(added, 0).outcome()).isEqualTo(ModelFeatureOutcome.SUPERSEDED);
        // A named instance on the builder runs beside the model's.
        var beside = Server.builder()
                .addService(coffeeShop())
                .enable("extra",
                        RATE_LIMIT,
                        new RateLimit(1, 1),
                        software.amazon.smithy.java.server.plugins.OperationScope.ALL)
                .resolve(environment())
                .report();
        assertThat(beside.order(Point.READ_AFTER_AUTHENTICATION)).hasSize(3);
    }

    @Test
    void aRequirementForTheWholeServerSupersedesAnEqualDeclarationAndContradictsAnother() {
        var requires = WiringTest.plugin("example.needs", d -> d.requires(RATE_LIMIT), (context, out) -> {});
        var equal = new ModelService("Shop", "GetMenu").declares(rateLimit("Shop", 100, "GetMenu"));
        var report = Server.builder().addService(equal).addPlugin(requires).resolve(environment()).report();
        assertThat(declaration(report, 0).outcome()).isEqualTo(ModelFeatureOutcome.SUPERSEDED);
        assertThat(declaration(report, 0).detail()).isEqualTo("example.rate-limit for the whole server (feature "
                + "example.features#rateLimit required by example.needs); the settings are equal");
        assertThat(AssemblerTest.ids(report, Point.READ_AFTER_AUTHENTICATION))
                .containsExactly("example.rate-limit/limit");

        var other = new ModelService("Shop", "GetMenu").declares(rateLimit("Shop", 7, "GetMenu"));
        assertThatThrownBy(() -> Server.builder().addService(other).addPlugin(requires).resolve(environment()))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: the model and a requirement disagree about the settings of feature example.features#rateLimit
                                  declared by the model: @example#rateLimit on service mock#Shop   settings: RateLimit[requestsPerSecond=7, burst=7]
                                  for the whole server:  example.rate-limit   feature example.features#rateLimit required by example.needs   settings: RateLimit[requestsPerSecond=100, burst=100]
                                  Enable the feature on the builder to decide, or opt the model's declaration out with
                                  ServerBuilder.disableModelFeature("example.features#rateLimit").""");
    }

    @Test
    void aValueTheFeatureRefusesAndAMappingItDoesNotKnowAreErrors() {
        var bad = new ModelService("Shop", "GetMenu").declares(rateLimit("GetMenu", 0, "GetMenu"));
        assertThatThrownBy(() -> Server.builder().addService(bad).resolve(environment()))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: the model's settings for example.features#rateLimit are refused
                                  @example#rateLimit on operation mock#GetMenu of service mock#Shop: requestsPerSecond must be positive""");
        var mapped = new ModelService("Shop", "GetMenu").declares(new ModelFeature(RATE_LIMIT.id(),
                ShapeId.from("other.ns#throttled"),
                ShapeId.from("mock#Shop"),
                rate(1),
                List.of(AssemblerTest.GET_MENU)));
        assertThatThrownBy(() -> Server.builder().addService(mapped).resolve(environment()))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: the generated service maps other.ns#throttled to "
                        + "example.features#rateLimit, but that feature is declared by example#rateLimit\n");
        var plain = Feature.of("example.features#plain", String.class, "x");
        var notModel = new ModelService("Shop", "GetMenu").declares(new ModelFeature(plain.id(),
                ShapeId.from("example#plain"),
                ShapeId.from("mock#Shop"),
                Document.of("y"),
                List.of(AssemblerTest.GET_MENU)));
        assertThatThrownBy(() -> Server.builder()
                .addService(notModel)
                .resolve(PluginEnvironment
                        .isolated(WiringTest.plugin("example.plain", d -> d.provides(plain), (c, o) -> {}))))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("but that feature cannot be declared by a model");
    }

    @Test
    void aDeclarationThatAppliesToNoOperationCreatesNothingAndNeedsNothing() {
        // Every operation overrides it, or a wrapping service dropped them: no provider is needed.
        var service = new ModelService("Shop", "GetMenu").declares(rateLimit("Shop", 5));
        var report = Server.builder().addService(service).resolve(PluginEnvironment.isolated()).report();
        assertThat(declaration(report, 0).outcome()).isEqualTo(ModelFeatureOutcome.INEFFECTIVE);
        assertThat(report.plugins()).isEmpty();
    }

    static ModelFeature headers(String service, String value) {
        return new ModelFeature(HEADERS.id(),
                HEADERS_TRAIT,
                ShapeId.from("mock#" + service),
                Document.of(value),
                List.of(ShapeId.from("mock#Ping")));
    }

    @Test
    void aFeatureForTheWholeServerNeedsEveryHostedServiceToDeclareItAlike() {
        var seen = new ArrayList<String>();
        var plugin = WiringTest.plugin("example.headers", d -> d.provides(HEADERS), (context, out) -> {
            seen.add(context.instanceName() + ":" + context.settings(HEADERS));
            out.authorizer("authorizer", new WiringTest.Allow("x"));
        });
        var environment = PluginEnvironment.isolated(plugin);
        var a = new ModelService("A", "Ping").declares(headers("A", "SAMEORIGIN"));
        var b = new ModelService("B", "Ping").declares(headers("B", "SAMEORIGIN"));
        var report = Server.builder().addService(a).addService(b).resolve(environment).report();
        // One instance for the whole server, with the trait's settings: it may own the authorizer.
        assertThat(seen).containsExactly(":SAMEORIGIN");
        assertThat(report.plugins()).hasSize(1);
        assertThat(report.modelFeatures()).extracting(AssemblyReport.ModelFeatureReport::detail)
                .containsExactly("example.headers", "example.headers");

        var without = new ModelService("C", "Ping");
        assertThatThrownBy(() -> Server.builder().addService(a).addService(without).resolve(environment))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageStartingWith("Cannot build server: feature example.features#securityHeaders is for the "
                        + "whole server, and a hosted service does not declare it\n")
                .hasMessageContaining("not declared:  service mock#C");
        // A service that keeps no operation asks for nothing and does not count.
        Server.builder().addService(a).addService(new ModelService("Empty")).resolve(environment);
        var differs = new ModelService("D", "Ping").declares(headers("D", "DENY"));
        assertThatThrownBy(() -> Server.builder().addService(a).addService(differs).resolve(environment))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("hosted services declare it with different settings");
        assertThatThrownBy(() -> Server.builder()
                .addService(a)
                .addService(b)
                .disableModelFeature(HEADERS, ShapeId.from("mock#B"))
                .resolve(environment)).isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("is opted out for one service while another declares it");
        // The builder settles it.
        seen.clear();
        Server.builder().addService(a).addService(differs).enable(HEADERS, "DENY").resolve(environment);
        assertThat(seen).containsExactly(":DENY");
        var onOperation = new ModelService("E", "Ping").declares(new ModelFeature(HEADERS.id(),
                HEADERS_TRAIT,
                ShapeId.from("mock#Ping"),
                Document.of("DENY"),
                List.of(ShapeId.from("mock#Ping"))));
        assertThatThrownBy(() -> Server.builder().addService(onOperation).resolve(environment))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("a model declares it on a shape inside a service");
    }

    @Test
    void theOrderOfFeatureIdsAndOfTheWorkDecidesNothing() {
        // Active only through the model, the provider's descriptor requires another feature for the whole
        // server that the model declares too, with equal settings.
        var first = Feature.builder("example.features#a", String.class, "x")
                .modelTrait(ShapeId.from("example#a"), Document::asString)
                .build();
        var second = Feature.builder("example.features#b", String.class, "x")
                .modelTrait(ShapeId.from("example#b"), Document::asString)
                .build();
        for (var pair : List.of(List.of(first, second), List.of(second, first))) {
            var needs = pair.get(0);
            var needed = pair.get(1);
            var service = new ModelService("Shop", "GetMenu")
                    .declares(new ModelFeature(needs.id(),
                            needs.modelTrait(),
                            ShapeId.from("mock#Shop"),
                            Document.of("x"),
                            List.of(AssemblerTest.GET_MENU)))
                    .declares(new ModelFeature(needed.id(),
                            needed.modelTrait(),
                            ShapeId.from("mock#Shop"),
                            Document.of("x"),
                            List.of(AssemblerTest.GET_MENU)));
            var environment = PluginEnvironment.isolated(
                    WiringTest.plugin("example.needs", d -> d.provides(needs).requires(needed), (c, o) -> {}),
                    WiringTest.plugin("example.needed", d -> d.provides(needed), (c, o) -> {}));
            var report = Server.builder().addService(service).resolve(environment).report();
            assertThat(report.modelFeatures()
                    .stream()
                    .filter(m -> m.feature().equals(needed.id()))
                    .findFirst()
                    .orElseThrow()
                    .outcome()).isEqualTo(ModelFeatureOutcome.SUPERSEDED);
            assertThat(report.plugins()).extracting(AssemblyReport.PluginReport::instance)
                    .containsExactlyInAnyOrder("model:" + needs.id() + "@mock#Shop", "");
        }
    }
}
