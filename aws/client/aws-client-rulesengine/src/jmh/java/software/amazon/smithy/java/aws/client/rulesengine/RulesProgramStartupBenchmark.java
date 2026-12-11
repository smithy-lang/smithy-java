/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.client.rulesengine;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.Blackhole;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.ApiService;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.ShapeBuilder;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.java.endpoints.EndpointResolverParams;
import software.amazon.smithy.java.rulesengine.BytecodeEndpointResolver;
import software.amazon.smithy.java.rulesengine.EndpointUtils;
import software.amazon.smithy.java.rulesengine.RulesEngineBuilder;
import software.amazon.smithy.java.rulesengine.RulesEngineSettings;
import software.amazon.smithy.java.rulesengine.RulesEvaluationError;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.loader.ModelAssembler;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.shapes.ServiceShape;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.rulesengine.logic.bdd.NodeReversal;
import software.amazon.smithy.rulesengine.logic.bdd.SiftingOptimization;
import software.amazon.smithy.rulesengine.logic.cfg.Cfg;
import software.amazon.smithy.rulesengine.traits.EndpointBddTrait;
import software.amazon.smithy.rulesengine.traits.EndpointRuleSetTrait;
import software.amazon.smithy.rulesengine.traits.EndpointTestsTrait;

/**
 * Whether a precompiled bytecode program still earns its keep over evaluating the BDD trait directly, on
 * the two costs where bytecode could win: starting from what a client ships, and compiling evaluation
 * trees the first time a resolution reaches each condition and result.
 *
 * <p>Startup compares each format starting from its serialized form, which is what a generated client
 * would embed: bytecode bytes passed to {@code load}, or the trait as JSON, parsed and turned into a
 * program. {@link #createFromParsedTrait} is the dynamic client case, where the model is already loaded.
 *
 * <p>Cold resolution creates a fresh program and resolves every S3 endpoint test case, which reaches most
 * conditions and results and so compiles most of the program. The same resolutions on a warm program are
 * the baseline; the difference, less startup, is the lazy compile cost.
 */
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class RulesProgramStartupBenchmark {

    @State(Scope.Benchmark)
    public static class Shared {
        RulesEngineBuilder engine;
        EndpointBddTrait trait;
        byte[] bytecode;
        String traitJson;
        List<EndpointResolverParams> testCases;

        @Setup(Level.Trial)
        public void setup() {
            Model model = Model.assembler()
                    .discoverModels()
                    .putProperty(ModelAssembler.ALLOW_UNKNOWN_TRAITS, true)
                    .assemble()
                    .unwrap();
            var service = model.expectShape(ShapeId.from("com.amazonaws.s3#AmazonS3"), ServiceShape.class);
            var cfg = Cfg.from(service.expectTrait(EndpointRuleSetTrait.class).getEndpointRuleSet());
            trait = new NodeReversal()
                    .apply(SiftingOptimization.builder().cfg(cfg).build().apply(EndpointBddTrait.from(cfg)));

            engine = new RulesEngineBuilder();
            bytecode = engine.compile(trait).getBytecode();
            traitJson = Node.printJson(trait.toNode());

            testCases = new ArrayList<>();
            for (var testCase : service.expectTrait(EndpointTestsTrait.class).getTestCases()) {
                @SuppressWarnings("unchecked")
                var params = (Map<String, Object>) EndpointUtils.convertNode(testCase.getParams(), true);
                testCases.add(EndpointResolverParams.builder()
                        .operation(new StubOperation())
                        .inputValue(new StubInput())
                        .context(Context.create().put(RulesEngineSettings.ADDITIONAL_ENDPOINT_PARAMS, params))
                        .build());
            }

            System.out.println("[s3] bytecode " + bytecode.length + " bytes, trait JSON "
                    + traitJson.getBytes(StandardCharsets.UTF_8).length + " bytes, "
                    + trait.getConditions().size() + " conditions, " + trait.getResults().size()
                    + " results, " + testCases.size() + " test cases");
        }

        EndpointResolver loadBytecode() {
            return new BytecodeEndpointResolver(engine.load(bytecode),
                    engine.getExtensions(),
                    engine.getBuiltinProviders());
        }

        EndpointResolver parseTrait() {
            return fromTrait(EndpointBddTrait.fromNode(Node.parse(traitJson)));
        }

        EndpointResolver fromTrait(EndpointBddTrait bdd) {
            return engine.createResolver(bdd);
        }

        EndpointResolver fresh(String engine) {
            return "bytecode".equals(engine) ? loadBytecode() : fromTrait(trait);
        }
    }

    @State(Scope.Benchmark)
    public static class Engine {
        /**
         * {@code bytecode} loads the serialized program; {@code trait} creates a program from the trait
         * already in memory. Each starts from its cheapest form, so the cold cost is mostly compiling.
         */
        @Param({"bytecode", "trait"})
        String engine;

        EndpointResolver warm;

        @Setup(Level.Trial)
        public void setup(Shared shared) {
            warm = shared.fresh(engine);
            resolveAll(warm, shared.testCases, null);
        }
    }

    @Benchmark
    public Object loadBytecode(Shared shared) {
        return shared.loadBytecode();
    }

    @Benchmark
    public Object parseTraitJsonAndCreate(Shared shared) {
        return shared.parseTrait();
    }

    @Benchmark
    public Object createFromParsedTrait(Shared shared) {
        return shared.fromTrait(shared.trait);
    }

    /** A fresh program resolving every test case: startup, compiling what they reach, and resolving. */
    @Benchmark
    public void coldResolveAll(Shared shared, Engine engine, Blackhole bh) {
        resolveAll(shared.fresh(engine.engine), shared.testCases, bh);
    }

    /** The same resolutions on a program that has already compiled everything they reach. */
    @Benchmark
    public void warmResolveAll(Shared shared, Engine engine, Blackhole bh) {
        resolveAll(engine.warm, shared.testCases, bh);
    }

    private static void resolveAll(EndpointResolver resolver, List<EndpointResolverParams> cases, Blackhole bh) {
        for (var params : cases) {
            Object result;
            try {
                result = resolver.resolveEndpoint(params);
            } catch (RulesEvaluationError | IllegalArgumentException e) {
                // Error rules and invalid URIs are outcomes too, and still compile what they reach.
                result = e;
            }
            if (bh != null) {
                bh.consume(result);
            }
        }
    }

    private static final Schema INPUT_SCHEMA =
            Schema.structureBuilder(ShapeId.from("smithy.example#StartupInput")).build();

    /** Carries no context params, so every input comes from {@code ADDITIONAL_ENDPOINT_PARAMS}. */
    private static final class StubOperation implements ApiOperation<StubInput, StubInput> {
        @Override
        public ShapeBuilder<StubInput> inputBuilder() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ShapeBuilder<StubInput> outputBuilder() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Schema schema() {
            return Schema.createOperation(ShapeId.from("smithy.example#Startup"));
        }

        @Override
        public Schema inputSchema() {
            return INPUT_SCHEMA;
        }

        @Override
        public Schema outputSchema() {
            return INPUT_SCHEMA;
        }

        @Override
        public TypeRegistry errorRegistry() {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<ShapeId> effectiveAuthSchemes() {
            return List.of();
        }

        @Override
        public List<Schema> errorSchemas() {
            return List.of();
        }

        @Override
        public ApiService service() {
            throw new UnsupportedOperationException();
        }
    }

    private static final class StubInput implements SerializableStruct {
        @Override
        public Schema schema() {
            return INPUT_SCHEMA;
        }

        @Override
        public void serializeMembers(ShapeSerializer serializer) {}

        @Override
        public <T> T getMemberValue(Schema member) {
            return null;
        }
    }
}
