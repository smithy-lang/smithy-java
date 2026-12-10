/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.dynamicclient.plugins;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.instanceOf;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.aws.client.awsjson.AwsJson1Protocol;
import software.amazon.smithy.java.aws.client.restjson.RestJsonClientProtocol;
import software.amazon.smithy.java.client.core.ClientConfig;
import software.amazon.smithy.java.client.core.ClientPlugin;
import software.amazon.smithy.java.client.core.ClientProtocol;
import software.amazon.smithy.java.client.core.ClientProtocolFactory;
import software.amazon.smithy.java.client.core.ProtocolSettings;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeResolver;
import software.amazon.smithy.java.dynamicclient.DynamicClient;
import software.amazon.smithy.java.dynamicclient.settings.ProtocolPrioritySetting;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.traits.Trait;

class DetectProtocolPluginTest {

    private static final ShapeId SERVICE = ShapeId.from("smithy.example#MultiProtocol");
    private static final ShapeId RPCV2_CBOR = ShapeId.from("smithy.protocols#rpcv2Cbor");
    private static final ShapeId AWS_JSON_1_0 = ShapeId.from("aws.protocols#awsJson1_0");
    private static final ShapeId REST_JSON_1 = ShapeId.from("aws.protocols#restJson1");
    private static final ShapeId REST_XML = ShapeId.from("aws.protocols#restXml");
    private static final ShapeId CUSTOM_A = ShapeId.from("smithy.example#aProtocol");
    private static final ShapeId CUSTOM_B = ShapeId.from("smithy.example#bProtocol");

    private static Model model;

    @BeforeAll
    static void setup() {
        model = Model.assembler()
                .addUnparsedModel("test.smithy", """
                        $version: "2"
                        namespace smithy.example

                        // restJson1 is applied first so that model order can't be what picks the protocol.
                        @aws.protocols#restJson1
                        @aws.protocols#awsJson1_0
                        service MultiProtocol {
                            operations: [DoThing]
                        }

                        @http(method: "POST", uri: "/")
                        operation DoThing {
                            input := {}
                            output := {}
                        }
                        """)
                .discoverModels()
                .assemble()
                .unwrap();
    }

    private static DynamicClient.Builder builder() {
        return DynamicClient.builder()
                .serviceId(SERVICE)
                .model(model)
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .endpointResolver(EndpointResolver.staticEndpoint("https://example.com"));
    }

    @Test
    void ordersByShapeIdWithoutPriority() {
        var client = builder().build();

        // aws.protocols#awsJson1_0 sorts before aws.protocols#restJson1.
        assertThat(client.config().protocol(), instanceOf(AwsJson1Protocol.class));
    }

    @Test
    void usesCustomPriority() {
        var client = builder().protocolPriority(List.of(REST_XML, REST_JSON_1, AWS_JSON_1_0)).build();

        assertThat(client.config().protocol(), instanceOf(RestJsonClientProtocol.class));
    }

    @Test
    void explicitProtocolTakesPrecedenceOverPriority() {
        var protocol = new RestJsonClientProtocol(SERVICE);
        var client = builder()
                .protocolPriority(List.of(AWS_JSON_1_0))
                .protocol(protocol)
                .build();

        assertThat(client.config().protocol(), instanceOf(RestJsonClientProtocol.class));
    }

    @Test
    void ordersByShapeIdRegardlessOfDiscoveryOrderWithoutPriority() {
        var serviceProtocols = Set.of(AWS_JSON_1_0, REST_JSON_1, RPCV2_CBOR, CUSTOM_A);
        var factories = List.of(factory(REST_JSON_1), factory(RPCV2_CBOR), factory(CUSTOM_A), factory(AWS_JSON_1_0));

        for (var discovered : List.of(factories, new ArrayList<>(factories).reversed())) {
            var ordered = DetectProtocolPlugin.orderFactories(discovered, serviceProtocols, List.of());

            assertThat(ids(ordered), contains(AWS_JSON_1_0, REST_JSON_1, CUSTOM_A, RPCV2_CBOR));
        }
    }

    @Test
    void listedProtocolsComeFirstRegardlessOfDiscoveryOrder() {
        var serviceProtocols = Set.of(AWS_JSON_1_0, REST_JSON_1, RPCV2_CBOR, CUSTOM_A, CUSTOM_B);
        var factories = List.of(
                factory(REST_JSON_1),
                factory(CUSTOM_B),
                factory(AWS_JSON_1_0),
                factory(CUSTOM_A),
                factory(RPCV2_CBOR),
                factory(REST_XML));
        var priority = List.of(RPCV2_CBOR, REST_XML, REST_JSON_1);

        for (var discovered : List.of(factories, new ArrayList<>(factories).reversed())) {
            var ordered = DetectProtocolPlugin.orderFactories(discovered, serviceProtocols, priority);

            // REST_XML is listed but isn't a service protocol, so it's skipped.
            assertThat(ids(ordered), contains(RPCV2_CBOR, REST_JSON_1, AWS_JSON_1_0, CUSTOM_A, CUSTOM_B));
        }
    }

    @Test
    void priorityCanBeSetByPlugin() {
        // Plugins in the FIRST phase run before the protocol is detected.
        var client = builder()
                .addPlugin(new ClientPlugin() {
                    @Override
                    public Phase getPluginPhase() {
                        return Phase.FIRST;
                    }

                    @Override
                    public void configureClient(ClientConfig.Builder config) {
                        config.putConfig(ProtocolPrioritySetting.PROTOCOL_PRIORITY, List.of(REST_JSON_1));
                    }
                })
                .build();

        assertThat(client.config().protocol(), instanceOf(RestJsonClientProtocol.class));
    }

    @Test
    void customPriorityCanPreferUnlistedProtocols() {
        var serviceProtocols = Set.of(CUSTOM_B, AWS_JSON_1_0, CUSTOM_A);
        var factories = List.of(factory(AWS_JSON_1_0), factory(CUSTOM_A), factory(CUSTOM_B));

        var ordered = DetectProtocolPlugin.orderFactories(factories, serviceProtocols, List.of(CUSTOM_B));

        assertThat(ids(ordered), contains(CUSTOM_B, AWS_JSON_1_0, CUSTOM_A));
    }

    private static List<ShapeId> ids(List<ClientProtocolFactory<Trait>> factories) {
        return factories.stream().map(ClientProtocolFactory::id).toList();
    }

    private static ClientProtocolFactory<Trait> factory(ShapeId id) {
        return new ClientProtocolFactory<>() {
            @Override
            public ShapeId id() {
                return id;
            }

            @Override
            public ClientProtocol<?, ?> createProtocol(ProtocolSettings settings, Trait trait) {
                throw new UnsupportedOperationException();
            }
        };
    }
}
