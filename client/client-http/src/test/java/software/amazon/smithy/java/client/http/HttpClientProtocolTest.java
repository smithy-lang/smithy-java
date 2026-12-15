/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.http;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.Codec;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.java.endpoints.Endpoint;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.model.shapes.ShapeId;

public class HttpClientProtocolTest {
    private static final HttpClientProtocol PROTOCOL = new HttpClientProtocol(ShapeId.from("foo#Bar")) {
        @Override
        public Codec payloadCodec() {
            return null;
        }

        @Override
        public <I extends SerializableStruct, O extends SerializableStruct> HttpRequest createRequest(
                ApiOperation<I, O> operation,
                I input,
                Context context,
                SmithyUri endpoint
        ) {
            return null;
        }

        @Override
        public <I extends SerializableStruct,
                O extends SerializableStruct> O deserializeResponse(
                        ApiOperation<I, O> operation,
                        Context context,
                        TypeRegistry errorRegistry,
                        HttpRequest request,
                        HttpResponse response
                ) {
            return null;
        }
    };

    @Test
    public void mergesPaths() throws Exception {
        var endpoint = Endpoint.builder().uri("https://example.com/foo%20/bar").build();
        var request = HttpRequest.create()
                .setMethod("GET")
                .setUri(SmithyUri.of(null, null, -1, "/bam%20", null))
                .toUnmodifiable();
        var merged = PROTOCOL.setServiceEndpoint(request, endpoint);

        // It concats the endpoints and maintains percent encoding.
        assertThat(merged.uri().toString(), equalTo("https://example.com/foo%20/bar/bam%20"));
    }

    @Test
    public void setServiceEndpointLeavesAModifiableRequestUnchanged() {
        var endpoint = Endpoint.builder()
                .uri("https://example.com/prefix")
                .putProperty(HttpContext.ENDPOINT_RESOLVER_HTTP_HEADERS,
                        HttpHeaders.of(Map.of("x-endpoint", List.of("a"))))
                .build();
        var request = HttpRequest.create()
                .setMethod("GET")
                .setUri(SmithyUri.of(null, null, -1, "/s", null));

        // A retry merges the endpoint into the same request again.
        PROTOCOL.setServiceEndpoint(request, endpoint);
        var merged = PROTOCOL.setServiceEndpoint(request, endpoint);

        assertThat(request.uri().getPath(), equalTo("/s"));
        assertThat(request.headers().allValues("x-endpoint"), empty());
        assertThat(merged.uri().toString(), equalTo("https://example.com/prefix/s"));
        assertThat(merged.headers().allValues("x-endpoint"), contains("a"));
    }
}
