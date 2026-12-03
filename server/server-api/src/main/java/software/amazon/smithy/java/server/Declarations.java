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

    /** How many declarations were taken: the position of the last one, from 1. */
    int count;
    final List<Service> services = new ArrayList<>();
    final List<Hand> hands = new ArrayList<>();
    final List<PluginDecl> plugins = new ArrayList<>();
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
        copy.hands.addAll(hands);
        copy.plugins.addAll(plugins);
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
