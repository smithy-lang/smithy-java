/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Threads;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsDimension;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.metrics.emf.EmfSink;
import software.amazon.smithy.java.server.core.InProcessExchange;

/**
 * Writing the server's own record as EMF, by itself: the record of one request is written again and again, to nowhere.
 * {@link ServerRequestBenchmark} has the same with the request around it.
 *
 * <pre>
 * ./gradlew :server:server-rpcv2-cbor:jmh -Pjmh.includes=EmfSinkBenchmark -Pjmh.profilers=gc
 * </pre>
 */
@State(Scope.Benchmark)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class EmfSinkBenchmark {

    private final EmfSink sink = EmfSink.builder("Benchmark").destination((buffer, offset, length) -> {}).build();
    private MetricsRecord request;
    private MetricsRecord manyCalls;
    private MetricsRecord observations;

    @Setup
    public void setup() throws Exception {
        var benchmark = new ServerRequestBenchmark();
        benchmark.sink = "none";
        benchmark.setup();
        MetricsRecord[] captured = new MetricsRecord[1];
        MetricsSink capture = record -> captured[0] = record;
        InProcessExchange.call(benchmark.pipeline(capture), benchmark.request);
        request = captured[0];
        EmfSink.builder("Benchmark").destination((buffer, offset, length) -> {
            System.out.print(length + " bytes: " + new String(buffer, offset, length, StandardCharsets.UTF_8));
        }).build().accept(request);

        // Opened with the sink itself, so that the record keeps the calls that it wants.
        manyCalls = MetricsRecord.open(sink);
        for (int i = 0; i < 1000; i++) {
            manyCalls.addTimeNanos("QueryTime", 1_234_567 + i * 1_001L);
        }
        manyCalls.close();
        observations = MetricsRecord.open(sink);
        for (int i = 0; i < 4; i++) {
            observations.addObservation("HitRate", 0.25 * i, MetricUnit.RATIO, new MetricsDimension("Cache", "c" + i));
        }
        observations.close();
    }

    @Benchmark
    public void serverRecord() {
        sink.accept(request);
    }

    @Benchmark
    @Threads(8)
    public void serverRecordEightThreads() {
        sink.accept(request);
    }

    /** One time with a thousand calls: ten events. */
    @Benchmark
    public void thousandCalls() {
        sink.accept(manyCalls);
    }

    /** Four observations with different dimensions: four events. */
    @Benchmark
    public void fourObservations() {
        sink.accept(observations);
    }
}
