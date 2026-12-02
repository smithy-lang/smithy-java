/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.server.restjson.buffers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aws.protocoltests.restjson.model.GreetingWithErrors;
import aws.protocoltests.restjson.model.GreetingWithErrorsInput;
import aws.protocoltests.restjson.model.GreetingWithErrorsOutput;
import aws.protocoltests.restjson.model.HttpPayloadWithStructure;
import aws.protocoltests.restjson.model.HttpPayloadWithStructureOutput;
import aws.protocoltests.restjson.model.InvalidGreeting;
import aws.protocoltests.restjson.model.NestedPayload;
import aws.protocoltests.restjson.model.SimpleScalarProperties;
import aws.protocoltests.restjson.model.SimpleScalarPropertiesInput;
import aws.protocoltests.restjson.model.SimpleScalarPropertiesOutput;
import aws.protocoltests.restjson.model.StreamingTraits;
import aws.protocoltests.restjson.model.StreamingTraitsOutput;
import aws.protocoltests.restjson.service.RestJson;
import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.aws.traits.protocols.RestJson1Trait;
import software.amazon.smithy.java.core.schema.SerializableShape;
import software.amazon.smithy.java.core.serde.Codec;
import software.amazon.smithy.java.core.serde.ShapeDeserializer;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.binding.HttpBinding;
import software.amazon.smithy.java.http.binding.ResponseSerializer;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.datastream.PooledDataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.json.JsonCodec;
import software.amazon.smithy.java.server.OperationHandler;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.ServerPipeline;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;

/**
 * The restJson1 protocol keeps a large structure body in the JSON codec's pooled buffer until the transport has
 * read it, under the JSON providers that have pooled buffers, and serves the same bytes under the one that has
 * not. Payload members and streaming outputs are not leased. Runs once per provider.
 */
class ResponseLeaseRestJsonTest {

    /** The Jackson provider serializes into a buffer of its own, so there is nothing to lease. */
    private static final boolean POOLED = !"jackson".equals(System.getProperty("smithy-java.json-provider"));
    private static final String LONG = "v".repeat(3000);

    private static ServerPipeline pipeline(
            OperationHandler<SimpleScalarPropertiesInput, SimpleScalarPropertiesOutput> scalars
    ) {
        var generated = RestJson.create((RestJson) Proxy.newProxyInstance(
                RestJson.class.getClassLoader(),
                new Class<?>[] {RestJson.class},
                (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                }));
        OperationHandler<GreetingWithErrorsInput, GreetingWithErrorsOutput> greeting = (input, context) -> {
            throw InvalidGreeting.builder().message(LONG).build();
        };
        Service service = Service.builder(generated.schema(), generated.typeRegistry(), generated.schemaIndex())
                .protocols(RestJson1Trait.ID)
                .operation(SimpleScalarProperties.instance(), scalars)
                .operation(GreetingWithErrors.instance(), greeting)
                .operation(StreamingTraits.instance(),
                        (input, context) -> StreamingTraitsOutput.builder()
                                .foo("stream")
                                // Not replayable, so it is sent as a stream and not as a buffer.
                                .blob(DataStream.ofInputStream(
                                        new ByteArrayInputStream(LONG.getBytes(StandardCharsets.UTF_8)),
                                        "application/octet-stream",
                                        LONG.length()))
                                .build())
                .operation(HttpPayloadWithStructure.instance(),
                        (input, context) -> HttpPayloadWithStructureOutput.builder()
                                .nested(NestedPayload.builder().greeting(LONG).name("n").build())
                                .build())
                .build();
        return ServerPipeline.create(Server.builder().addService(service).disableAuthentication().toConfig());
    }

    private static LeaseProbeExchange serve(ServerPipeline pipeline, String method, String path) {
        var exchange = new LeaseProbeExchange(request(method, path));
        pipeline.handle(exchange);
        return exchange;
    }

