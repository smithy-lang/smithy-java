/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2json;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import smithy.protocoltests.rpcv2Json.model.GreetingWithErrors;
import smithy.protocoltests.rpcv2Json.model.GreetingWithErrorsInput;
import smithy.protocoltests.rpcv2Json.model.GreetingWithErrorsOutput;
import smithy.protocoltests.rpcv2Json.model.InvalidGreeting;
import smithy.protocoltests.rpcv2Json.model.SimpleScalarProperties;
import smithy.protocoltests.rpcv2Json.model.SimpleScalarPropertiesOutput;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.server.OperationHandler;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.ServerPipeline;
import software.amazon.smithy.protocol.traits.Rpcv2JsonTrait;

/**
 * The rpcv2Json protocol keeps a large response in the JSON codec's pooled buffer until the transport has read
 * it, under the JSON providers that have pooled buffers, and serves the same bytes under the one that has not.
 * Runs once per provider.
 */
class ResponseLeaseJsonTest {

    /** The Jackson provider serializes into a buffer of its own, so there is nothing to lease. */
    private static final boolean POOLED = !"jackson".equals(System.getProperty("smithy-java.json-provider"));
    private static final String LONG = "v".repeat(3000);

    private static ServerPipeline pipeline(SimpleScalarPropertiesOutput output) {
        var type = smithy.protocoltests.rpcv2Json.service.RpcV2JsonProtocol.class;
        var generated = smithy.protocoltests.rpcv2Json.service.RpcV2JsonProtocol.create(
                type.cast(
                        Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
                            throw new UnsupportedOperationException(method.getName());
                        })));
        OperationHandler<GreetingWithErrorsInput, GreetingWithErrorsOutput> greeting = (input, context) -> {
            throw InvalidGreeting.builder().message(LONG).build();
        };
        Service service = Service.builder(generated.schema(), generated.typeRegistry(), generated.schemaIndex())
                .protocols(Rpcv2JsonTrait.ID)
                .operation(SimpleScalarProperties.instance(), (input, context) -> output)
                .operation(GreetingWithErrors.instance(), greeting)
                .build();
        return ServerPipeline.create(Server.builder().addService(service).toConfig());
    }

    private static HttpRequest request(String operation) {
        return HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("http://localhost/service/RpcV2JsonProtocol/operation/" + operation))
                .setHeaders(HttpHeaders.of(Map.of(
                        "smithy-protocol",
                        List.of("rpc-v2-json"),
                        "content-type",
                        List.of("application/json"))))
                .setBody(DataStream.ofBytes("{}".getBytes(StandardCharsets.UTF_8), "application/json"));
    }

    private static LeaseProbeExchange serve(ServerPipeline pipeline, String operation) {
        var exchange = new LeaseProbeExchange(request(operation));
        pipeline.handle(exchange);
        return exchange;
    }

    @Test
    void aLargeOutputIsLeasedFromTheSecondResponseOn() {
        var pipeline = pipeline(SimpleScalarPropertiesOutput.builder().stringValue(LONG).build());

        var first = serve(pipeline, "SimpleScalarProperties");
        assertThat(first.status).isEqualTo(200);
        assertThat(new String(first.sent, StandardCharsets.UTF_8)).contains(LONG);
        // The first response of an operation is an array of its own.
        assertThat(first.leased()).isFalse();

        var second = serve(pipeline, "SimpleScalarProperties");
        assertThat(second.sent).isEqualTo(first.sent);
        assertThat(second.leased()).isEqualTo(POOLED);
        if (POOLED) {
            // The array went back to the pool, and overwriting it changes nothing anyone holds.
            assertThat(second.takeBodyArrayFromPoolAndOverwrite()).isTrue();
            assertThat(second.sent).isEqualTo(first.sent);
        }

        // The in-process caller's response is a copy and survives the same treatment.
        var response = InProcessExchange.call(pipeline, request("SimpleScalarProperties"));
        var third = serve(pipeline, "SimpleScalarProperties");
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
        var pipeline = pipeline(SimpleScalarPropertiesOutput.builder().build());

        var first = serve(pipeline, "GreetingWithErrors");
        assertThat(first.status).isEqualTo(400);
        assertThat(new String(first.sent, StandardCharsets.UTF_8)).contains(LONG);
        assertThat(first.leased()).isFalse();

        var second = serve(pipeline, "GreetingWithErrors");
        assertThat(second.status).isEqualTo(400);
        assertThat(second.sent).isEqualTo(first.sent);
        assertThat(second.leased()).isEqualTo(POOLED);
        if (POOLED) {
            assertThat(second.takeBodyArrayFromPoolAndOverwrite()).isTrue();
            assertThat(second.sent).isEqualTo(first.sent);
        }
    }

    @Test
    void aSmallOutputIsNeverLeased() {
        var pipeline = pipeline(SimpleScalarPropertiesOutput.builder().stringValue("small").build());
        for (int i = 0; i < 3; i++) {
            var exchange = serve(pipeline, "SimpleScalarProperties");
            assertThat(new String(exchange.sent, StandardCharsets.UTF_8)).contains("small");
            assertThat(exchange.leased()).isFalse();
        }
    }
}
