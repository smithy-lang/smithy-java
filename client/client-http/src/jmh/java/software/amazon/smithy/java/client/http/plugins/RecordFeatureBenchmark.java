/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.http.plugins;

import java.util.HashSet;
import java.util.Set;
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
import software.amazon.smithy.java.client.core.CallContext;
import software.amazon.smithy.java.client.core.FeatureId;
import software.amazon.smithy.java.context.Context;

/**
 * Compares the production paths that record feature IDs into a call's feature set.
 *
 * <p>Each operation adds a fresh feature set to the context, then records IDs using one of these paths.
 *
 * <ul>
 *     <li>{@code chainAddAll}: the credential chain before {@code recordFeature}, one context lookup and
 *     {@code addAll} of the winning provider's immutable feature set.</li>
 *     <li>{@code chainRecordFeature}: the credential chain with {@code recordFeature}, one call per ID.</li>
 *     <li>{@code singleDirect}: S3 Express before {@code recordFeature}, a context lookup and one {@code add}.</li>
 *     <li>{@code singleRecordFeature}: S3 Express with {@code recordFeature}.</li>
 * </ul>
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class RecordFeatureBenchmark {

    /** How many IDs the winning credential provider reports: environment credentials report one. */
    @Param({"1", "3"})
    public int providerIds;

    private Context context;
    private Set<FeatureId> providerFeatureIds;
    private FeatureId single;

    @Setup(Level.Trial)
    public void setup() {
        context = Context.create();

        Set<FeatureId> ids = new HashSet<>();
        String[] names = {"g", "o", "i"};
        for (int i = 0; i < providerIds; i++) {
            ids.add(new UserAgentBenchmark.Metric(names[i]));
        }

        // ChainSetup.NamedResolver holds an immutable copy of the provider's IDs.
        providerFeatureIds = Set.copyOf(ids);
        single = new UserAgentBenchmark.Metric("J");
    }

    private Set<FeatureId> startCall() {
        Set<FeatureId> ids = new HashSet<>();
        context.put(CallContext.FEATURE_IDS, ids);
        return ids;
    }

    @Benchmark
    public Object chainAddAll() {
        var started = startCall();
        if (!providerFeatureIds.isEmpty()) {
            var ids = context.get(CallContext.FEATURE_IDS);
            if (ids != null) {
                ids.addAll(providerFeatureIds);
            }
        }
        return started;
    }

    @Benchmark
    public Object chainRecordFeature() {
        var started = startCall();
        if (!providerFeatureIds.isEmpty()) {
            for (var featureId : providerFeatureIds) {
                CallContext.recordFeature(context, featureId);
            }
        }
        return started;
    }

    @Benchmark
    public Object singleDirect() {
        var started = startCall();
        var ids = context.get(CallContext.FEATURE_IDS);
        if (ids != null) {
            ids.add(single);
        }
        return started;
    }

    @Benchmark
    public Object singleRecordFeature() {
        var started = startCall();
        CallContext.recordFeature(context, single);
        return started;
    }
}
