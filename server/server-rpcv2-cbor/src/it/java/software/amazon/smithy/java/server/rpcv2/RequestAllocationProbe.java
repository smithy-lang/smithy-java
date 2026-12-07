/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import smithy.protocoltests.rpcv2Cbor.model.GreetingWithErrorsOutput;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesInput;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesOutput;
import software.amazon.smithy.java.cbor.Rpcv2CborCodec;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsGroup;
import software.amazon.smithy.java.metrics.MetricsWriter;
import software.amazon.smithy.java.metrics.acmeshaped.AcmeWriter;
import software.amazon.smithy.java.metrics.acmeshaped.SummingAcmeMetrics;
import software.amazon.smithy.java.server.ServerBuilder;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.interceptors.CompletionHook;
import software.amazon.smithy.java.server.interceptors.InputHook;
import software.amazon.smithy.java.server.interceptors.InterceptorScope;
import software.amazon.smithy.java.server.interceptors.NextCall;
import software.amazon.smithy.java.server.interceptors.OperationRequestHook;
import software.amazon.smithy.java.server.interceptors.RequestHook;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;

/**
 * Not a test of behaviour: prints how many bytes one request allocates on its way through the pipeline over the
 * in-process transport, with no metrics sink and with one that does nothing. The number includes what the
 * in-process exchange and the protocol allocate, so it means something only next to the same number from another
 * commit; that is how the cost of a change to the request path is seen.
 *
 * <pre>
 * SMITHY_JAVA_ALLOCATION_PROBE=true ./gradlew :server:server-rpcv2-cbor:integ --tests '*RequestAllocationProbe*' -i
 * </pre>
 *
 * <p>Measured with Corretto 25 on arm64, default options (compressed references, 12-byte headers): 912 bytes per
 * request without a sink before the metrics API existed and 880 with it, because the phase timestamps left
 * {@code ServerCall}; 2064 with a sink at first, and 1440 since the server's metrics have fixed places in the
 * record. Both are unchanged by the write-side interface. With a metrics factory whose writer does nothing, 1176:
 * the 880 of a request without metrics, the guard (24), the same {@code CallMeter} as with a sink (104), the
 * request id the server writes at the end (152) and the writer itself (16); no record.
 */
@EnabledIfEnvironmentVariable(named = "SMITHY_JAVA_ALLOCATION_PROBE", matches = "true")
class RequestAllocationProbe {

    @Test
    void bytesAllocatedPerRequest() {
        long without = measure(b -> b, false);
        long withTimeout = measure(b -> b.requestTimeout(Duration.ofSeconds(30)), false);
        long withoutReadingId = measure(b -> b, true);
        long with = measure(b -> b.addMetricsSink(record -> {}), false);
        long withReadingId = measure(b -> b.addMetricsSink(record -> {}), true);
        long withFactory = measure(b -> b.metricsFactory(NoopWriter::new), false);
        long withAcmeShapedFactory =
                measure(b -> b.metricsFactory(AcmeWriter.factory(new SummingAcmeMetrics.Factory())), false);
        var called = InterceptorScope.forOperations("SimpleScalarProperties");
        var notCalled = InterceptorScope.forOperations("GreetingWithErrors");
        long withInterceptors = measure(b -> b.interceptors(new Edges(), new Middle(), new Wrapper()), false);
        long withScoped = measure(b -> b.addInterceptor(new RoutedEdges(), notCalled)
                .addInterceptor(new RoutedEdges(), called)
                .addInterceptor(new Middle(), called)
                .addInterceptor(new Middle(), notCalled)
                .addInterceptor(new Wrapper(), called)
                .addInterceptor(new Wrapper(), notCalled), false);
        System.out.println("PROBE without a metrics sink: " + without + " bytes/request");
        System.out.println("PROBE without a sink, three interceptors: " + withInterceptors + " bytes/request");
        System.out.println("PROBE without a sink, three scoped interceptors and three for another operation: "
                + withScoped + " bytes/request");
        System.out.println("PROBE without a sink, with a request timeout: " + withTimeout + " bytes/request");
        System.out
                .println("PROBE without a sink, handler reads the request id: " + withoutReadingId + " bytes/request");
        System.out.println("PROBE with a metrics sink:    " + with + " bytes/request");
        System.out.println("PROBE with a sink, handler reads the request id: " + withReadingId + " bytes/request");
        System.out.println("PROBE with a factory whose writer does nothing: " + withFactory + " bytes/request");
        System.out.println("PROBE with the Acme-shaped bridge over an object that adds up: "
                + withAcmeShapedFactory + " bytes/request");
        assertThat(without).isLessThan(with);
        assertThat(withTimeout).isEqualTo(without);
    }

