/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.client.core;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.aws.client.awsjson.AwsJson1Protocol;
import software.amazon.smithy.java.client.core.ClientConfig;
import software.amazon.smithy.java.client.core.ClientContext;
import software.amazon.smithy.java.client.core.ClientPlugin;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeResolver;
import software.amazon.smithy.java.client.rpcv2.RpcV2CborProtocol;
import software.amazon.smithy.java.dynamicclient.DynamicClient;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.shapes.ShapeId;

class AwsProtocolPriorityPluginTest {

    private static final ShapeId AWS_JSON_1_0 = ShapeId.from("aws.protocols#awsJson1_0");

    // Ordered by shape ID, aws.protocols#awsJson1_0 comes before smithy.protocols#rpcv2Cbor, but AWS SDKs prefer
    // rpcv2Cbor.
    private static final String MODEL = """
            $version: "2"
            namespace smithy.example

            %s
            @aws.protocols#awsJson1_0
            @smithy.protocols#rpcv2Cbor
            service Example {
                version: "2020-01-01"
                operations: [DoThing]
            }

            operation DoThing {
                input := {}
                output := {}
            }
            """;

    private static DynamicClient.Builder builder(boolean awsService) {
        var model = Model.assembler()
                .addUnparsedModel("test.smithy",
                        MODEL.formatted(awsService ? "@aws.api#service(sdkId: \"Example\")" : ""))
                .discoverModels()
                .assemble()
                .unwrap();
        return DynamicClient.builder()
                .serviceId(ShapeId.from("smithy.example#Example"))
                .model(model)
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .endpointResolver(EndpointResolver.staticEndpoint("https://example.com"));
    }

    @Test
    void appliesAwsProtocolPriorityToAwsServices() {
        var client = builder(true).build();

        assertInstanceOf(RpcV2CborProtocol.class, client.config().protocol());
    }

    @Test
    void callerConfiguredPriorityTakesPrecedence() {
        var client = builder(true).protocolPriority(List.of(AWS_JSON_1_0)).build();

        assertInstanceOf(AwsJson1Protocol.class, client.config().protocol());
    }

    @Test
    void callerPluginInFirstPhaseTakesPrecedence() {
        var client = builder(true)
                .addPlugin(new ClientPlugin() {
                    @Override
                    public Phase getPluginPhase() {
                        return Phase.FIRST;
                    }

                    @Override
                    public void configureClient(ClientConfig.Builder config) {
                        config.putConfig(ClientContext.PROTOCOL_PRIORITY, List.of(AWS_JSON_1_0));
                    }
                })
                .build();

        assertInstanceOf(AwsJson1Protocol.class, client.config().protocol());
    }

    @Test
    void doesNotApplyToNonAwsServices() {
        var client = builder(false).build();

        assertInstanceOf(AwsJson1Protocol.class, client.config().protocol());
        assertNull(client.config().context().get(ClientContext.PROTOCOL_PRIORITY));
    }

    @Test
    void doesNotApplyWhenAutoPluginsAreDisabled() {
        var client = builder(true).disableAutoPlugins().build();

        assertInstanceOf(AwsJson1Protocol.class, client.config().protocol());
    }

    @Test
    void doesNotApplyWhenProtocolIsSet() {
        var client =
                builder(true).protocol(new AwsJson1Protocol(ShapeId.from("smithy.example#Example")))
                        .build();

        assertInstanceOf(AwsJson1Protocol.class, client.config().protocol());
        assertNull(client.config().context().get(ClientContext.PROTOCOL_PRIORITY));
    }
}
