/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import software.amazon.smithy.java.metrics.MetricKey;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.metrics.MetricsWriterFactory;
import software.amazon.smithy.java.server.Assembler.Hand;
import software.amazon.smithy.java.server.Assembler.Offer;
import software.amazon.smithy.java.server.Assembler.PluginDecl;
import software.amazon.smithy.java.server.Assembler.Waiver;
import software.amazon.smithy.java.server.auth.Authenticator;
import software.amazon.smithy.java.server.auth.Authorizer;
import software.amazon.smithy.java.server.plugins.Feature;
import software.amazon.smithy.java.server.plugins.OperationScope;
import software.amazon.smithy.java.server.plugins.ServerSetting;
import software.amazon.smithy.java.server.plugins.Slot;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Everything a builder was told that the resolver reads. The builder writes one; resolving takes a copy, so that
 * a resolution reads what was declared when it began and nothing that is declared afterwards.
 *
 * <p>The lists may be in any order: what has a position carries it.
 */
final class Declarations {

    /**
     * The application's choice of the owner of a slot.
     *
     * @param call which call of select it was, from 1
     */
    record Select(int call, Slot slot, String contributionId) {
        String describe() {
            return "ServerBuilder.select(" + slot + ", \"" + contributionId + "\") (call " + call + ")";
        }
    }

    /**
     * A feature the application enabled.
     *
     * @param position where the call is among the builder's declarations, from 1
     * @param name the name of the instance, or null for the whole server
     * @param settings the settings the application gave, or null
     * @param scope the operations a named instance is for, or null
     */
    record Enable(int position, String name, Feature<?> feature, Object settings, OperationScope scope) {
        String describe() {
            return "ServerBuilder.enable(" + (name == null ? "" : "\"" + name + "\", ") + feature.id()
                    + ") (declaration " + position + ")";
        }
    }

    /**
     * The application's choice of the plugin that provides a feature.
     *
     * @param call which call of provider it was, from 1
     */
    record ProviderChoice(int call, String featureId, String pluginId) {
        String describe() {
            return "ServerBuilder.provider(" + featureId + ", \"" + pluginId + "\") (call " + call + ")";
        }
    }

    /**
     * The application's opting out of what a model declares.
     *
     * @param position where the call is among the builder's declarations, from 1
     * @param service the service it is for, or null for every hosted service
     */
    record Disable(int position, String featureId, ShapeId service) {
        String describe() {
            return "ServerBuilder.disableModelFeature(" + featureId + (service == null ? "" : ", " + service)
                    + ") (declaration " + position + ")";
        }
    }

    /** How many declarations were taken: the position of the last one, from 1. */
    int count;
    final List<Service> services = new ArrayList<>();
    /** For each service, the position of its addService call. */
    final List<Integer> servicePositions = new ArrayList<>();
    final List<Disable> disables = new ArrayList<>();
    /** The policy ids the builder was given. */
    final List<String> policies = new ArrayList<>();
    final List<Hand> hands = new ArrayList<>();
    final List<PluginDecl> plugins = new ArrayList<>();
    final List<Enable> enables = new ArrayList<>();
    /** For each feature id, the provider the application chose. */
    final Map<String, ProviderChoice> providers = new LinkedHashMap<>();
    int providerCalls;
    final List<Waiver> waivers = new ArrayList<>();
    final List<Select> selects = new ArrayList<>();
    final List<Offer<Authorizer>> authorizers = new ArrayList<>();
    final List<Offer<MetricsWriterFactory>> metricsFactories = new ArrayList<>();
    final List<Offer<Authenticator>> authenticators = new ArrayList<>();
    final List<Offer<MetricsSink>> metricsSinks = new ArrayList<>();
    final List<MetricKey> metricKeys = new ArrayList<>();
    final Set<ShapeId> additionalProtocols = new LinkedHashSet<>();
    /** The settings the application gave a value, with the value. */
    final Map<ServerSetting<?>, Object> settings = new LinkedHashMap<>();
    /** The engine the application supplied as an object, or null. */
    ServerProvider engineProvider;

    Declarations copy() {
        var copy = new Declarations();
        copy.count = count;
        copy.services.addAll(services);
        copy.servicePositions.addAll(servicePositions);
        copy.disables.addAll(disables);
        copy.policies.addAll(policies);
        copy.hands.addAll(hands);
        copy.plugins.addAll(plugins);
        copy.enables.addAll(enables);
        copy.providers.putAll(providers);
        copy.providerCalls = providerCalls;
        copy.waivers.addAll(waivers);
        copy.selects.addAll(selects);
        copy.authorizers.addAll(authorizers);
        copy.metricsFactories.addAll(metricsFactories);
        copy.authenticators.addAll(authenticators);
        copy.metricsSinks.addAll(metricsSinks);
        copy.metricKeys.addAll(metricKeys);
        copy.additionalProtocols.addAll(additionalProtocols);
        copy.settings.putAll(settings);
        copy.engineProvider = engineProvider;
        return copy;
    }
}
