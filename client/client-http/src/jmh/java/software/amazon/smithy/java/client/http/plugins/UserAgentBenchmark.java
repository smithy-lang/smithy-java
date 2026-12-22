/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.http.plugins;

import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import software.amazon.smithy.java.client.core.CallContext;
import software.amazon.smithy.java.client.core.ClientConfig;
import software.amazon.smithy.java.client.core.ClientContext;
import software.amazon.smithy.java.client.core.FeatureId;
import software.amazon.smithy.java.client.core.interceptors.ClientInterceptor;
import software.amazon.smithy.java.client.core.interceptors.RequestHook;
import software.amazon.smithy.java.client.http.JavaHttpClientTransport;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.ApiService;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.ShapeBuilder;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Measures the per-request cost of stamping the User-Agent header.
 *
 * <p>Each thread has its own client and context. {@link UserAgentSharedClientBenchmark} measures concurrent
 * calls on one shared client. The benchmark obtains the interceptor through {@link UserAgentPlugin#configureClient}
 * so it exercises the same setup as a client.
 *
 * <ul>
 *     <li>{@code fullRequest}: feature recording plus header stamping on a reused context. Each call puts a fresh
 *     feature set (as {@code ClientPipeline} does) and adds to it directly; {@link RecordFeatureBenchmark}
 *     measures the production recording paths.</li>
 *     <li>{@code stampOnly}: stamping the header with a feature set built once, isolating the renderer.</li>
 *     <li>{@code recordOnly}: allocating and filling the feature set, isolating recording.</li>
 * </ul>
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 3)
@Fork(2)
public class UserAgentBenchmark {

    /** Mirrors {@code CredentialFeatureId}: a record compared by its string ID. */
    record Metric(String id) implements FeatureId {
        @Override
        public String getShortName() {
            return id;
        }
    }

    // Shared constants, as the credential providers and S3 Express hold them.
    private static final Metric ENV_CREDENTIALS = new Metric("g");
    private static final Metric ASSUME_ROLE_SOURCE_PROFILE = new Metric("o");
    private static final Metric STS_ASSUME_ROLE = new Metric("i");
    private static final Metric S3_EXPRESS = new Metric("J");

    private static final String APP_ID = "my-app";

    /**
     * <ul>
     *     <li>{@code none}: no app ID and no metrics.</li>
     *     <li>{@code oneMetric}: environment credentials, {@code m/g}.</li>
     *     <li>{@code twoMetrics}: assume role from a source profile, {@code m/i,o}.</li>
     *     <li>{@code appIdNoMetrics}: a client app ID and no metrics.</li>
     *     <li>{@code appIdOneMetric}: a client app ID plus {@code m/g}.</li>
     *     <li>{@code alternating}: calls alternate between {@code m/g} and {@code m/J,g}.</li>
     *     <li>{@code appIdOverride}: the call overrides the client's app ID, plus {@code m/g}.</li>
     * </ul>
     */
    @Param({"none", "appIdNoMetrics", "oneMetric", "twoMetrics", "appIdOneMetric", "alternating", "appIdOverride"})
    public String scenario;

    private ClientInterceptor interceptor;
    private HttpRequest request;
    private ApiOperation<SerializableStruct, SerializableStruct> operation;
    private SerializableStruct input;
    private Context context;
    private List<FeatureId> metricsA;
    private List<FeatureId> metricsB;
    private Set<FeatureId> prebuiltA;
    private Set<FeatureId> prebuiltB;
    private long counter;

    @Setup(Level.Trial)
    public void setup() throws Exception {
        var config = ClientConfig.builder().transport(new JavaHttpClientTransport());
        boolean clientAppId = scenario.startsWith("appId");
        if (clientAppId) {
            config.putConfig(ClientContext.APPLICATION_ID, APP_ID);
        }

        new UserAgentPlugin().configureClient(config);
        interceptor = config.interceptors()
                .stream()
                .filter(i -> i.getClass().getName().contains("UserAgent"))
                .findFirst()
                .orElseThrow();

        // The call context starts from the client's configuration, as it does in ClientPipeline.
        context = Context.create();
        config.context().copyTo(context);
        if (scenario.equals("appIdOverride")) {
            context.put(ClientContext.APPLICATION_ID, "per-call-app");
        }

        // Keep the no-app-ID scenarios independent of local defaults.
        if (!clientAppId && context.get(ClientContext.APPLICATION_ID) != null) {
            throw new IllegalStateException("An app ID is set in the environment or system properties; unset "
                    + "AWS_SDK_UA_APP_ID, aws.userAgentAppId and sdk.ua.appId to run this benchmark");
        }

        metricsA = switch (scenario) {
            case "none", "appIdNoMetrics" -> List.of();
            case "twoMetrics" -> List.of(ASSUME_ROLE_SOURCE_PROFILE, STS_ASSUME_ROLE);
            default -> List.of(ENV_CREDENTIALS);
        };
        metricsB = scenario.equals("alternating") ? List.of(ENV_CREDENTIALS, S3_EXPRESS) : metricsA;
        prebuiltA = new HashSet<>(metricsA);
        prebuiltB = new HashSet<>(metricsB);

        request = HttpRequest.create()
                .setUri(new URI("https://dynamodb.us-east-1.amazonaws.com/"))
                .setMethod("POST")
                .toUnmodifiable();

        operation = operation();
        input = new Input();
    }

    private boolean useB() {
        return (counter++ & 1) == 1;
    }

    @Benchmark
    public Object fullRequest() {
        Set<FeatureId> ids = new HashSet<>();
        context.put(CallContext.FEATURE_IDS, ids);

        for (var metric : useB() ? metricsB : metricsA) {
            ids.add(metric);
        }
        return interceptor.modifyBeforeTransmit(new RequestHook<>(operation, context, input, request));
    }

    @Benchmark
    public Object stampOnly() {
        context.put(CallContext.FEATURE_IDS, useB() ? prebuiltB : prebuiltA);
        return interceptor.modifyBeforeTransmit(new RequestHook<>(operation, context, input, request));
    }

    @Benchmark
    public Object recordOnly() {
        Set<FeatureId> ids = new HashSet<>();
        for (var metric : useB() ? metricsB : metricsA) {
            ids.add(metric);
        }
        return ids;
    }

    private static final class Input implements SerializableStruct {
        @Override
        public Schema schema() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void serializeMembers(ShapeSerializer serializer) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T getMemberValue(Schema member) {
            return null;
        }
    }

    static ApiOperation<SerializableStruct, SerializableStruct> operation() {
        return new ApiOperation<>() {
            @Override
            public ShapeBuilder<SerializableStruct> inputBuilder() {
                return null;
            }

            @Override
            public ShapeBuilder<SerializableStruct> outputBuilder() {
                return null;
            }

            @Override
            public Schema schema() {
                return null;
            }

            @Override
            public Schema inputSchema() {
                return null;
            }

            @Override
            public Schema outputSchema() {
                return null;
            }

            @Override
            public ApiService service() {
                return null;
            }

            @Override
            public TypeRegistry errorRegistry() {
                return null;
            }

            @Override
            public List<ShapeId> effectiveAuthSchemes() {
                return List.of();
            }

            @Override
            public List<Schema> errorSchemas() {
                return List.of();
            }
        };
    }
}
