/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.client.core;

import java.util.List;
import java.util.ServiceLoader;
import software.amazon.smithy.aws.traits.ServiceTrait;
import software.amazon.smithy.java.client.core.AutoClientPlugin;
import software.amazon.smithy.java.client.core.ClientConfig;
import software.amazon.smithy.java.client.core.ClientContext;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Supplies the protocol priority list that AWS SDKs use to pick a protocol for AWS services.
 *
 * <p>Clients that pick a protocol from the service's protocol traits, like the dynamic client, use
 * {@link ClientContext#PROTOCOL_PRIORITY} to choose between the protocols a service supports. This plugin sets that
 * list for AWS services, following AWS protocol-selection guidance. The order may change between releases; to always
 * use a specific protocol, set it explicitly on the client.
 *
 * <p><strong>Activation.</strong> Discovered via {@link ServiceLoader} as an {@link AutoClientPlugin} and applied in
 * {@link Phase#FIRST}, but only when no protocol is set and the client's service has the {@code aws.api#service}
 * trait. The list is only set if it isn't already set, so a list configured by the caller takes precedence. For
 * every other service it is inert.
 */
public final class AwsProtocolPriorityPlugin implements AutoClientPlugin {

    private static final TraitKey<ServiceTrait> SERVICE_TRAIT = TraitKey.get(ServiceTrait.class);

    private static final List<ShapeId> AWS_PROTOCOL_PRIORITY = List.of(
            ShapeId.from("smithy.protocols#rpcv2Cbor"),
            ShapeId.from("aws.protocols#awsJson1_0"),
            ShapeId.from("aws.protocols#awsJson1_1"),
            ShapeId.from("aws.protocols#restJson1"),
            ShapeId.from("aws.protocols#restXml"),
            ShapeId.from("aws.protocols#awsQuery"),
            ShapeId.from("aws.protocols#ec2Query"));

    @Override
    public Phase getPluginPhase() {
        // Protocols are picked in the FIRST phase, so the list has to be set in that phase too.
        return Phase.FIRST;
    }

    @Override
    public void configureClient(ClientConfig.Builder config) {
        if (config.protocol() == null && isAwsService(config)) {
            config.putConfigIfAbsent(ClientContext.PROTOCOL_PRIORITY, AWS_PROTOCOL_PRIORITY);
        }
    }

    private static boolean isAwsService(ClientConfig.Builder config) {
        var service = config.service();
        return service != null && service.schema().hasTrait(SERVICE_TRAIT);
    }
}