    private static HttpRequest request(String method, String path) {
        return HttpRequest.create()
                .setMethod(method)
                .setUri(SmithyUri.of("http://localhost" + path))
                .setBody(DataStream.ofBytes("{}".getBytes(StandardCharsets.UTF_8), "application/json"));
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    @Test
    void aLargeStructureBodyIsLeasedFromTheSecondResponseOn() {
        var pipeline = pipeline((input, context) -> SimpleScalarPropertiesOutput.builder()
                .foo("header")
                .stringValue(LONG)
                .build());

        var first = serve(pipeline, "PUT", "/SimpleScalarProperties");
        assertThat(first.status).isEqualTo(200);
        assertThat(text(first.sent)).contains(LONG);
        assertThat(first.headers.firstValue("x-foo")).isEqualTo("header");
        // The first response of an operation is an array of its own.
        assertThat(first.leased()).isFalse();

        var second = serve(pipeline, "PUT", "/SimpleScalarProperties");
        assertThat(second.sent).isEqualTo(first.sent);
        assertThat(second.headers.firstValue("x-foo")).isEqualTo("header");
        assertThat(second.headers.firstValue("content-type")).isEqualTo("application/json");
        assertThat(second.leased()).isEqualTo(POOLED);
        if (POOLED) {
            // The array went back to the pool, and overwriting it changes nothing anyone holds.
            assertThat(second.takeBodyArrayFromPoolAndOverwrite()).isTrue();
            assertThat(second.sent).isEqualTo(first.sent);
        }

        // The in-process caller's response is a copy and survives the same treatment.
        var response = InProcessExchange.call(pipeline, request("PUT", "/SimpleScalarProperties"));
        var third = serve(pipeline, "PUT", "/SimpleScalarProperties");
        if (POOLED) {
            assertThat(third.takeBodyArrayFromPoolAndOverwrite()).isTrue();
        }
        var body = response.body().asByteBuffer();
        byte[] bytes = new byte[body.remaining()];
        body.get(bytes);
        assertThat(bytes).isEqualTo(first.sent);
    }

    @Test
    void aLargeErrorIsLeasedFromTheSecondResponseOn() {
        var pipeline = pipeline((input, context) -> SimpleScalarPropertiesOutput.builder().build());

        var first = serve(pipeline, "PUT", "/GreetingWithErrors");
        assertThat(first.status).isEqualTo(400);
        assertThat(text(first.sent)).contains(LONG);
        assertThat(first.headers.firstValue("x-amzn-errortype")).contains("InvalidGreeting");
        assertThat(first.leased()).isFalse();

        var second = serve(pipeline, "PUT", "/GreetingWithErrors");
        assertThat(second.status).isEqualTo(400);
        assertThat(second.sent).isEqualTo(first.sent);
        assertThat(second.headers.firstValue("x-amzn-errortype")).contains("InvalidGreeting");
        assertThat(second.leased()).isEqualTo(POOLED);
        if (POOLED) {
            assertThat(second.takeBodyArrayFromPoolAndOverwrite()).isTrue();
            assertThat(second.sent).isEqualTo(first.sent);
        }
    }

    @Test
    void aSmallBodyIsNeverLeased() {
        var pipeline = pipeline((input, context) -> SimpleScalarPropertiesOutput.builder()
                .stringValue("small")
                .build());
        for (int i = 0; i < 3; i++) {
            var exchange = serve(pipeline, "PUT", "/SimpleScalarProperties");
            assertThat(text(exchange.sent)).contains("small");
            assertThat(exchange.leased()).isFalse();
        }
    }

    @Test
    void aStreamingOutputAndAPayloadStructureAreNotLeased() throws Exception {
        var pipeline = pipeline((input, context) -> SimpleScalarPropertiesOutput.builder().build());
        for (int i = 0; i < 3; i++) {
            var streamed = serve(pipeline, "POST", "/StreamingTraits");
            assertThat(streamed.status).isEqualTo(200);
            assertThat(streamed.sent).isNull();
            assertThat(streamed.stream.asInputStream().readAllBytes()).isEqualTo(LONG.getBytes(StandardCharsets.UTF_8));

            var payload = serve(pipeline, "PUT", "/HttpPayloadWithStructure");
            assertThat(payload.status).isEqualTo(200);
            assertThat(text(payload.sent)).contains(LONG);
            assertThat(payload.leased()).isFalse();
        }
    }

    /**
     * A pooled stream that the application returns as a payload is the application's: the server reads it and
     * does not release it, whether or not the operation's responses are large enough to be leased.
     */
    @Test
    void aPooledPayloadTheApplicationReturnsStaysTheApplications() {
        byte[] content = LONG.getBytes(StandardCharsets.UTF_8);
        var recycled = new ArrayList<byte[]>();
        byte[] array = Arrays.copyOf(content, 4096);
        var payload = DataStream.ofLeasedBytes(array, 0, content.length, "application/octet-stream", recycled::add);
        var generated = RestJson.create((RestJson) Proxy.newProxyInstance(
                RestJson.class.getClassLoader(),
                new Class<?>[] {RestJson.class},
                (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                }));
        for (boolean hooks : new boolean[] {false, true}) {
            var builder = Server.builder()
                    .addService(Service.builder(generated.schema(), generated.typeRegistry(), generated.schemaIndex())
                            .protocols(RestJson1Trait.ID)
                            .operation(StreamingTraits.instance(),
                                    (input, context) -> StreamingTraitsOutput.builder().blob(payload).build())
                            .build())
                    .disableAuthentication();
            if (hooks) {
                builder.addInterceptor(new ServerInterceptor() {
                    @Override
                    public void readBeforeTransmit(ResponseHook<?, ?, ?, ?> hook) {}
                });
            }
            var pipeline = ServerPipeline.create(builder.toConfig());
            // Often enough for the operation to be known for large responses.
            for (int i = 0; i < 4; i++) {
                var exchange = serve(pipeline, "POST", "/StreamingTraits");
                assertThat(exchange.status).isEqualTo(200);
                assertThat(exchange.sent).isEqualTo(content);
                // Never the application's pooled array itself, which the server may not keep or give back.
                assertThat(exchange.backingArray).isNotSameAs(array);
                assertThat(payload.isReleased()).isFalse();
                assertThat(recycled).isEmpty();
            }
        }
    }

    /** A JSON codec whose streams are leases the test can count, and that says which way it was asked. */
    private static final class CountingCodec implements Codec {
        private final Codec json = JsonCodec.builder().useJsonName(true).useTimestampFormat(true).build();
        final List<PooledDataStream> leases = new ArrayList<>();
        final List<byte[]> recycled = new ArrayList<>();
        int copies;

        @Override
        public ShapeSerializer createSerializer(OutputStream sink) {
            return json.createSerializer(sink);
        }

        @Override
        public ShapeDeserializer createDeserializer(ByteBuffer source) {
            return json.createDeserializer(source);
        }

        @Override
        public ByteBuffer serialize(SerializableShape shape) {
            copies++;
            return json.serialize(shape);
        }

        @Override
        public DataStream serializeToDataStream(SerializableShape shape, String contentType) {
            ByteBuffer bytes = json.serialize(shape);
            byte[] array = new byte[8192];
            int length = bytes.remaining();
            bytes.get(array, 0, length);
            var lease = DataStream.ofLeasedBytes(array, 0, length, contentType, recycled::add);
            leases.add(lease);
            return lease;
        }
    }

    private static ResponseSerializer serializer(CountingCodec codec, String header) {
        return new HttpBinding().responseSerializer()
                .operation(SimpleScalarProperties.instance())
                .payloadCodec(codec)
                .payloadMediaType("application/json")
                .shapeValue(SimpleScalarPropertiesOutput.builder().foo(header).stringValue(LONG).build());
    }

    /**
     * The body is serialized before the headers are bound. When a header then cannot be written, the response
     * never reaches its caller, so the serializer must give the body's lease back itself.
     */
    @Test
    void aBodyWhoseHeadersCannotBeBoundGivesItsLeaseBack() {
        var codec = new CountingCodec();
        var serializer = serializer(codec, "not\na header value").leaseBody(true);

        assertThatThrownBy(serializer::serializeResponse).isInstanceOf(RuntimeException.class);

        // A lease was made, not a copy, and it was ended exactly once.
        assertThat(codec.copies).isZero();
        assertThat(codec.leases).hasSize(1);
        assertThat(codec.leases.get(0).isReleased()).isTrue();
        assertThat(codec.recycled).hasSize(1);
        assertThat(serializer.leasedBody()).isNull();
    }

    @Test
    void aLeasedBodyIsHandedToTheCallerUnreleasedAndOnlyWhenAskedFor() {
        var codec = new CountingCodec();
        var leasing = serializer(codec, "fine").leaseBody(true);
        var response = leasing.serializeResponse();
        assertThat(codec.leases).hasSize(1);
        assertThat(leasing.leasedBody()).isSameAs(codec.leases.get(0)).isSameAs(response.body());
        assertThat(codec.leases.get(0).isReleased()).isFalse();
        assertThat(codec.recycled).isEmpty();

        // Without the opt-in the body is a copy and there is nothing to release.
        var plain = serializer(codec, "fine");
        var copied = plain.serializeResponse();
        assertThat(codec.leases).hasSize(1);
        assertThat(codec.copies).isEqualTo(1);
        assertThat(plain.leasedBody()).isNull();
        assertThat(copied.body()).isNotInstanceOf(PooledDataStream.class);
    }
}
