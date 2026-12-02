/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2;

import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.Arrays;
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
import org.openjdk.jmh.annotations.Threads;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarProperties;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesInput;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesOutput;
import smithy.protocoltests.rpcv2Cbor.service.RpcV2Protocol;
import software.amazon.smithy.java.cbor.Rpcv2CborCodec;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.server.ConnectionInfo;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.ServerExchange;
import software.amazon.smithy.java.server.core.ServerPipeline;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.protocol.traits.Rpcv2CborTrait;

/**
 * One rpcv2Cbor request through {@link ServerPipeline} with no network, for a response of a given size: what the
 * response body costs between serialization and the transport.
 *
 * <pre>
 * ./gradlew :server:server-rpcv2-cbor:jmh -Pjmh.includes=ServerResponseBenchmark -Pjmh.profilers=gc -Pjmh.fork=3
 * </pre>
 *
 * <p>{@link #inProcess} includes the in-process exchange's own copy of the body, which a network engine does not
 * make. {@link #engineLike} responds as the HTTP/1.1 engine does: the body is copied into a buffer the connection
 * keeps. The numbers mean something only next to each other, one commit against another.
 */
@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class ServerResponseBenchmark {

    /** Bytes in the response's blob member. The serialized response is a few bytes more. */
    @Param({"1", "1024", "16384", "262144"})
    public int size;

    private HttpRequest request;
    private ServerPipeline pipeline;
    /** The same server with an interceptor that looks at the serialized response. */
    private ServerPipeline withResponseHook;
    private final EngineLikeExchange engine = new EngineLikeExchange();
    long checksum;

    @Setup
    public void setup() {
        byte[] blob = new byte[size];
        Arrays.fill(blob, (byte) 'x');
        var output = SimpleScalarPropertiesOutput.builder().blobValue(ByteBuffer.wrap(blob)).build();
        pipeline = pipeline(output, null);
        withResponseHook = pipeline(output, new ServerInterceptor() {
            @Override
            public void readBeforeTransmit(ResponseHook<?, ?, ?, ?> hook) {
                checksum += hook.context().requestId().length();
            }
        });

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
        engine.request = new InProcessExchange(request);
    }

    private static ServerPipeline pipeline(SimpleScalarPropertiesOutput output, ServerInterceptor interceptor) {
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
                .build();
        var builder = Server.builder().addService(service);
        if (interceptor != null) {
            builder.addInterceptor(interceptor);
        }
        return ServerPipeline.create(builder.toConfig());
    }

    /** Over {@link InProcessExchange}, which copies the body for its caller. */
    @Benchmark
    public HttpResponse inProcess() {
        return InProcessExchange.call(pipeline, request);
    }

    /** Over an exchange that copies the body into a buffer it keeps, as a network engine does. */
    @Benchmark
    public int engineLike() {
        engine.reset();
        pipeline.handle(engine);
        return engine.written;
    }

    /** {@link #engineLike} on eight threads at once, each with its own server: they share the codecs' pools. */
    @Benchmark
    @Threads(8)
    public int engineLike8Threads() {
        engine.reset();
        pipeline.handle(engine);
        return engine.written;
    }

    /** The same, on a server with an interceptor that is given the serialized response. */
    @Benchmark
    public int engineLikeWithResponseHook() {
        engine.reset();
        withResponseHook.handle(engine);
        return engine.written;
    }

    /** Reads the request from an in-process exchange and writes the response into one reused array. */
    private static final class EngineLikeExchange implements ServerExchange {
        private InProcessExchange request;
        private byte[] out = new byte[8192];
        private int written;
        private boolean committed;

        void reset() {
            committed = false;
            written = 0;
        }

        @Override
        public String method() {
            return request.method();
        }

        @Override
        public String path() {
            return request.path();
        }

        @Override
        public String rawQuery() {
            return request.rawQuery();
        }

        @Override
        public HttpHeaders headers() {
            return request.headers();
        }

        @Override
        public HttpVersion version() {
            return request.version();
        }

        @Override
        public ConnectionInfo connection() {
            return ConnectionInfo.UNKNOWN;
        }

        @Override
        public long contentLength() {
            return request.contentLength();
        }

        @Override
        public ByteBuffer readBody(long maxBytes) {
            return request.readBody(maxBytes);
        }

        @Override
        public InputStream bodyStream() {
            return request.bodyStream();
        }

        @Override
        public void respond(int status, HttpHeaders headers, ByteBuffer body) {
            int length = body.remaining();
            if (length > out.length) {
                out = new byte[Integer.highestOneBit(length - 1) << 1];
            }
            body.get(body.position(), out, 0, length);
            written = length;
            committed = true;
        }

        @Override
        public void respond(int status, HttpHeaders headers, DataStream body) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isCommitted() {
            return committed;
        }
    }
}
