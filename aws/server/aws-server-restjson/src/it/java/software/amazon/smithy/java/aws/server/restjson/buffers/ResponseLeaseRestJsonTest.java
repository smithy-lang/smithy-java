/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.server.restjson.buffers;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.aws.traits.protocols.RestJson1Trait;
import software.amazon.smithy.java.codecs.commons.OutputBuffers;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.server.OperationHandler;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.ServerPipeline;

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
     * The body is serialized before the headers are bound. When a header then cannot be written, nothing has
     * been given to the call yet, so the serializer must give the body's buffer back itself.
     */
    @Test
    void aBodyWhoseHeadersCannotBeBoundGivesItsBufferBack() {
        var value = new String[] {"first" + LONG};
        var header = new String[] {"fine"};
        var pipeline = pipeline((input, context) -> SimpleScalarPropertiesOutput.builder()
                .foo(header[0])
                .stringValue(value[0])
                .build());
        // The second response of the operation would be leased.
        assertThat(serve(pipeline, "PUT", "/SimpleScalarProperties").status).isEqualTo(200);

        // A body that no other response has ever had, with a header that cannot be written.
        String token = UUID.randomUUID().toString();
        // The token is at the end: the failure response that follows is serialized into the same pooled array
        // and overwrites its beginning.
        value[0] = LONG + token;
        header[0] = "not\na header value";
        var failed = serve(pipeline, "PUT", "/SimpleScalarProperties");

        assertThat(failed.status).isEqualTo(500);
        assertThat(text(failed.sent)).doesNotContain(token);
        if (POOLED) {
            // The array that body was serialized into is back in the pool: this thread is handed an array that
            // holds it, and only the release of that body's lease can have put it there.
            assertThat(poolHoldsAnArrayWith(token)).isTrue();
        }
    }

    /** Whether the codecs' pool, on this thread, holds an array with {@code token} in it. */
    private static boolean poolHoldsAnArrayWith(String token) {
        var pool = OutputBuffers.shared();
        var taken = new ArrayList<byte[]>();
        boolean found = false;
        for (int size = 4096; size <= 32 * 1024; size *= 2) {
            for (int i = 0; i < 8; i++) {
                byte[] candidate = pool.acquire(size);
                taken.add(candidate);
                found |= text(candidate).contains(token);
            }
        }
        for (byte[] candidate : taken) {
            pool.release(candidate);
        }
        return found;
    }
}
