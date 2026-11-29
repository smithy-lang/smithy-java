/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.server.restjson;

import static org.assertj.core.api.Assertions.assertThat;

import aws.protocoltests.restjson.model.StreamingTraits;
import aws.protocoltests.restjson.model.StreamingTraitsOutput;
import aws.protocoltests.restjson.service.RestJson;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.aws.traits.protocols.RestJson1Trait;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.ServerPipeline;
import software.amazon.smithy.java.server.interceptors.RequestHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;

/**
 * A streaming request body supplied by an interceptor is released when the exchange ends, even if the handler
 * neither reads nor closes it.
 */
class StreamingReplacementTest {

    @Test
    void theStreamOpenedForAReplacedStreamingBodyIsClosed() {
        var generated = RestJson.create((RestJson) Proxy.newProxyInstance(
                RestJson.class.getClassLoader(),
                new Class<?>[] {RestJson.class},
                (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                }));
        var sizes = new ArrayList<Long>();
        Service service = Service.builder(generated.schema(), generated.typeRegistry(), generated.schemaIndex())
                .protocols(RestJson1Trait.ID)
                .operation(StreamingTraits.instance(), (input, context) -> {
                    // The handler looks at the stream's length and returns without reading or closing it.
                    sizes.add(input.getBlob().contentLength());
                    return StreamingTraitsOutput.builder().build();
                })
                .build();

        var closes = new AtomicInteger();
        // Larger than the read-ahead, so it stays a live stream rather than becoming a buffer.
        var source = new ByteArrayInputStream(new byte[70_000]) {
            @Override
            public void close() {
                closes.incrementAndGet();
            }
        };
        var replace = new ServerInterceptor() {
            @Override
            public <RequestT> RequestT modifyBeforeRouting(RequestHook<RequestT> hook) {
                return hook.asRequestType(hook.mapRequest(HttpRequest.class)
                        .toModifiableCopy()
                        .setBody(DataStream.ofInputStream(source, "application/octet-stream", 70_000)));
            }
        };
        var pipeline = ServerPipeline.create(
                Server.builder().addService(service).interceptors(replace).disableAuthentication().toConfig());
        var response = InProcessExchange.call(pipeline,
                HttpRequest.create()
                        .setMethod("POST")
                        .setUri(SmithyUri.of("http://localhost/StreamingTraits"))
                        .setBody(DataStream.ofBytes(new byte[1])));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(sizes).containsExactly(70_000L);
        assertThat(closes.get()).isGreaterThanOrEqualTo(1);
    }
}
