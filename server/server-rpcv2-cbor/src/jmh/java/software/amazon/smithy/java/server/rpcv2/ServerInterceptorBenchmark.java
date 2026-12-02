/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2;

import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import smithy.protocoltests.rpcv2Cbor.model.GreetingWithErrors;
import smithy.protocoltests.rpcv2Cbor.model.GreetingWithErrorsOutput;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarProperties;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesInput;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesOutput;
import smithy.protocoltests.rpcv2Cbor.service.RpcV2Protocol;
import software.amazon.smithy.java.cbor.Rpcv2CborCodec;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.ServerPipeline;
import software.amazon.smithy.java.server.interceptors.CompletionHook;
import software.amazon.smithy.java.server.interceptors.InputHook;
import software.amazon.smithy.java.server.interceptors.InterceptorScope;
import software.amazon.smithy.java.server.interceptors.NextCall;
import software.amazon.smithy.java.server.interceptors.OperationRequestHook;
import software.amazon.smithy.java.server.interceptors.RequestHook;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.protocol.traits.Rpcv2CborTrait;

/**
 * One small rpcv2Cbor request through {@link ServerPipeline} with no network and no metrics, with interceptors
 * registered by hand: what the way the server arranges its interceptors costs a request. It uses only the
 * registration calls that take an interceptor and a scope, so that the same source measures one commit against
 * another.
 *
 * <pre>
 * ./gradlew :server:server-rpcv2-cbor:jmh -Pjmh.includes=ServerInterceptorBenchmark -Pjmh.profilers=gc -Pjmh.fork=3
 * </pre>
 */
@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class ServerInterceptorBenchmark {

    /**
     * {@code none}: no interceptor. {@code few}: three for every operation, which between them read the request
     * before routing, read the input, wrap the handler, replace the response and read the completion.
     * {@code scoped}: three scoped to the operation that is called, which do the same from routing on, and three
     * more scoped to an operation that is not called.
     */
    @Param({"none", "few", "scoped"})
    public String interceptors;

    private HttpRequest request;
    private ServerPipeline pipeline;
    long checksum;

    @Setup
    public void setup() {
        var output = SimpleScalarPropertiesOutput.builder().stringValue("x").build();
        var implementation = (RpcV2Protocol) Proxy.newProxyInstance(
                RpcV2Protocol.class.getClassLoader(),
                new Class<?>[] {RpcV2Protocol.class},
                (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                });
        var generated = RpcV2Protocol.create(implementation);
        var service = Service.builder(generated.schema(), generated.typeRegistry(), generated.schemaIndex())
                .protocols(Rpcv2CborTrait.ID)
                .operation(SimpleScalarProperties.instance(), (input, context) -> output)
                .operation(GreetingWithErrors.instance(),
                        (input, context) -> GreetingWithErrorsOutput.builder().build())
                .build();
        var builder = Server.builder().addService(service);
        switch (interceptors) {
            case "none" -> {
            }
            case "few" -> builder.interceptors(new Edges(), new Middle(), new Wrapper());
            case "scoped" -> {
                var called = InterceptorScope.forOperations("SimpleScalarProperties");
                var notCalled = InterceptorScope.forOperations("GreetingWithErrors");
                builder.addInterceptor(new RoutedEdges(), notCalled)
                        .addInterceptor(new RoutedEdges(), called)
                        .addInterceptor(new Middle(), called)
                        .addInterceptor(new Middle(), notCalled)
                        .addInterceptor(new Wrapper(), called)
                        .addInterceptor(new Wrapper(), notCalled);
            }
            default -> throw new IllegalArgumentException(interceptors);
        }
        pipeline = ServerPipeline.create(builder.toConfig());

        ByteBuffer body = Rpcv2CborCodec.builder()
                .build()
                .serialize(SimpleScalarPropertiesInput.builder().stringValue("x").build());
        request = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("http://localhost/service/RpcV2Protocol/operation/SimpleScalarProperties"))
                .setHeaders(HttpHeaders.of(Map.of(
                        "smithy-protocol",
                        List.of("rpc-v2-cbor"),
                        "content-type",
                        List.of("application/cbor"))))
                .setBody(DataStream.ofByteBuffer(body, "application/cbor"))
                .toUnmodifiable();
    }

    @Benchmark
    public HttpResponse inProcess() {
        return InProcessExchange.call(pipeline, request);
    }

    /** Reads the request before anything is known about it, and the completion. */
    private final class Edges implements ServerInterceptor {
        @Override
        public void readBeforeExecution(RequestHook<?> hook) {
            checksum++;
        }

        @Override
        public void readAfterExecution(CompletionHook hook) {
            checksum++;
        }
    }

    /** The same from routing on, for a scope: the hooks before routing run without an operation. */
    private final class RoutedEdges implements ServerInterceptor {
        @Override
        public void readAfterRouting(OperationRequestHook<?, ?, ?> hook) {
            checksum++;
        }

        @Override
        public void readAfterExecution(CompletionHook hook) {
            checksum++;
        }
    }

    /** Reads the input and replaces the response with itself. */
    private final class Middle implements ServerInterceptor {
        @Override
        public void readAfterDeserialization(InputHook<?, ?, ?> hook) {
            checksum++;
        }

        @Override
        public <ResponseT> ResponseT modifyBeforeTransmit(ResponseHook<?, ?, ?, ResponseT> hook) {
            checksum++;
            return hook.response();
        }
    }

    /** Wraps the handler. */
    private final class Wrapper implements ServerInterceptor {
        @Override
        public boolean interceptCalls() {
            return true;
        }

        @Override
        public <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
                InputHook<I, O, ?> hook,
                NextCall<I, O> next
        ) {
            checksum++;
            return next.proceed(hook.input());
        }
    }
}
