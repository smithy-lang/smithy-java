/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import smithy.protocoltests.rpcv2Cbor.model.GreetingWithErrors;
import smithy.protocoltests.rpcv2Cbor.model.GreetingWithErrorsInput;
import smithy.protocoltests.rpcv2Cbor.model.GreetingWithErrorsOutput;
import smithy.protocoltests.rpcv2Cbor.model.InvalidGreeting;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarProperties;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesInput;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesOutput;
import smithy.protocoltests.rpcv2Cbor.service.RpcV2Protocol;
import software.amazon.smithy.java.cbor.Rpcv2CborCodec;
import software.amazon.smithy.java.codecs.commons.OutputBuffers;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.SerializableShape;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.framework.model.InternalFailureException;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.io.datastream.ByteArrayRecycler;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.server.ConnectionInfo;
import software.amazon.smithy.java.server.OperationHandler;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerBuilder;
import software.amazon.smithy.java.server.ServerMetrics;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.OperationPlan;
import software.amazon.smithy.java.server.core.ServerCall;
import software.amazon.smithy.java.server.core.ServerExchange;
import software.amazon.smithy.java.server.core.ServerPipeline;
import software.amazon.smithy.java.server.core.ServerProtocol;
import software.amazon.smithy.java.server.core.ServerProtocolProvider;
import software.amazon.smithy.java.server.interceptors.CompletionHook;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.protocol.traits.Rpcv2CborTrait;

/**
 * A response body that stays in a pooled buffer until the transport has read it: on every way a request can end,
 * the buffer is given back exactly once, and nothing reads it afterwards.
 *
 * <p>Most tests use a protocol whose pooled arrays are <b>overwritten the moment they are recycled</b>, so a read
 * after release cannot go unnoticed: it sees {@code 0x5A} where the response was. The last tests use the real
 * rpcv2Cbor protocol and the codecs' own pool.
 */
class ResponseLeaseTest {

    private static final Rpcv2CborCodec CODEC = Rpcv2CborCodec.builder().build();
    private static final ShapeId LEASING = ShapeId.from("test.buffers#leasing");
    private static final HttpHeaders HEADERS = HttpHeaders.of(Map.of("content-type", List.of("application/cbor")));
    private static final byte OVERWRITTEN = 0x5A;

    private static final SimpleScalarPropertiesOutput LARGE = SimpleScalarPropertiesOutput.builder()
            .blobValue(ByteBuffer.wrap(filled(3000, (byte) 'r')))
            .build();
    private static final SimpleScalarPropertiesOutput SMALL =
            SimpleScalarPropertiesOutput.builder().stringValue("small").build();
    private static final String LONG_MESSAGE = "m".repeat(2000);

