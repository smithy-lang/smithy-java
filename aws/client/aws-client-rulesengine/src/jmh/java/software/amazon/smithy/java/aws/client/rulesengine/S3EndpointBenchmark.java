/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.client.rulesengine;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.openjdk.jmh.annotations.AuxCounters;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import software.amazon.smithy.java.aws.client.core.settings.EndpointSettings;
import software.amazon.smithy.java.aws.client.core.settings.RegionSetting;
import software.amazon.smithy.java.aws.client.core.settings.S3EndpointSettings;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeResolver;
import software.amazon.smithy.java.client.rulesengine.EndpointRulesPlugin;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.dynamicclient.DynamicClient;
import software.amazon.smithy.java.endpoints.Endpoint;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.java.endpoints.EndpointResolverParams;
import software.amazon.smithy.java.rulesengine.BddTrace;
import software.amazon.smithy.java.rulesengine.BddTraceSink;
import software.amazon.smithy.java.rulesengine.Bytecode;
import software.amazon.smithy.java.rulesengine.BytecodeEndpointResolver;
import software.amazon.smithy.java.rulesengine.RulesEngineBuilder;
import software.amazon.smithy.java.rulesengine.RulesEngineSettings;
import software.amazon.smithy.java.rulesengine.RulesExtension;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.loader.ModelAssembler;
import software.amazon.smithy.model.shapes.ServiceShape;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.traits.StreamingTrait;
import software.amazon.smithy.model.transform.ModelTransformer;
import software.amazon.smithy.rulesengine.aws.s3.S3TreeRewriter;
import software.amazon.smithy.rulesengine.logic.bdd.CostOptimization;
import software.amazon.smithy.rulesengine.logic.bdd.NodeReversal;
import software.amazon.smithy.rulesengine.logic.bdd.SiftingOptimization;
import software.amazon.smithy.rulesengine.logic.cfg.Cfg;
import software.amazon.smithy.rulesengine.traits.EndpointBddTrait;
import software.amazon.smithy.rulesengine.traits.EndpointRuleSetTrait;

