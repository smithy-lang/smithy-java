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
import java.util.concurrent.atomic.AtomicInteger;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Threads;
import software.amazon.smithy.java.client.core.CallContext;
import software.amazon.smithy.java.client.core.ClientConfig;
import software.amazon.smithy.java.client.core.ClientContext;
import software.amazon.smithy.java.client.core.FeatureId;
import software.amazon.smithy.java.client.core.interceptors.ClientInterceptor;
import software.amazon.smithy.java.client.core.interceptors.RequestHook;
import software.amazon.smithy.java.client.http.JavaHttpClientTransport;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.java.http.api.HttpRequest;

/**
 * Measures the cost of stamping User-Agent on a client shared by concurrent callers.
 *
 * <p>Threads share the client interceptor. Each thread has its own call context and starts at a different point
 * in the workload.
 *
 * <ul>
 *     <li>{@code hot}: every call uses {@code m/g}.</li>
 *     <li>{@code hotPair}: calls alternate between {@code m/g} and {@code m/J,g}.</li>
 *     <li>{@code churnMetrics}: calls rotate through 16 distinct metric sets.</li>
 *     <li>{@code churnAppIds}: calls rotate through 16 per-call app IDs, each with {@code m/g}.</li>
 *     <li>{@code mixed}: three of every four calls use {@code m/g}; the fourth rotates through 16 rare
 *     combinations of a per-call app ID and a metric set.</li>
 *     <li>{@code mixedRare}: fifteen of every sixteen calls use {@code m/g}; the sixteenth rotates through 16 rare
 *     metric sets.</li>
 *     <li>{@code phaseChange}: eight phases of 64 calls. Each phase uses two metric sets in a 3:1 ratio.</li>
 * </ul>
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class UserAgentSharedClientBenchmark {

    private static final String[] RARE = {
            "a",
            "b",
            "c",
            "d",
            "e",
            "f",
            "h",
            "i",
            "k",
            "l",
            "n",
            "o",
            "p",
            "q",
            "r",
            "s"
    };
    private static final int WORKLOAD_LENGTH = 512;

    @Param({"hot", "hotPair", "churnMetrics", "churnAppIds", "mixed", "mixedRare", "phaseChange"})
    public String workload;

    ClientInterceptor interceptor;
    HttpRequest request;
    SerializableStruct input = new Input();
    ApiOperation<SerializableStruct, SerializableStruct> operation = UserAgentBenchmark.operation();
    Context clientContext;

    // One entry per call in the repeating workload: the per-call app ID (or null) and the feature set.
    String[] appIds = new String[WORKLOAD_LENGTH];
    List<Set<FeatureId>> sets;
    final AtomicInteger threadIndex = new AtomicInteger();

    @Setup(Level.Trial)
    public void setup() throws Exception {
        var config = ClientConfig.builder().transport(new JavaHttpClientTransport());
        new UserAgentPlugin().configureClient(config);
        interceptor = config.interceptors()
                .stream()
                .filter(i -> i.getClass().getName().contains("UserAgent"))
                .findFirst()
                .orElseThrow();
        clientContext = config.context();

        if (clientContext.get(ClientContext.APPLICATION_ID) != null) {
            throw new IllegalStateException("An app ID is set in the environment or system properties; unset "
                    + "AWS_SDK_UA_APP_ID, aws.userAgentAppId and sdk.ua.appId to run this benchmark");
        }

        request = HttpRequest.create()
                .setUri(new URI("https://dynamodb.us-east-1.amazonaws.com/"))
                .setMethod("POST")
                .toUnmodifiable();

        var common = set("g");
        Set<FeatureId>[] calls = newSetArray(WORKLOAD_LENGTH);
        for (int i = 0; i < WORKLOAD_LENGTH; i++) {
            int rare = i % RARE.length;
            switch (workload) {
                case "hot" -> calls[i] = common;
                case "hotPair" -> calls[i] = (i & 1) == 0 ? common : set("g", "J");
                case "churnMetrics" -> calls[i] = set("g", RARE[rare]);
                case "churnAppIds" -> {
                    calls[i] = common;
                    appIds[i] = "app-" + rare;
                }
                case "mixed" -> {
                    if ((i & 3) == 3) {
                        int r = (i >> 2) % RARE.length;
                        calls[i] = set("g", RARE[r]);
                        appIds[i] = "app-" + r;
                    } else {
                        calls[i] = common;
                    }
                }
                case "mixedRare" -> calls[i] = (i & 15) == 15 ? set("g", RARE[(i >> 4) % RARE.length]) : common;
                case "phaseChange" -> {
                    int phase = i / 64;
                    calls[i] = set("g", RARE[2 * phase + ((i & 3) == 3 ? 1 : 0)]);
                }
                default -> throw new IllegalArgumentException(workload);
            }
        }

        sets = List.of(calls);
    }

    @SuppressWarnings("unchecked")
    private static Set<FeatureId>[] newSetArray(int n) {
        return (Set<FeatureId>[]) new Set<?>[n];
    }

    private static Set<FeatureId> set(String... ids) {
        Set<FeatureId> set = new HashSet<>();
        for (var id : ids) {
            set.add(new UserAgentBenchmark.Metric(id));
        }
        return set;
    }

    @State(Scope.Thread)
    public static class Caller {
        Context context;
        int next;

        @Setup(Level.Trial)
        public void setup(UserAgentSharedClientBenchmark client) {
            context = Context.create();
            client.clientContext.copyTo(context);
            next = client.threadIndex.getAndIncrement() * 7;
        }
    }

    private Object stamp(Caller caller) {
        int i = caller.next++ & (WORKLOAD_LENGTH - 1);
        var context = caller.context;
        context.put(ClientContext.APPLICATION_ID, appIds[i]);
        context.put(CallContext.FEATURE_IDS, sets.get(i));
        return interceptor.modifyBeforeTransmit(new RequestHook<>(operation, context, input, request));
    }

    @Benchmark
    @Threads(1)
    public Object oneThread(Caller caller) {
        return stamp(caller);
    }

    @Benchmark
    @Threads(8)
    public Object eightThreads(Caller caller) {
        return stamp(caller);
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
}