    private static byte[] filled(int length, byte value) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, value);
        return bytes;
    }

    private static byte[] bytes(SerializableShape shape) {
        ByteBuffer buffer = CODEC.serialize(shape);
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }

    private static byte[] bytes(ByteBuffer buffer) {
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(buffer.position(), bytes);
        return bytes;
    }

    /** Hands out arrays and overwrites each one when it comes back. */
    private static final class Pool implements ByteArrayRecycler {
        final List<byte[]> handedOut = new ArrayList<>();
        final List<byte[]> recycled = new ArrayList<>();
        /** How many arrays fail to be recycled, after being recorded, before recycling works. */
        int failures;

        byte[] acquire(int length) {
            byte[] array = new byte[Math.max(4096, Integer.highestOneBit(Math.max(1, length - 1)) << 1)];
            handedOut.add(array);
            return array;
        }

        @Override
        public void recycle(byte[] array) {
            recycled.add(array);
            Arrays.fill(array, OVERWRITTEN);
            if (failures > 0) {
                failures--;
                throw new IllegalStateException("The pool is broken");
            }
        }

        /** Every array came back exactly once. */
        void assertAllRecycledOnce() {
            assertThat(recycled).hasSameSizeAs(handedOut);
            for (byte[] array : handedOut) {
                assertThat(recycled.stream().filter(r -> r == array).count()).isEqualTo(1);
            }
        }
    }

    /**
     * Claims every request, reads the input as CBOR and puts every response into an array from {@link Pool}.
     */
    private static final class LeasingProtocol implements ServerProtocol {
        private final Pool pool;
        private final Map<String, OperationPlan<?, ?>> plans = new HashMap<>();
        /** What {@link ServerCall#leasesResponse()} answered for each response. */
        final List<Boolean> asked = new ArrayList<>();
        /** Lease even when the call says not to: the pipeline must cope with a protocol that does. */
        boolean always;
        /** Thrown by {@code serializeOutput} after it has given the call its response. */
        RuntimeException failAfterResponse;

        LeasingProtocol(Pool pool, List<OperationPlan<?, ?>> plans) {
            this.pool = pool;
            for (var plan : plans) {
                this.plans.put(plan.operation().name(), plan);
            }
        }

        @Override
        public ShapeId id() {
            return LEASING;
        }

        @Override
        public boolean claim(ServerCall call) {
            return true;
        }

        @Override
        public OperationPlan<?, ?> route(ServerCall call) {
            String path = call.path();
            return plans.get(path.substring(path.lastIndexOf('/') + 1));
        }

        @Override
        public <I extends SerializableStruct> I deserializeInput(OperationPlan<I, ?> plan, ServerCall call) {
            return CODEC.deserializeShape(call.body(), plan.apiOperation().inputBuilder());
        }

        @Override
        public <O extends SerializableStruct> void serializeOutput(
                OperationPlan<?, O> plan,
                ServerCall call,
                O output
        ) {
            respond(call, 200, output);
            if (failAfterResponse != null) {
                var failure = failAfterResponse;
                failAfterResponse = null;
                throw failure;
            }
        }

        @Override
        public void serializeError(OperationPlan<?, ?> plan, ServerCall call, ModeledException error) {
            respond(call, ModeledException.getHttpStatusCode(error.schema()), error);
        }

        private void respond(ServerCall call, int status, SerializableShape shape) {
            byte[] serialized = bytes(shape);
            boolean lease = call.leasesResponse();
            asked.add(lease);
            if (lease || always) {
                byte[] array = pool.acquire(serialized.length);
                System.arraycopy(serialized, 0, array, 0, serialized.length);
                call.leasedResponse(
                        status,
                        HEADERS,
                        DataStream.ofLeasedBytes(array, 0, serialized.length, "application/cbor", pool));
            } else {
                call.response(status, HEADERS, ByteBuffer.wrap(serialized));
            }
        }
    }

    private final Pool pool = new Pool();
    private LeasingProtocol protocol;

    private ServerPipeline pipeline(
            OperationHandler<SimpleScalarPropertiesInput, SimpleScalarPropertiesOutput> scalars,
            Function<ServerBuilder, ServerBuilder> configure
    ) {
        var implementation = (RpcV2Protocol) Proxy.newProxyInstance(
                RpcV2Protocol.class.getClassLoader(),
                new Class<?>[] {RpcV2Protocol.class},
                (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                });
        var generated = RpcV2Protocol.create(implementation);
        OperationHandler<GreetingWithErrorsInput, GreetingWithErrorsOutput> greeting = (input, context) -> {
            throw InvalidGreeting.builder().message(LONG_MESSAGE).build();
        };
        Service service = Service.builder(generated.schema(), generated.typeRegistry(), generated.schemaIndex())
                .protocols(LEASING)
                .operation(SimpleScalarProperties.instance(), scalars)
                .operation(GreetingWithErrors.instance(), greeting)
                .build();
        var provider = new ServerProtocolProvider() {
            @Override
            public ShapeId protocolId() {
                return LEASING;
            }

            @Override
            public int precedence() {
                return PRECEDENCE_MARKED;
            }

            @Override
            public ServerProtocol create(List<OperationPlan<?, ?>> plans) {
                protocol = new LeasingProtocol(pool, plans);
                return protocol;
            }
        };
        return ServerPipeline.create(
                configure.apply(Server.builder().addService(service)).toConfig(),
                List.of(provider));
    }

    private ServerPipeline pipeline(SimpleScalarPropertiesOutput output) {
        return pipeline((input, context) -> output, b -> b);
    }

    private static HttpRequest scalars() {
        return ServerPipelineTest.scalars("x");
    }

    /** The first large response of an operation is not leased; it tells the plan that the next one should be. */
    private void prime(ServerPipeline pipeline, HttpRequest request) {
        pipeline.handle(new Exchange(request, pool));
        protocol.asked.clear();
        pool.handedOut.clear();
        pool.recycled.clear();
    }

    /** An exchange that copies the body it is given, as a transport must, and can be told to fail. */
    private static final class Exchange implements ServerExchange {
        private final InProcessExchange request;
        private final Pool pool;
        /** How many calls to {@code respond} fail before one succeeds. */
        int failures;
        /** Whether a failing {@code respond} has committed the response first. */
        boolean failAfterCommit;
        /** Thrown by {@code isCommitted}, to make the pipeline itself fail. */
        Error brokenCommitCheck;
        byte[] sent;
        int status;
        boolean committed;
        int recycledAtRespond = -1;
        int recycledAtTerminate = -1;
        byte[] backingArray;
        int bodyLength;

        Exchange(HttpRequest request, Pool pool) {
            this.request = new InProcessExchange(request);
            this.pool = pool;
        }

        @Override
        public void respond(int status, HttpHeaders headers, ByteBuffer body) {
            recycledAtRespond = pool.recycled.size();
            if (failures > 0) {
                failures--;
                committed = failAfterCommit;
                throw new UncheckedIOException(new IOException("The peer has gone"));
            }
            this.status = status;
            this.backingArray = body.hasArray() ? body.array() : null;
            this.bodyLength = body.remaining();
            this.sent = bytes(body);
            committed = true;
        }

        @Override
        public void respond(int status, HttpHeaders headers, DataStream body) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isCommitted() {
            if (brokenCommitCheck != null) {
                throw brokenCommitCheck;
            }
            return committed;
        }

        @Override
        public boolean terminate(boolean awaitTransmission) {
            recycledAtTerminate = pool.recycled.size();
            return committed;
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
    }

    private static void assertOverwritten(byte[] array) {
        for (byte b : array) {
            assertThat(b).isEqualTo(OVERWRITTEN);
        }
    }

    // ---------------------------------------------------------------- the ordinary path

    @Test
    void aLargeResponseIsLeasedAndGivenBackOnceTheTransportHasReadIt() {
        var pipeline = pipeline(LARGE);
        prime(pipeline, scalars());
        var exchange = new Exchange(scalars(), pool);

        pipeline.handle(exchange);

        assertThat(protocol.asked).containsExactly(true);
        assertThat(exchange.sent).isEqualTo(bytes(LARGE));
        // The transport was given the pooled array itself, still the response's.
        assertThat(exchange.backingArray).isSameAs(pool.handedOut.get(0));
        assertThat(exchange.recycledAtRespond).isZero();
        // Given back before the exchange is terminated, which may wait on the peer.
        assertThat(exchange.recycledAtTerminate).isEqualTo(1);
        pool.assertAllRecycledOnce();
        assertOverwritten(pool.handedOut.get(0));
    }

    @Test
    void theFirstLargeResponseOfAnOperationIsNotLeasedAndTheNextIs() {
        var pipeline = pipeline(LARGE);

        pipeline.handle(new Exchange(scalars(), pool));
        pipeline.handle(new Exchange(scalars(), pool));

        assertThat(protocol.asked).containsExactly(false, true);
        pool.assertAllRecycledOnce();
    }

    @Test
    void aSmallResponseIsNeverLeased() {
        var pipeline = pipeline(SMALL);
        for (int i = 0; i < 3; i++) {
            pipeline.handle(new Exchange(scalars(), pool));
        }
        assertThat(protocol.asked).containsExactly(false, false, false);
        assertThat(pool.handedOut).isEmpty();
    }

    @Test
    void aSmallResponseThatArrivesInALeaseIsCopiedAndTheLeaseGivenBackAtOnce() {
        var pipeline = pipeline(SMALL);
        protocol.always = true;
        var exchange = new Exchange(scalars(), pool);

        pipeline.handle(exchange);

        assertThat(exchange.sent).isEqualTo(bytes(SMALL));
        // Already back in the pool, and overwritten, when the transport was given the response.
        assertThat(exchange.recycledAtRespond).isEqualTo(1);
        assertThat(exchange.backingArray).isNotSameAs(pool.handedOut.get(0));
        assertThat(exchange.backingArray).hasSize(exchange.bodyLength);
        pool.assertAllRecycledOnce();
    }

    @Test
    void anOperationWhoseResponsesBecomeSmallStopsLeasing() {
        var output = new SimpleScalarPropertiesOutput[] {LARGE};
        var pipeline = pipeline((input, context) -> output[0], b -> b);
        prime(pipeline, scalars());
        pipeline.handle(new Exchange(scalars(), pool));
        output[0] = SMALL;
        var small = new Exchange(scalars(), pool);
        pipeline.handle(small);
        var next = new Exchange(scalars(), pool);
        pipeline.handle(next);

        // The small response still came in a lease, was copied, and told the plan.
        assertThat(protocol.asked).containsExactly(true, true, false);
        assertThat(small.sent).isEqualTo(bytes(SMALL));
        assertThat(next.sent).isEqualTo(bytes(SMALL));
        pool.assertAllRecycledOnce();
    }

    @Test
    void theInProcessCallerGetsACopyAndNeverThePooledArray() {
        var pipeline = pipeline(LARGE);
        prime(pipeline, scalars());

        HttpResponse response = InProcessExchange.call(pipeline, scalars());

        assertThat(protocol.asked).containsExactly(true);
        pool.assertAllRecycledOnce();
        assertOverwritten(pool.handedOut.get(0));
        // Read only now, after the pooled array has been overwritten.
        assertThat(bytes(response.body().asByteBuffer())).isEqualTo(bytes(LARGE));
    }

    @Test
    void aLargeErrorIsLeased() {
        var pipeline = pipeline(LARGE);
        prime(pipeline, ServerPipelineTest.greeting());
        var exchange = new Exchange(ServerPipelineTest.greeting(), pool);

        pipeline.handle(exchange);

        assertThat(protocol.asked).containsExactly(true);
        assertThat(exchange.status).isEqualTo(400);
        assertThat(exchange.sent).isEqualTo(bytes(InvalidGreeting.builder().message(LONG_MESSAGE).build()));
        assertThat(exchange.backingArray).isSameAs(pool.handedOut.get(0));
        pool.assertAllRecycledOnce();
    }

    @Test
    void theMetricsRecordHasTheSizeOfALeasedBody() {
        var records = new ArrayList<MetricsRecord>();
        var pipeline = pipeline((input, context) -> LARGE, b -> b.addMetricsSink(records::add));
        prime(pipeline, scalars());
        records.clear();

        pipeline.handle(new Exchange(scalars(), pool));

        assertThat(protocol.asked).containsExactly(true);
        // Published after the buffer has gone back: the size was taken while the response was still there.
        assertThat(records).hasSize(1);
        assertThat(records.get(0).count(ServerMetrics.RESPONSE_BODY_BYTES)).isEqualTo(bytes(LARGE).length);
        pool.assertAllRecycledOnce();
    }

    @Test
    void theCompletionHookRunsAfterTheBufferHasGoneBack() {
        var recycledAtCompletion = new ArrayList<Integer>();
        var pipeline = pipeline((input, context) -> LARGE, b -> b.addInterceptor(new ServerInterceptor() {
            @Override
            public void readAfterExecution(CompletionHook hook) {
                recycledAtCompletion.add(pool.recycled.size());
            }
        }));
        prime(pipeline, scalars());
        recycledAtCompletion.clear();

        pipeline.handle(new Exchange(scalars(), pool));

        // A completion hook is given no response, so it does not stop the lease.
        assertThat(protocol.asked).containsExactly(true);
        assertThat(recycledAtCompletion).containsExactly(1);
        pool.assertAllRecycledOnce();
    }

    // ---------------------------------------------------------------- interceptors that see the response

    /** Keeps the body of the response it is shown at each response hook. */
    private final class Keeper implements ServerInterceptor {
        final List<ByteBuffer> kept = new ArrayList<>();
        final List<Integer> recycledWhenShown = new ArrayList<>();

        private void keep(ResponseHook<?, ?, ?, ?> hook) {
            kept.add(((HttpResponse) hook.response()).body().asByteBuffer());
            recycledWhenShown.add(pool.recycled.size());
        }

        @Override
        public void readAfterSerialization(ResponseHook<?, ?, ?, ?> hook) {
            keep(hook);
        }

        @Override
        public void readBeforeTransmit(ResponseHook<?, ?, ?, ?> hook) {
            keep(hook);
        }

        @Override
        public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {
            keep(hook);
        }
    }

    @Test
    void anOperationWithResponseHooksIsNotLeased() {
        var keeper = new Keeper();
        var pipeline = pipeline((input, context) -> LARGE, b -> b.addInterceptor(keeper));

        for (int i = 0; i < 3; i++) {
            pipeline.handle(new Exchange(scalars(), pool));
        }

        assertThat(protocol.asked).containsExactly(false, false, false);
        assertThat(pool.handedOut).isEmpty();
        assertThat(keeper.kept).hasSize(9).allSatisfy(b -> assertThat(bytes(b)).isEqualTo(bytes(LARGE)));
    }

    @Test
    void aLeaseIsCopiedBeforeAnInterceptorIsShownTheResponse() {
        var keeper = new Keeper();
        var pipeline = pipeline((input, context) -> LARGE, b -> b.addInterceptor(keeper));
        // A protocol that leases although it was told not to.
        protocol.always = true;
        var exchange = new Exchange(scalars(), pool);

        pipeline.handle(exchange);

        // The pooled array was back, and overwritten, before the first hook ran.
        assertThat(keeper.recycledWhenShown).containsExactly(1, 1, 1);
        pool.assertAllRecycledOnce();
        assertOverwritten(pool.handedOut.get(0));
        assertThat(exchange.backingArray).isNotSameAs(pool.handedOut.get(0));
        assertThat(exchange.sent).isEqualTo(bytes(LARGE));
        // What the hooks kept is still the response.
        assertThat(keeper.kept).hasSize(3).allSatisfy(b -> assertThat(bytes(b)).isEqualTo(bytes(LARGE)));
    }

    @Test
    void aResponseReplacedByAnInterceptorIsWhatIsSent() {
        byte[] replacement = filled(2000, (byte) 'n');
        var pipeline = pipeline((input, context) -> LARGE, b -> b.addInterceptor(new ServerInterceptor() {
            @Override
            public <ResponseT> ResponseT modifyBeforeTransmit(ResponseHook<?, ?, ?, ResponseT> hook) {
                var response = (HttpResponse) hook.response();
                return hook.asResponseType(response.toModifiableCopy()
                        .setBody(DataStream.ofBytes(replacement, "application/cbor")));
            }
        }));
        protocol.always = true;
        var exchange = new Exchange(scalars(), pool);

        pipeline.handle(exchange);

        assertThat(exchange.sent).isEqualTo(replacement);
        pool.assertAllRecycledOnce();
    }

    @Test
    void anUnroutedRequestOnAServerWithResponseHooksIsCopiedToo() {
        var keeper = new Keeper();
        var pipeline = pipeline((input, context) -> LARGE, b -> b.addInterceptor(keeper));
        protocol.always = true;
        var request = ServerPipelineTest.request("NoSuchOperation", CODEC.serialize(SMALL));
        var exchange = new Exchange(request, pool);

        pipeline.handle(exchange);

        assertThat(exchange.status).isGreaterThanOrEqualTo(400);
        assertThat(protocol.asked).containsExactly(false);
        pool.assertAllRecycledOnce();
        assertThat(keeper.recycledWhenShown).containsExactly(1, 1, 1);
        assertThat(keeper.kept).hasSize(3).allSatisfy(b -> assertThat(bytes(b)).isEqualTo(exchange.sent));
    }

    // ---------------------------------------------------------------- the ways a response can go wrong

    @Test
    void aResponseThatCouldNotBeStartedIsReplacedAndBothBuffersGoBack() {
        var pipeline = pipeline(LARGE);
        prime(pipeline, scalars());
        protocol.always = true;
        var exchange = new Exchange(scalars(), pool);
        exchange.failures = 1;

        pipeline.handle(exchange);

        // The fallback is an internal failure, serialized after the first response and sent in its place.
        assertThat(exchange.status).isEqualTo(500);
        assertThat(exchange.sent)
                .isEqualTo(bytes(InternalFailureException.builder().withoutStackTrace().build()));
        assertThat(pool.handedOut).hasSize(2);
        pool.assertAllRecycledOnce();
    }

    @Test
    void aTransmitThatFailsAfterCommitGivesTheBufferBack() {
        var pipeline = pipeline(LARGE);
        prime(pipeline, scalars());
        var exchange = new Exchange(scalars(), pool);
        exchange.failures = 1;
        exchange.failAfterCommit = true;

        pipeline.handle(exchange);

        assertThat(exchange.sent).isNull();
        assertThat(pool.handedOut).hasSize(1);
        assertThat(exchange.recycledAtTerminate).isEqualTo(1);
        pool.assertAllRecycledOnce();
    }

    @Test
    void aResponseThatIsNeverSentGivesItsBufferBack() {
        var pipeline = pipeline(LARGE);
        prime(pipeline, scalars());
        protocol.always = true;
        var exchange = new Exchange(scalars(), pool);
        // Neither the response nor the fallback can be started.
        exchange.failures = 2;

        pipeline.handle(exchange);

        assertThat(exchange.sent).isNull();
        assertThat(exchange.committed).isFalse();
        assertThat(pool.handedOut).hasSize(2);
        assertThat(exchange.recycledAtTerminate).isEqualTo(2);
        pool.assertAllRecycledOnce();
    }

    @Test
    void anErrorSerializedAfterAFirstSerializationGivesTheFirstBufferBack() {
        var pipeline = pipeline(LARGE);
        prime(pipeline, scalars());
        protocol.always = true;
        // The protocol gives the call its response and then fails.
        protocol.failAfterResponse = new IllegalStateException("after the response was set");
        var exchange = new Exchange(scalars(), pool);

        pipeline.handle(exchange);

        assertThat(exchange.status).isEqualTo(500);
        assertThat(exchange.sent)
                .isEqualTo(bytes(InternalFailureException.builder().withoutStackTrace().build()));
        assertThat(pool.handedOut).hasSize(2);
        // The first was back before the transport saw anything.
        assertThat(exchange.recycledAtRespond).isGreaterThanOrEqualTo(1);
        pool.assertAllRecycledOnce();
    }

    @Test
    void aResponseWhoseReplacedBufferCannotBeGivenBackIsStillEnded() {
        var pipeline = pipeline(LARGE);
        prime(pipeline, scalars());
        protocol.always = true;
        protocol.failAfterResponse = new IllegalStateException("after the response was set");
        // Giving back the first response's buffer fails while the second is being set.
        pool.failures = 1;
        var exchange = new Exchange(scalars(), pool);

        pipeline.handle(exchange);

        // The second lease was not adopted, and was ended all the same; the request got a plain failure.
        assertThat(exchange.status).isEqualTo(500);
        assertThat(pool.handedOut).hasSize(2);
        pool.assertAllRecycledOnce();
    }

    @Test
    void aRequestThatEscapesThePipelineDropsItsBufferInsteadOfRecyclingIt() {
        var pipeline = pipeline(LARGE);
        prime(pipeline, scalars());
        var exchange = new Exchange(scalars(), pool);
        exchange.failures = 1;
        exchange.brokenCommitCheck = new AssertionError("the exchange is broken");

        assertThatThrownBy(() -> pipeline.handle(exchange)).isSameAs(exchange.brokenCommitCheck);

        // Not understood, so not recycled: the array is garbage and nobody else will be given it.
        assertThat(pool.handedOut).hasSize(1);
        assertThat(pool.recycled).isEmpty();
        // And the next request is served as usual.
        var next = new Exchange(scalars(), pool);
        pipeline.handle(next);
        assertThat(next.sent).isEqualTo(bytes(LARGE));
    }

    // ---------------------------------------------------------------- the real protocol and the codecs' pool

    private static ServerPipeline realPipeline(SimpleScalarPropertiesOutput output) {
        var implementation = (RpcV2Protocol) Proxy.newProxyInstance(
                RpcV2Protocol.class.getClassLoader(),
                new Class<?>[] {RpcV2Protocol.class},
                (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                });
        var generated = RpcV2Protocol.create(implementation);
        OperationHandler<GreetingWithErrorsInput, GreetingWithErrorsOutput> greeting = (input, context) -> {
            throw InvalidGreeting.builder().message(LONG_MESSAGE).build();
        };
        Service service = Service.builder(generated.schema(), generated.typeRegistry(), generated.schemaIndex())
                .protocols(Rpcv2CborTrait.ID)
                .operation(SimpleScalarProperties.instance(), (input, context) -> output)
                .operation(GreetingWithErrors.instance(), greeting)
                .build();
        return ServerPipeline.create(Server.builder().addService(service).toConfig());
    }

    /**
     * Takes arrays of {@code array}'s size from the codecs' pool, on the thread that served the request, until
     * it is handed that very array: proof that the array went back. Overwrites it and returns everything.
     */
    private static boolean takeFromPoolAndOverwrite(byte[] array) {
        var pool = OutputBuffers.shared();
        var taken = new ArrayList<byte[]>();
        boolean found = false;
        for (int i = 0; i < 8 && !found; i++) {
            byte[] candidate = pool.acquire(array.length);
            taken.add(candidate);
            found = candidate == array;
        }
        if (found) {
            Arrays.fill(array, OVERWRITTEN);
        }
        for (byte[] candidate : taken) {
            pool.release(candidate);
        }
        return found;
    }

    @Test
    void rpcV2CborLeasesALargeOutputFromTheCodecsPool() {
        var pipeline = realPipeline(LARGE);
        var first = new Exchange(scalars(), new Pool());
        pipeline.handle(first);
        // Not leased yet: an array of exactly the body's size.
        assertThat(first.backingArray).hasSize(first.bodyLength);

        var exchange = new Exchange(scalars(), new Pool());
        pipeline.handle(exchange);

        assertThat(exchange.sent).isEqualTo(bytes(LARGE));
        // A pooled array: a power of two, larger than the body.
        assertThat(exchange.backingArray.length).isGreaterThan(exchange.bodyLength);
        assertThat(Integer.bitCount(exchange.backingArray.length)).isEqualTo(1);
        assertThat(takeFromPoolAndOverwrite(exchange.backingArray)).isTrue();
        assertThat(exchange.sent).isEqualTo(bytes(LARGE));

        // The in-process caller's response survives the same treatment.
        HttpResponse response = InProcessExchange.call(pipeline, scalars());
        var again = new Exchange(scalars(), new Pool());
        pipeline.handle(again);
        assertThat(takeFromPoolAndOverwrite(again.backingArray)).isTrue();
        assertThat(bytes(response.body().asByteBuffer())).isEqualTo(bytes(LARGE));
    }

    @Test
    void rpcV2CborLeasesALargeError() {
        var pipeline = realPipeline(LARGE);
        pipeline.handle(new Exchange(ServerPipelineTest.greeting(), new Pool()));

        var exchange = new Exchange(ServerPipelineTest.greeting(), new Pool());
        pipeline.handle(exchange);

        assertThat(exchange.status).isEqualTo(400);
        byte[] expected = bytes(Document.of(InvalidGreeting.builder().message(LONG_MESSAGE).build()));
        assertThat(exchange.sent).isEqualTo(expected);
        assertThat(exchange.backingArray.length).isGreaterThan(exchange.bodyLength);
        assertThat(takeFromPoolAndOverwrite(exchange.backingArray)).isTrue();
        assertThat(exchange.sent).isEqualTo(expected);
    }

    @Test
    void rpcV2CborDoesNotLeaseASmallOutput() {
        var pipeline = realPipeline(SMALL);
        for (int i = 0; i < 3; i++) {
            var exchange = new Exchange(scalars(), new Pool());
            pipeline.handle(exchange);
            assertThat(exchange.sent).isEqualTo(bytes(SMALL));
            assertThat(exchange.backingArray).hasSize(exchange.bodyLength);
        }
    }
}