@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class S3EndpointBenchmark {

    /**
     * Shared across all JMH forks. The compiled BDD bytecode is cached to temp files so the expensive
     * sifting optimization (~5s) only runs once across all forked JVMs.
     */
    private static class SharedResolver {
        private static final Path CACHE_DIR = Path.of(System.getProperty("java.io.tmpdir"));

        static final Map<String, EndpointResolver> RESOLVERS = new ConcurrentHashMap<>();
        static final Map<String, byte[]> BYTES = new ConcurrentHashMap<>();

        static final DynamicClient CLIENT;
        static final ApiOperation<?, ?> GET_OBJECT;
        private static ServiceShape SERVICE;
        private static RulesEngineBuilder ENGINE;
        private static List<RulesExtension> EXTENSIONS;
        private static Map<String,
                Function<Context, Object>> BUILTINS;

        // All transform combinations to test
        private static final Map<String, S3TreeRewriter.Transform[]> TRANSFORM_COMBOS = Map.ofEntries(
                Map.entry("none", new S3TreeRewriter.Transform[0]),
                Map.entry("az", new S3TreeRewriter.Transform[] {S3TreeRewriter.Transform.AZ_CANONICALIZATION}),
                Map.entry("region", new S3TreeRewriter.Transform[] {S3TreeRewriter.Transform.REGION_UNIFICATION}),
                Map.entry("express", new S3TreeRewriter.Transform[] {S3TreeRewriter.Transform.S3EXPRESS_ENDPOINTS}),
                Map.entry("az+region",
                        new S3TreeRewriter.Transform[] {S3TreeRewriter.Transform.AZ_CANONICALIZATION,
                                S3TreeRewriter.Transform.REGION_UNIFICATION}),
                Map.entry("az+express",
                        new S3TreeRewriter.Transform[] {S3TreeRewriter.Transform.AZ_CANONICALIZATION,
                                S3TreeRewriter.Transform.S3EXPRESS_ENDPOINTS}),
                Map.entry("region+express",
                        new S3TreeRewriter.Transform[] {S3TreeRewriter.Transform.REGION_UNIFICATION,
                                S3TreeRewriter.Transform.S3EXPRESS_ENDPOINTS}),
                Map.entry("all",
                        new S3TreeRewriter.Transform[] {S3TreeRewriter.Transform.AZ_CANONICALIZATION,
                                S3TreeRewriter.Transform.REGION_UNIFICATION,
                                S3TreeRewriter.Transform.S3EXPRESS_ENDPOINTS}));

        static {
            Model model = Model.assembler()
                    .discoverModels()
                    .putProperty(ModelAssembler.ALLOW_UNKNOWN_TRAITS, true)
                    .assemble()
                    .unwrap();
            model = customizeS3Model(model);

            SERVICE = model.expectShape(ShapeId.from("com.amazonaws.s3#AmazonS3"), ServiceShape.class);
            ENGINE = new RulesEngineBuilder();

            CLIENT = DynamicClient.builder()
                    .model(model)
                    .serviceId(SERVICE.getId())
                    .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                    .putConfig(RulesEngineSettings.RULES_ENGINE_BUILDER, ENGINE)
                    .addPlugin(new EndpointRulesPlugin())
                    .build();

            EXTENSIONS = ENGINE.getExtensions();
            BUILTINS = ENGINE.getBuiltinProviders();
            GET_OBJECT = CLIENT.getOperation("GetObject");
        }

        /**
         * Loads the S3 rules as precompiled bytecode, the way generated clients do. The bytecode is compiled
         * once and cached in a temp file, so a fresh JVM only times loading it.
         */
        static void prepareBytecode(String treeMode, String engine) {
            if (!"bytecode-load".equals(engine)) {
                return;
            }
            var trait = TRAITS.computeIfAbsent(treeMode,
                    mode -> buildTrait(SERVICE, mode, TRANSFORM_COMBOS.get(mode)));
            BYTES.computeIfAbsent(treeMode, m -> {
                var file = CACHE_DIR.resolve("s3-precompiled-" + m + ".rbc");
                try {
                    if (!Files.exists(file)) {
                        Files.write(file, ENGINE.compile(trait).getBytecode());
                    }
                    return Files.readAllBytes(file);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }

        static EndpointResolver getResolver(String treeMode, String engine) {
            return RESOLVERS.computeIfAbsent(treeMode + "/" + engine, key -> {
                var trait = TRAITS.computeIfAbsent(treeMode,
                        mode -> buildTrait(SERVICE, mode, TRANSFORM_COMBOS.get(mode)));
                if ("trait".equals(engine)) {
                    return ENGINE.createResolver(trait);
                } else if ("bytecode-load".equals(engine)) {
                    prepareBytecode(treeMode, engine);
                    return new BytecodeEndpointResolver(ENGINE.load(BYTES.get(treeMode)), EXTENSIONS, BUILTINS);
                } else if ("codegen".equals(engine)) {
                    return ENGINE.createGeneratedResolver(trait);
                } else if ("codegen-bg".equals(engine)) {
                    return ENGINE.createGeneratedResolver(trait, false);
                }
                var bytecode = ENGINE.compile(trait);
                System.out.println("[bytecode] " + treeMode
                        + ": " + bytecode.getBytecode().length + " bytes"
                        + ", " + bytecode.getConditionCount() + " conditions"
                        + ", " + bytecode.getResultCount() + " results");
                return new BytecodeEndpointResolver(bytecode, EXTENSIONS, BUILTINS);
            });
        }

        static final Map<String, EndpointBddTrait> TRAITS = new ConcurrentHashMap<>();

        static EndpointBddTrait buildTrait(
                ServiceShape service,
                String label,
                S3TreeRewriter.Transform[] transforms
        ) {
            var ruleSetTrait = service.expectTrait(EndpointRuleSetTrait.class);
            var ruleSet = ruleSetTrait.getEndpointRuleSet();
            if (transforms.length > 0) {
                ruleSet = S3TreeRewriter.transform(ruleSet,
                        transforms[0],
                        Arrays.copyOfRange(transforms, 1, transforms.length));
            }
            var cfg = Cfg.from(ruleSet);
            var bddTrait = EndpointBddTrait.from(cfg);
            var siftedTrait = SiftingOptimization.builder().cfg(cfg).build().apply(bddTrait);
            var costOptimizedTrait = CostOptimization.builder().cfg(cfg).build().apply(siftedTrait);
            return new NodeReversal().apply(costOptimizedTrait);
        }

        // Remove the streaming trait (not supported here). S3Plugin handles bucket-in-path removal.
        private static Model customizeS3Model(Model model) {
            return ModelTransformer.create()
                    .removeTraitsIf(model, (shape, trait) -> trait instanceof StreamingTrait);
        }
    }

    @AuxCounters(AuxCounters.Type.EVENTS)
    @State(Scope.Benchmark)
    public static class BytecodeMetrics {
        public int conditions;
        public int results;
        public int bddNodes;
        public int bytecodeBytes;

        @Setup
        public void setup(ParamState params) {
            var bdd = SharedResolver.TRAITS.get(params.treeMode).getBdd();
            conditions = bdd.getConditionCount();
            results = bdd.getResultCount();
            bddNodes = bdd.getNodeCount();
            bytecodeBytes =
                    params.resolver instanceof BytecodeEndpointResolver r ? r.getBytecode().getBytecode().length : 0;
        }
    }

    @State(Scope.Benchmark)
    public static class ParamState {
        /**
         * How endpoint parameters reach the resolver.
         *
         * <ul>
         *   <li>{@code canned} — every parameter is handed over by name in
         *       {@link RulesEngineSettings#ADDITIONAL_ENDPOINT_PARAMS}. This is the escape hatch, and it
         *       makes the resolver re-resolve each name to a register index on every call.</li>
         *   <li>{@code bound} — parameters arrive the way a generated client supplies them: the bucket
         *       through its {@code smithy.rules#contextParam} input member, and the region and feature
         *       flags through the typed context keys the builtins read, whose register indices are
         *       resolved once when the program is loaded. Nothing is passed by name.</li>
         * </ul>
         *
         * <p>Comparing the two isolates the cost of by-name parameter passing, which a CPU profile
         * attributed ~18% of a resolve to.
         */
        @Param({"canned", "bound"})
        private String paramMode;

        @Param({"none", "az", "express", "az+express"})
        private String treeMode;

        /**
         * Where the program comes from: {@code bytecode} compiles the BDD trait to bytecode first, and
         * {@code trait} builds node trees straight from the trait. Both run the same evaluator.
         *
         * <p>{@code -p engine=bytecode-load} loads precompiled bytecode instead, as generated clients do. Run
         * it with {@code -jvmArgsAppend -Dbench.cold=true} so setup creates no resolver, and
         * {@code createResolverAndResolve} in a fresh JVM measures a generated client's first resolution.
         * {@code -p engine=codegen-bg} generates the bytecode in the background once the program is hot,
         * instead of on the calling thread like {@code codegen}.
         */
        @Param({"bytecode", "trait", "codegen"})
        private String engine;

        EndpointResolver resolver;
        EndpointResolverParams vanillaVirtualAddressingParams;
        EndpointResolverParams vanillaPathStyleParams;
        EndpointResolverParams dataPlaneShortZoneParams;
        EndpointResolverParams vanillaAccessPointArnParams;
        EndpointResolverParams s3OutpostsVanillaParams;
        // Same inputs as vanillaVirtualAddressing, but with a no-op BddTraceSink on the context. Pairs
        // with vanillaVirtualAddressing to A/B the trace overhead: traced (full per-condition callbacks)
        // vs untraced (one null ctx.get on the otherwise-untouched fast loop).
        EndpointResolverParams tracedVirtualAddressingParams;

        @Setup
        public void setup() {
            SharedResolver.prepareBytecode(treeMode, engine);
            resolver = Boolean.getBoolean("bench.cold") ? null : SharedResolver.getResolver(treeMode, engine);
            var client = SharedResolver.CLIENT;
            var getObject = SharedResolver.GET_OBJECT;

            // vanilla virtual addressing@us-west-2
            vanillaVirtualAddressingParams = buildParams(client,
                    getObject,
                    paramMode,
                    Map.of("Bucket", Document.of("bucket-name"), "Key", Document.of("key")),
                    "us-west-2",
                    Map.of("Accelerate",
                            false,
                            "Bucket",
                            "bucket-name",
                            "ForcePathStyle",
                            false,
                            "Region",
                            "us-west-2",
                            "UseDualStack",
                            false,
                            "UseFIPS",
                            false));

            // vanilla path style@us-west-2
            vanillaPathStyleParams = buildParams(client,
                    getObject,
                    paramMode,
                    Map.of("Bucket", Document.of("bucket-name"), "Key", Document.of("key")),
                    "us-west-2",
                    Map.of("Accelerate",
                            false,
                            "Bucket",
                            "bucket-name",
                            "ForcePathStyle",
                            true,
                            "Region",
                            "us-west-2",
                            "UseDualStack",
                            false,
                            "UseFIPS",
                            false));

            // Data Plane with short zone name
            dataPlaneShortZoneParams = buildParams(client,
                    getObject,
                    paramMode,
                    Map.of("Bucket", Document.of("mybucket--abcd-ab1--x-s3"), "Key", Document.of("key")),
                    "us-east-1",
                    Map.of("Region",
                            "us-east-1",
                            "Bucket",
                            "mybucket--abcd-ab1--x-s3",
                            "UseFIPS",
                            false,
                            "UseDualStack",
                            false,
                            "Accelerate",
                            false,
                            "UseS3ExpressControlEndpoint",
                            false));

            // vanilla access point arn@us-west-2
            vanillaAccessPointArnParams = buildParams(client,
                    getObject,
                    paramMode,
                    Map.of("Bucket",
                            Document.of("arn:aws:s3:us-west-2:123456789012:accesspoint:myendpoint"),
                            "Key",
                            Document.of("key")),
                    "us-west-2",
                    Map.of("Accelerate",
                            false,
                            "Bucket",
                            "arn:aws:s3:us-west-2:123456789012:accesspoint:myendpoint",
                            "ForcePathStyle",
                            false,
                            "Region",
                            "us-west-2",
                            "UseDualStack",
                            false,
                            "UseFIPS",
                            false));

            // S3 outposts vanilla test
            s3OutpostsVanillaParams = buildParams(client,
                    getObject,
                    paramMode,
                    Map.of("Bucket",
                            Document.of(
                                    "arn:aws:s3-outposts:us-west-2:123456789012:outpost/op-01234567890123456/accesspoint/reports"),
                            "Key",
                            Document.of("key")),
                    "us-west-2",
                    Map.of("Region",
                            "us-west-2",
                            "UseFIPS",
                            false,
                            "UseDualStack",
                            false,
                            "Accelerate",
                            false,
                            "Bucket",
                            "arn:aws:s3-outposts:us-west-2:123456789012:outpost/op-01234567890123456/accesspoint/reports"));

            // Same as vanilla virtual addressing, but with a no-op trace sink on the context.
            tracedVirtualAddressingParams = buildParams(client,
                    getObject,
                    paramMode,
                    Map.of("Bucket", Document.of("bucket-name"), "Key", Document.of("key")),
                    "us-west-2",
                    Map.of("Accelerate",
                            false,
                            "Bucket",
                            "bucket-name",
                            "ForcePathStyle",
                            false,
                            "Region",
                            "us-west-2",
                            "UseDualStack",
                            false,
                            "UseFIPS",
                            false),
                    NoopTraceSink.INSTANCE);

            // Dump disassembly to tmp file for analysis
            dumpDisassembly(treeMode);
        }

        private void dumpDisassembly(String label) {
            try {
                if (!(resolver instanceof BytecodeEndpointResolver r)) {
                    return;
                }
                var bytecode = r.getBytecode();
                var path = SharedResolver.CACHE_DIR.resolve("s3-bytecode-" + label + ".txt");
                Files.writeString(path, bytecode.toString());
                System.out.println("[disasm] Wrote " + path);
            } catch (Exception e) {
                e.printStackTrace();
            }
        }

        private static EndpointResolverParams buildParams(
                DynamicClient client,
                ApiOperation<?, ?> operation,
                String paramMode,
                Map<String, Document> inputMembers,
                String region,
                Map<String, Object> additionalParams
        ) {
            return buildParams(client, operation, paramMode, inputMembers, region, additionalParams, null);
        }

        private static EndpointResolverParams buildParams(
                DynamicClient client,
                ApiOperation<?, ?> operation,
                String paramMode,
                Map<String, Document> inputMembers,
                String region,
                Map<String, Object> additionalParams,
                BddTraceSink traceSink
        ) {
            boolean bound = "bound".equals(paramMode);
            var inputValue = client.createStruct(
                    ShapeId.from("com.amazonaws.s3#GetObjectRequest"),
                    Document.of(bound ? inputMembers : Map.of()));
            var ctx = Context.create();
            ctx.put(RegionSetting.REGION, region);
            if (bound) {
                bindAsBuiltins(ctx, additionalParams);
            } else {
                ctx.put(RulesEngineSettings.ADDITIONAL_ENDPOINT_PARAMS, additionalParams);
            }
            if (traceSink != null) {
                ctx.put(RulesEngineSettings.BDD_TRACE_SINK, traceSink);
            }
            return EndpointResolverParams.builder()
                    .context(ctx)
                    .inputValue(inputValue)
                    .operation(operation)
                    .build();
        }

        /**
         * Puts the parameters a generated client would supply through typed context keys onto the
         * context, instead of handing them over by name.
         *
         * <p>{@code Bucket} is left out because it travels through the input member's
         * {@code contextParam}. Parameters with neither a builtin nor a default, like
         * {@code UseS3ExpressControlEndpoint}, are also left out: they are optional, so an unset
         * register behaves the same as an explicit false.
         */
        private static void bindAsBuiltins(Context ctx, Map<String, Object> params) {
            putBoolean(ctx, params, "UseFIPS", EndpointSettings.USE_FIPS);
            putBoolean(ctx, params, "UseDualStack", EndpointSettings.USE_DUAL_STACK);
            putBoolean(ctx, params, "Accelerate", S3EndpointSettings.S3_ACCELERATE);
            putBoolean(ctx, params, "ForcePathStyle", S3EndpointSettings.S3_FORCE_PATH_STYLE);
            putBoolean(ctx, params, "UseArnRegion", S3EndpointSettings.S3_USE_ARN_REGION);
            var region = params.get("Region");
            if (region instanceof String s) {
                ctx.put(RegionSetting.REGION, s);
            }
        }

        private static void putBoolean(
                Context ctx,
                Map<String, Object> params,
                String name,
                Context.Key<Boolean> key
        ) {
            if (params.get(name) instanceof Boolean value) {
                ctx.put(key, value);
            }
        }
    }

    /** A sink whose trace discards everything, so the benchmark measures pure trace-loop overhead. */
    private enum NoopTraceSink implements BddTraceSink, BddTrace {
        INSTANCE;

        @Override
        public BddTrace begin(Bytecode bytecode, Map<String, Object> parameters) {
            return this;
        }

        @Override
        public void node(int nodeRef, int conditionId, boolean satisfied, boolean branch) {}

        @Override
        public void result(int resultId, Endpoint endpoint) {}
    }

    @Benchmark
    public Object vanillaVirtualAddressing(ParamState params) {
        return params.resolver.resolveEndpoint(params.vanillaVirtualAddressingParams);
    }

    /** Identical to {@link #vanillaVirtualAddressing} but with a no-op trace sink set, to measure the
     * traced-loop overhead. The delta between the two is the cost of tracing. */
    @Benchmark
    public Object tracedVirtualAddressing(ParamState params) {
        return params.resolver.resolveEndpoint(params.tracedVirtualAddressingParams);
    }

    @Benchmark
    public Object vanillaPathStyle(ParamState params) {
        return params.resolver.resolveEndpoint(params.vanillaPathStyleParams);
    }

    @Benchmark
    public Object dataPlaneShortZone(ParamState params) {
        return params.resolver.resolveEndpoint(params.dataPlaneShortZoneParams);
    }

    @Benchmark
    public Object vanillaAccessPointArn(ParamState params) {
        return params.resolver.resolveEndpoint(params.vanillaAccessPointArnParams);
    }

    @Benchmark
    public Object s3OutpostsVanilla(ParamState params) {
        return params.resolver.resolveEndpoint(params.s3OutpostsVanillaParams);
    }

    /**
     * Each case alternates between two inputs that take the same path but differ in the bucket or ARN, so
     * no single-entry cache (the URI hot slot, the parsed-ARN cache) hits. This is how the AWS SDK for
     * Java v2 provider has to be measured to defeat its result cache, so the two compare like for like.
     */
    @State(Scope.Thread)
    public static class AlternatingState {
        EndpointResolverParams[] virtual;
        EndpointResolverParams[] path;
        EndpointResolverParams[] express;
        EndpointResolverParams[] accessPoint;
        EndpointResolverParams[] outposts;
        int index;

        @Setup
        public void setup(ParamState params) {
            virtual = new EndpointResolverParams[] {
                    vanilla(params, "bucket-name", false),
                    vanilla(params, "bucket-namf", false)};
            path = new EndpointResolverParams[] {
                    vanilla(params, "bucket-name", true),
                    vanilla(params, "bucket-namf", true)};
            express = new EndpointResolverParams[] {
                    express(params, "mybucket--abcd-ab1--x-s3"),
                    express(params, "mybuckeu--abcd-ab1--x-s3")};
            accessPoint = new EndpointResolverParams[] {
                    vanilla(params, "arn:aws:s3:us-west-2:123456789012:accesspoint:myendpoint", false),
                    vanilla(params, "arn:aws:s3:us-west-2:123456789013:accesspoint:myendpoint", false)};
            outposts = new EndpointResolverParams[] {
                    outposts(params, "123456789012"),
                    outposts(params, "123456789013")};
        }

        EndpointResolverParams next(EndpointResolverParams[] pair) {
            return pair[index++ & 1];
        }

        private static EndpointResolverParams vanilla(ParamState params, String bucket, boolean pathStyle) {
            return ParamState.buildParams(SharedResolver.CLIENT,
                    SharedResolver.GET_OBJECT,
                    params.paramMode,
                    Map.of("Bucket", Document.of(bucket), "Key", Document.of("key")),
                    "us-west-2",
                    Map.of("Accelerate",
                            false,
                            "Bucket",
                            bucket,
                            "ForcePathStyle",
                            pathStyle,
                            "Region",
                            "us-west-2",
                            "UseDualStack",
                            false,
                            "UseFIPS",
                            false));
        }

        private static EndpointResolverParams express(ParamState params, String bucket) {
            return ParamState.buildParams(SharedResolver.CLIENT,
                    SharedResolver.GET_OBJECT,
                    params.paramMode,
                    Map.of("Bucket", Document.of(bucket), "Key", Document.of("key")),
                    "us-east-1",
                    Map.of("Region",
                            "us-east-1",
                            "Bucket",
                            bucket,
                            "UseFIPS",
                            false,
                            "UseDualStack",
                            false,
                            "Accelerate",
                            false,
                            "UseS3ExpressControlEndpoint",
                            false));
        }

        private static EndpointResolverParams outposts(ParamState params, String account) {
            String bucket = "arn:aws:s3-outposts:us-west-2:" + account
                    + ":outpost/op-01234567890123456/accesspoint/reports";
            return ParamState.buildParams(SharedResolver.CLIENT,
                    SharedResolver.GET_OBJECT,
                    params.paramMode,
                    Map.of("Bucket", Document.of(bucket), "Key", Document.of("key")),
                    "us-west-2",
                    Map.of("Region",
                            "us-west-2",
                            "UseFIPS",
                            false,
                            "UseDualStack",
                            false,
                            "Accelerate",
                            false,
                            "Bucket",
                            bucket));
        }
    }

    @Benchmark
    public Object alternatingVirtualAddressing(ParamState params, AlternatingState alt) {
        return params.resolver.resolveEndpoint(alt.next(alt.virtual));
    }

    @Benchmark
    public Object alternatingPathStyle(ParamState params, AlternatingState alt) {
        return params.resolver.resolveEndpoint(alt.next(alt.path));
    }

    @Benchmark
    public Object alternatingDataPlaneShortZone(ParamState params, AlternatingState alt) {
        return params.resolver.resolveEndpoint(alt.next(alt.express));
    }

    @Benchmark
    public Object alternatingAccessPointArn(ParamState params, AlternatingState alt) {
        return params.resolver.resolveEndpoint(alt.next(alt.accessPoint));
    }

    @Benchmark
    public Object alternatingOutposts(ParamState params, AlternatingState alt) {
        return params.resolver.resolveEndpoint(alt.next(alt.outposts));
    }

    /**
     * Cycles through different bucket names on each invocation to defeat the URI cache hot-slot.
     * This measures the cost of URI construction on cache miss.
     */
    @State(Scope.Thread)
    public static class VaryingBucketState {
        private static final int BUCKET_COUNT = 64;
        private EndpointResolverParams[] paramVariants;
        private int index;

        @Setup
        public void setup(ParamState params) {

            var client = SharedResolver.CLIENT;
            var getObject = SharedResolver.GET_OBJECT;
            paramVariants = new EndpointResolverParams[BUCKET_COUNT];
            for (int i = 0; i < BUCKET_COUNT; i++) {
                String bucket = "bucket-" + i;
                paramVariants[i] = ParamState.buildParams(client,
                        getObject,
                        params.paramMode,
                        Map.of("Bucket", Document.of(bucket), "Key", Document.of("key")),
                        "us-west-2",
                        Map.of("Accelerate",
                                false,
                                "Bucket",
                                bucket,
                                "ForcePathStyle",
                                false,
                                "Region",
                                "us-west-2",
                                "UseDualStack",
                                false,
                                "UseFIPS",
                                false));
            }
        }
    }

    @Benchmark
    public Object vanillaVirtualAddressingVaryingBucket(ParamState params, VaryingBucketState varying) {
        var p = varying.paramVariants[varying.index++ & (VaryingBucketState.BUCKET_COUNT - 1)];
        return params.resolver.resolveEndpoint(p);
    }

    /**
     * Cost of creating a resolver from an already-built BDD trait: compiling it to bytecode and loading
     * that, or building a trait program. Neither compiles any node trees up front.
     */
    @Benchmark
    public Object createResolver(ParamState params) {
        return newResolver(params);
    }

    /**
     * Creating a resolver and resolving once, which also pays for lazily compiling the conditions and
     * result on that path: the cold cost a new client pays on its first request.
     */
    @Benchmark
    public Object createResolverAndResolve(ParamState params) {
        return newResolver(params).resolveEndpoint(params.vanillaVirtualAddressingParams);
    }

    private static EndpointResolver newResolver(ParamState params) {
        var trait = SharedResolver.TRAITS.get(params.treeMode);
        if ("codegen".equals(params.engine)) {
            return SharedResolver.ENGINE.createGeneratedResolver(trait);
        } else if ("codegen-bg".equals(params.engine)) {
            return SharedResolver.ENGINE.createGeneratedResolver(trait, false);
        } else if ("trait".equals(params.engine)) {
            return SharedResolver.ENGINE.createResolver(trait);
        } else if ("bytecode-load".equals(params.engine)) {
            return new BytecodeEndpointResolver(
                    SharedResolver.ENGINE.load(SharedResolver.BYTES.get(params.treeMode)),
                    SharedResolver.EXTENSIONS,
                    SharedResolver.BUILTINS);
        }
        return new BytecodeEndpointResolver(SharedResolver.ENGINE.compile(trait),
                SharedResolver.EXTENSIONS,
                SharedResolver.BUILTINS);
    }
}
