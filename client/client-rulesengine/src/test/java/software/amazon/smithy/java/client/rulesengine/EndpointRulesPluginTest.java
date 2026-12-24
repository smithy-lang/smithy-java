/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.rulesengine;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;

import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.client.core.ClientConfig;
import software.amazon.smithy.java.core.schema.ApiService;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.endpoints.Endpoint;
import software.amazon.smithy.java.endpoints.EndpointContext;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.java.rulesengine.BytecodeEndpointResolver;
import software.amazon.smithy.java.rulesengine.DecisionTreeEndpointResolver;
import software.amazon.smithy.java.rulesengine.RulesEngineBuilder;
import software.amazon.smithy.java.rulesengine.RulesEngineSettings;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.shapes.ServiceShape;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.traits.Trait;
import software.amazon.smithy.rulesengine.language.EndpointRuleSet;
import software.amazon.smithy.rulesengine.logic.cfg.Cfg;
import software.amazon.smithy.rulesengine.traits.EndpointBddTrait;
import software.amazon.smithy.utils.IoUtils;

public class EndpointRulesPluginTest {
    @Test
    public void addsEndpointResolver() {
        var contents = IoUtils.readUtf8Resource(getClass(), "example-complex-ruleset.json");
        Cfg cfg = Cfg.from(EndpointRuleSet.fromNode(Node.parse(contents)));
        EndpointBddTrait bdd = EndpointBddTrait.from(cfg);
        var program = new RulesEngineBuilder().compile(bdd);
        var plugin = new EndpointRulesPlugin();
        var builder = ClientConfig.builder();
        builder.context().put(RulesEngineSettings.BYTECODE, program);
        plugin.configureClient(builder);

        assertThat(builder.endpointResolver(), instanceOf(BytecodeEndpointResolver.class));
        assertThat(builder.context().get(RulesEngineSettings.BYTECODE), notNullValue());
        assertThat(builder.context().get(RulesEngineSettings.BYTECODE), sameInstance(program));
    }

    @Test
    public void doesNotModifyExistingResolver() {
        var contents = IoUtils.readUtf8Resource(getClass(), "example-complex-ruleset.json");
        Cfg cfg = Cfg.from(EndpointRuleSet.fromNode(Node.parse(contents)));
        EndpointBddTrait bdd = EndpointBddTrait.from(cfg);
        var program = new RulesEngineBuilder().compile(bdd);
        var plugin = new EndpointRulesPlugin();
        var builder = ClientConfig.builder().endpointResolver(EndpointResolver.staticHost("foo.com"));
        builder.context().put(RulesEngineSettings.BYTECODE, program);
        plugin.configureClient(builder);

        assertThat(builder.endpointResolver(), not(instanceOf(BytecodeEndpointResolver.class)));
        assertThat(builder.endpointResolver(), not(instanceOf(DecisionTreeEndpointResolver.class)));
    }

    @Test
    public void modifiesResolverIfCustomEndpointSet() {
        var contents = IoUtils.readUtf8Resource(getClass(), "example-complex-ruleset.json");
        Cfg cfg = Cfg.from(EndpointRuleSet.fromNode(Node.parse(contents)));
        EndpointBddTrait bdd = EndpointBddTrait.from(cfg);
        var program = new RulesEngineBuilder().compile(bdd);
        var plugin = new EndpointRulesPlugin();
        var builder = ClientConfig.builder()
                .endpointResolver(EndpointResolver.staticHost("foo.com"))
                .putConfig(EndpointContext.CUSTOM_ENDPOINT, Endpoint.builder().uri("https://example.com").build())
                .putConfig(RulesEngineSettings.BYTECODE, program);
        plugin.configureClient(builder);

        assertThat(builder.endpointResolver(), instanceOf(BytecodeEndpointResolver.class));
    }

    @Test
    public void setsResolverWithCustomEndpointAndNullResolver() {
        var contents = IoUtils.readUtf8Resource(getClass(), "example-complex-ruleset.json");
        Cfg cfg = Cfg.from(EndpointRuleSet.fromNode(Node.parse(contents)));
        EndpointBddTrait bdd = EndpointBddTrait.from(cfg);
        var program = new RulesEngineBuilder().compile(bdd);
        var plugin = new EndpointRulesPlugin();
        var builder = ClientConfig.builder()
                .putConfig(EndpointContext.CUSTOM_ENDPOINT, Endpoint.builder().uri("https://example.com").build())
                .putConfig(RulesEngineSettings.BYTECODE, program);

        assertThat(builder.endpointResolver(), nullValue());

        plugin.configureClient(builder);

        // Should set BytecodeEndpointResolver because CUSTOM_ENDPOINT is set
        assertThat(builder.endpointResolver(), instanceOf(BytecodeEndpointResolver.class));
    }

    @Test
    public void doesNotSetResolverWhenNoTraitsFound() {
        // Create a minimal service with no endpoint-related traits
        var model = Model.assembler()
                .addUnparsedModel("test.smithy", """
                        $version: "2"
                        namespace example

                        service MinimalService {
                            version: "2020-01-01"
                        }
                        """)
                .assemble()
                .unwrap();

        var service = model.expectShape(ShapeId.from("example#MinimalService"), ServiceShape.class);
        var traits = new Trait[service.getAllTraits().size()];
        int i = 0;
        for (var t : service.getAllTraits().values()) {
            traits[i++] = t;
        }
        var schema = Schema.createService(service.getId(), traits);
        ApiService api = () -> schema;

        var plugin = new EndpointRulesPlugin();
        var builder = ClientConfig.builder().service(api);

        assertThat(builder.endpointResolver(), nullValue());

        plugin.configureClient(builder);

        // remains null since no traits were found
        assertThat(builder.endpointResolver(), nullValue());
        assertThat(builder.context().get(RulesEngineSettings.BYTECODE), nullValue());
    }

    @Test
    public void loadsRulesFromServiceSchemaTraits() {
        var model = Model.assembler()
                .addImport(getClass().getResource("minimal-ruleset.smithy"))
                .discoverModels()
                .assemble()
                .unwrap();

        // Create a service schema.
        var service = model.expectShape(ShapeId.from("example#FizzBuzz"), ServiceShape.class);
        var traits = new Trait[service.getAllTraits().size()];
        int i = 0;
        for (var t : service.getAllTraits().values()) {
            traits[i++] = t;
        }
        var schema = Schema.createService(service.getId(), traits);
        ApiService api = () -> schema;

        // Create the plugin from the service schema.
        var plugin = new EndpointRulesPlugin();
        var builder = ClientConfig.builder().service(api);
        plugin.configureClient(builder);

        assertThat(builder.endpointResolver(), instanceOf(DecisionTreeEndpointResolver.class));
        assertThat(builder.context().get(RulesEngineSettings.BYTECODE), nullValue());
    }

    @Test
    public void evaluatesBddTraitWithoutCompilingBytecode() {
        var contents = IoUtils.readUtf8Resource(getClass(), "example-complex-ruleset.json");
        EndpointBddTrait bdd = EndpointBddTrait.from(Cfg.from(EndpointRuleSet.fromNode(Node.parse(contents))));
        var schema = Schema.createService(ShapeId.from("example#BddService"), bdd);
        ApiService api = () -> schema;

        var plugin = new EndpointRulesPlugin();
        var builder = ClientConfig.builder().service(api);
        plugin.configureClient(builder);

        assertThat(builder.endpointResolver(), notNullValue());
        assertThat(builder.endpointResolver(), not(instanceOf(BytecodeEndpointResolver.class)));
        assertThat(builder.context().get(RulesEngineSettings.BYTECODE), nullValue());
    }
}