    /** Reads the request before anything is known about it, and the completion. */
    private static final class Edges implements ServerInterceptor {
        @Override
        public void readBeforeExecution(RequestHook<?> hook) {}

        @Override
        public void readAfterExecution(CompletionHook hook) {}
    }

    /** The same from routing on, for a scope. */
    private static final class RoutedEdges implements ServerInterceptor {
        @Override
        public void readAfterRouting(OperationRequestHook<?, ?, ?> hook) {}

        @Override
        public void readAfterExecution(CompletionHook hook) {}
    }

    /** Reads the input and replaces the response with itself. */
    private static final class Middle implements ServerInterceptor {
        @Override
        public void readAfterDeserialization(InputHook<?, ?, ?> hook) {}

        @Override
        public <ResponseT> ResponseT modifyBeforeTransmit(ResponseHook<?, ?, ?, ResponseT> hook) {
            return hook.response();
        }
    }

    /** Wraps the handler. */
    private static final class Wrapper implements ServerInterceptor {
        @Override
        public boolean interceptCalls() {
            return true;
        }

        @Override
        public <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
                InputHook<I, O, ?> hook,
                NextCall<I, O> next
        ) {
            return next.proceed(hook.input());
        }
    }

    /** A factory's writer that keeps nothing, so that what is measured is what the server adds around it. */
    private static final class NoopWriter implements MetricsWriter {
        @Override
        public void addCount(String name, double sum, MetricUnit unit, int samples) {}

        @Override
        public void addTimeNanos(String name, long totalNanos, int samples) {}

        @Override
        public void addLevel(String name, double sum, MetricUnit unit, int samples) {}

        @Override
        public void addProperty(String name, Object value) {}

        @Override
        public MetricsWriter newChild() {
            return new NoopWriter();
        }

        @Override
        public MetricsWriter newChild(MetricsGroup group) {
            return new NoopWriter();
        }

        @Override
        public MetricsWriter newUnitOfWork() {
            return new NoopWriter();
        }

        @Override
        public void close() {}
    }

    private static long measure(UnaryOperator<ServerBuilder> configure, boolean readId) {
        var output = SimpleScalarPropertiesOutput.builder().stringValue("x").build();
        long[] ids = new long[1];
        var service = ServerPipelineTest.service(
                readId ? (input, context) -> {
                    ids[0] += context.requestId().length();
                    return output;
                } : (input, context) -> output,
                (input, context) -> GreetingWithErrorsOutput.builder().build());
        var pipeline = ServerPipelineTest.pipeline(service, configure::apply);
        ByteBuffer body = Rpcv2CborCodec.builder()
                .build()
                .serialize(SimpleScalarPropertiesInput.builder().stringValue("x").build());
        HttpRequest request = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("http://localhost/service/RpcV2Protocol/operation/SimpleScalarProperties"))
                .setHeaders(HttpHeaders.of(Map.of(
                        "smithy-protocol",
                        List.of("rpc-v2-cbor"),
                        "content-type",
                        List.of("application/cbor"))))
                .setBody(DataStream.ofByteBuffer(body, "application/cbor"))
                .toUnmodifiable();

        var bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long thread = Thread.currentThread().threadId();
        int requests = 200_000;
        long best = Long.MAX_VALUE;
        // The best of several rounds: the first ones also pay for the compiler.
        for (int round = 0; round < 10; round++) {
            long before = bean.getThreadAllocatedBytes(thread);
            for (int i = 0; i < requests; i++) {
                InProcessExchange.call(pipeline, request);
            }
            best = Math.min(best, (bean.getThreadAllocatedBytes(thread) - before) / requests);
        }
        return best;
    }
}
