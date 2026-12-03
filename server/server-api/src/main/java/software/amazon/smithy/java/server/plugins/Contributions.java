/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import software.amazon.smithy.java.metrics.MetricKey;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.metrics.MetricsWriterFactory;
import software.amazon.smithy.java.server.auth.Authenticator;
import software.amazon.smithy.java.server.auth.Authorizer;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.model.shapes.ShapeId;

/** Where a plugin declares what it contributes, while it assembles. Closed when {@code assemble} returns. */
public interface Contributions {

    /**
     * Contributes an interceptor: a whole {@link ServerInterceptor}, which takes part in the points whose hook
     * it overrides and is ordered separately at each. Its full id is {@code <plugin id>/<local id>}.
     *
     * @param localId a name no other contribution of this plugin has, of any kind: letters, digits, {@code .}, {@code _},
     *        {@code -}
     * @return the binding, to say where the interceptor goes
     */
    InterceptorBinding interceptor(String localId, ServerInterceptor interceptor);

    /**
     * Offers the authenticator of its auth scheme. A scheme has one owner; authenticators of different schemes
     * add up, and the order they are tried in is the model's.
     */
    SlotOffer authenticator(String localId, Authenticator authenticator);

    /** Offers the server's authorizer. A server has one. */
    SlotOffer authorizer(String localId, Authorizer authorizer);

    /**
     * Offers what opens each request's unit of work. A server has one, and then no metrics sinks: a factory
     * together with any sink fails the build.
     */
    SlotOffer metricsFactory(String localId, MetricsWriterFactory factory);

    /** Adds a sink for each request's metrics record. Sinks add up. */
    void metricsSink(String localId, MetricsSink sink);

    /** Names keys that get a fixed place in every request's record, as {@code ServerBuilder.addMetricKeys}. */
    void metricKeys(MetricKey... keys);

    /** Enables protocols on every service, as {@code ServerBuilder.additionalProtocols}. */
    void additionalProtocols(ShapeId... protocols);

    /**
     * Contributes what the plugin acquires when the server starts and releases when it stops. The lifecycle must
     * be constructed in {@code assemble}, anew each time, and must acquire nothing until it is started.
     */
    LifecycleBinding lifecycle(String localId, ServerLifecycle lifecycle);
}
