/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.client.awsquery;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeResolver;
import software.amazon.smithy.java.client.http.mock.MockPlugin;
import software.amazon.smithy.java.client.http.mock.MockQueue;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.dynamicclient.DynamicClient;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * A dynamic client that detects a Query protocol from the model must pass the service version to it.
 */
class QueryProtocolDetectionTest {

    private static final Model MODEL = Model.assembler()
            .addUnparsedModel("test.smithy", """
                    $version: "2"
                    namespace smithy.example

                    use aws.protocols#awsQuery
                    use aws.protocols#ec2Query

                    @awsQuery
                    @xmlNamespace(uri: "https://example.com")
                    service Metrics {
                        version: "2010-08-01"
                        operations: [PutMetric]
                    }

                    @ec2Query
                    @xmlNamespace(uri: "https://example.com")
                    service Instances {
                        version: "2016-11-15"
                        operations: [PutMetric]
                    }

                    operation PutMetric {
                        input := {
                            name: String
                        }
                        output: Unit
                    }
                    """)
            .discoverModels()
            .assemble()
            .unwrap();

    @ParameterizedTest
    @CsvSource({
            "smithy.example#Metrics, 2010-08-01",
            "smithy.example#Instances, 2016-11-15"
    })
    void detectedProtocolUsesTheServiceVersion(String service, String version) {
        var queue = new MockQueue().enqueue(HttpResponse.create()
                .setStatusCode(200)
                .setBody(DataStream.ofString("<PutMetricResponse xmlns=\"https://example.com\"/>"))
                .toUnmodifiable());
        var mock = MockPlugin.builder().addQueue(queue).build();
        var client = DynamicClient.builder()
                .serviceId(ShapeId.from(service))
                .model(MODEL)
                .addPlugin(mock)
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .build();

        client.call("PutMetric", Document.ofObject(Map.of("name", "n")));

        assertThat(mock.getRequests(), hasSize(1));
        var body = mock.getRequests().get(0).request().body().asByteBuffer();
        var form = StandardCharsets.UTF_8.decode(body).toString();
        assertThat(form, containsString("Version=" + version));
    }
}
