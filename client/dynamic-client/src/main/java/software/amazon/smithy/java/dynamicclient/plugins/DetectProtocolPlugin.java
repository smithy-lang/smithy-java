/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.dynamicclient.plugins;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import software.amazon.smithy.java.client.core.AutoClientPlugin;
import software.amazon.smithy.java.client.core.ClientConfig;
import software.amazon.smithy.java.client.core.ClientPlugin;
import software.amazon.smithy.java.client.core.ClientProtocol;
import software.amazon.smithy.java.client.core.ClientProtocolFactory;
import software.amazon.smithy.java.client.core.ProtocolSettings;
import software.amazon.smithy.java.client.core.plugins.DiscoverTransportPlugin;
import software.amazon.smithy.java.dynamicclient.DynamicClient;
import software.amazon.smithy.java.dynamicclient.settings.ModelSetting;
import software.amazon.smithy.java.dynamicclient.settings.ProtocolPrioritySetting;
import software.amazon.smithy.java.dynamicclient.settings.ServiceIdSetting;
import software.amazon.smithy.java.dynamicschemas.SchemaConverter;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.knowledge.ServiceIndex;
import software.amazon.smithy.model.shapes.ServiceShape;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.traits.Trait;

/**
 * DynamicClient attempts to detect the protocol to use from the model.
 *
 * <p>If a protocol is already set on the client, this plugin does nothing. Otherwise, when the service has more than
 * one protocol trait with an available {@link ClientProtocolFactory}, the protocols in the protocol priority list
 * (see {@link ProtocolPrioritySetting}) are tried first, in list order, followed by the other protocols ordered by
 * shape ID. There is no default list, so without one the protocols are only ordered by shape ID. Either way, the
 * result never depends on the order implementations are discovered.
 *
 * <p>If a transport is already manually defined, then this plugin only picks a protocol that matches the transport
 * based on the presence of a protocol trait and a {@link ClientProtocolFactory}. Otherwise, it discovers a transport
 * for the picked protocol.
 *
 * <p>{@link DynamicClient} adds this plugin to every client it builds. It runs in {@link Phase#FIRST} after plugins
 * that were added before it in the same phase, including {@link AutoClientPlugin} plugins, so they can supply a
 * protocol priority list.
 */
@SuppressWarnings("unchecked")
public final class DetectProtocolPlugin implements ClientPlugin {

    public static final DetectProtocolPlugin INSTANCE = new DetectProtocolPlugin();
    private static final List<ClientProtocolFactory<Trait>> PROTOCOL_FACTORIES = new ArrayList<>();

    static {
        for (var protocolImpl : ServiceLoader.load(ClientProtocolFactory.class,
                ClientProtocolFactory.class.getClassLoader())) {
            PROTOCOL_FACTORIES.add((ClientProtocolFactory<Trait>) protocolImpl);
        }
    }

    @Override
    public Phase getPluginPhase() {
        return Phase.FIRST;
    }

    @Override
    public void configureClient(ClientConfig.Builder config) {
        if (config.protocol() != null) {
            return;
        }

        var model = config.context().get(ModelSetting.MODEL);
        if (model == null) {
            return;
        }

        var service = config.context().get(ServiceIdSetting.SERVICE_ID);
        if (service == null) {
            return;
        }

        ServiceIndex serviceIndex = ServiceIndex.of(model);
        var protocols = serviceIndex.getProtocols(service);

        if (protocols.isEmpty()) {
            throw new IllegalArgumentException(
                    "No protocol() was provided, and no protocol definition traits "
                            + "were found on service " + service);
        }

        var priority = config.context().get(ProtocolPrioritySetting.PROTOCOL_PRIORITY);
        if (priority == null) {
            priority = List.of();
        }

        var transport = config.transport();
        for (var protocolImpl : orderFactories(PROTOCOL_FACTORIES, protocols.keySet(), priority)) {
            var protocol = createProtocol(model, service, protocols, protocolImpl);
            // When a transport is set, only use a protocol that has the same message exchange as the transport.
            if (transport == null || protocol.messageExchange().equals(transport.messageExchange())) {
                config.protocol(protocol);
                // DiscoverTransportPlugin ran before a protocol was set, so discover the transport now.
                if (transport == null && config.pluginPredicate().test(DiscoverTransportPlugin.INSTANCE)) {
                    DiscoverTransportPlugin.INSTANCE.configureClient(config);
                }
                return;
            }
        }

        throw new IllegalArgumentException(
                "Could not find any matching protocol implementations for the "
                        + "following protocol traits attached to service " + service
                        + ": " + protocols.keySet()
                        + " (transport set?=" + (transport == null ? "no" : transport.getClass().getName()) + ")");
    }

    /**
     * Orders the factories of the protocols supported by a service by preference.
     *
     * <p>Factories whose protocol is in {@code priority} come first, in list order, followed by the remaining
     * factories ordered by shape ID. If more than one factory has the same protocol ID, the first one wins.
     *
     * @param factories Available protocol factories, in discovery order.
     * @param serviceProtocols Protocol trait IDs applied to the service.
     * @param priority Priority ordered protocol trait IDs.
     * @return the factories of the service's protocols, from most to least preferred.
     */
    static List<ClientProtocolFactory<Trait>> orderFactories(
            List<ClientProtocolFactory<Trait>> factories,
            Collection<ShapeId> serviceProtocols,
            List<ShapeId> priority
    ) {
        Map<ShapeId, ClientProtocolFactory<Trait>> candidates = new LinkedHashMap<>();
        for (var factory : factories) {
            if (serviceProtocols.contains(factory.id())) {
                candidates.putIfAbsent(factory.id(), factory);
            }
        }
        List<ClientProtocolFactory<Trait>> result = new ArrayList<>(candidates.values());
        result.sort(Comparator.<ClientProtocolFactory<Trait>>comparingInt(f -> rank(priority, f.id()))
                .thenComparing(f -> f.id().toString()));
        return result;
    }

    private static int rank(List<ShapeId> priority, ShapeId id) {
        int index = priority.indexOf(id);
        return index == -1 ? Integer.MAX_VALUE : index;
    }

    private static ClientProtocol<?, ?> createProtocol(
            Model model,
            ShapeId service,
            Map<ShapeId, Trait> protocols,
            ClientProtocolFactory<Trait> protocolImpl
    ) {
        var converter = new SchemaConverter(model);
        var serviceShape = model.expectShape(service, ServiceShape.class);
        var serviceSchema = converter.getSchema(serviceShape);
        // Pass the same settings a generated client gets from the model. Some protocols, like AWS Query and EC2
        // Query, require the service version.
        var settings = ProtocolSettings.builder()
                .service(service)
                .serviceSchema(serviceSchema)
                .serviceVersion(serviceShape.getVersion())
                .build();
        return protocolImpl.createProtocol(settings, protocols.get(protocolImpl.id()));
    }
}
