/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2;

import java.net.UnknownHostException;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.Blackhole;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.ServerPipeline;

/**
 * Two servers in one JVM that keep their metrics differently, one with a sink that does nothing and one with a
 * metrics factory, serving turn about with the same handler, which writes three metrics of its own. The handler's
 * calls on {@code context.metrics()} therefore go to a record and to a guard alternately, for as long as the
 * benchmark runs. An operation is one request; the two kinds are measured together, so the number to hold this
 * against is the mean of {@code ServerRequestBenchmark.handlerWritesKeys} with {@code sink=noop} and with
 * {@code sink=factory}, each of which has a JVM to itself.
 *
 * <pre>
 * ./gradlew :server:server-rpcv2-cbor:jmh -Pjmh.includes=ServerRequestMixBenchmark -Pjmh.profilers=gc -Pjmh.fork=3
 * </pre>
 */
@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class ServerRequestMixBenchmark {

    private final ServerRequestBenchmark servers = new ServerRequestBenchmark();
    private ServerPipeline withSink;
    private ServerPipeline withFactory;

    @Setup
    public void setup() throws UnknownHostException {
        servers.sink = "noop";
        servers.setup();
        withSink = servers.pipeline(servers.writer, false, "noop");
        withFactory = servers.pipeline(servers.writer, false, "factory");
    }

    @Benchmark
    @OperationsPerInvocation(2)
    public void handlerWritesKeysOnBothKindsOfServer(Blackhole blackhole) {
        blackhole.consume(InProcessExchange.call(withSink, servers.request));
        blackhole.consume(InProcessExchange.call(withFactory, servers.request));
    }
}
