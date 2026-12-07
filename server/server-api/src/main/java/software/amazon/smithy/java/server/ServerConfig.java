/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.net.ssl.SSLContext;
import software.amazon.smithy.java.metrics.MetricKey;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.metrics.MetricsWriterFactory;
import software.amazon.smithy.java.server.auth.Authenticator;
import software.amazon.smithy.java.server.auth.Authorizer;
import software.amazon.smithy.java.server.interceptors.InterceptorScope;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.AssemblyReport;
import software.amazon.smithy.java.server.plugins.InterceptorOrder;
import software.amazon.smithy.java.server.plugins.ServerLifecycles;
import software.amazon.smithy.java.server.plugins.ServerSetting;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Immutable server configuration, produced by {@link ServerBuilder}.
 *
 * @param services the services to host
 * @param interceptorOrder for each point of the pipeline, the interceptors bound there in the order they run
 * @param metricsSinks where each request's metrics record goes when the request ends; empty for no metrics
 * @param metricKeys keys of the application's own metrics that get a fixed place in each request's record
 * @param metricsFactory what opens and ends each request's unit of work in place of a record and sinks, or null
 * @param metricsChildGrace how long a request's metrics wait, once the request has ended, for a child that the
 *        application has not closed
 * @param authenticators authenticators by scheme
 * @param authenticationDisabled whether operations with auth schemes may run without an authenticator
 * @param authorizer the authorizer, or null
 * @param additionalProtocols protocols to enable on every service in addition to those named by its traits
 * @param listeners addresses to listen on
 * @param maxRequestBodyBytes largest request body accepted for a non-streaming operation
 * @param maxHeaderBytes largest request line plus headers accepted
 * @param idleTimeout how long a connection may sit idle between requests
 * @param headerReadTimeout how long a request's head may take to arrive once its first byte has
 * @param requestTimeout the deadline given to each request, or null for none
 * @param maxConnections most connections open at once
 * @param maxConcurrentRequests most requests in flight at once, or 0 for no limit
 * @param shutdownGracePeriod how long shutdown waits for in-flight requests
 * @param tls the TLS context every listener uses, or null for plaintext
 * @param lifecycles what the server's plugins acquire at start and release at stop, in the order it starts, with
 *        the one claim of this configuration
 * @param assembly the report of the resolution that made this configuration, or null for one put together by hand
 */
public record ServerConfig(
        List<Service> services,
        InterceptorOrder interceptorOrder,
        List<MetricsSink> metricsSinks,
        List<MetricKey> metricKeys,
        MetricsWriterFactory metricsFactory,
        Duration metricsChildGrace,
        List<Authenticator> authenticators,
        boolean authenticationDisabled,
        Authorizer authorizer,
        Set<ShapeId> additionalProtocols,
        List<InetSocketAddress> listeners,
        long maxRequestBodyBytes,
        int maxHeaderBytes,
        Duration idleTimeout,
        Duration headerReadTimeout,
        Duration requestTimeout,
        int maxConnections,
        int maxConcurrentRequests,
        Duration shutdownGracePeriod,
        SSLContext tls,
        ServerLifecycles lifecycles,
        AssemblyReport assembly) {

    /** An interceptor and the operations it applies to. */
    public record ScopedInterceptor(ServerInterceptor interceptor, InterceptorScope scope) {}

    /**
     * A configuration whose interceptors are a plain list: at every point they run in the order of the list.
     */
    public ServerConfig(
            List<Service> services,
            List<ScopedInterceptor> interceptors,
            List<MetricsSink> metricsSinks,
            List<MetricKey> metricKeys,
            MetricsWriterFactory metricsFactory,
            List<Authenticator> authenticators,
            boolean authenticationDisabled,
            Authorizer authorizer,
            Set<ShapeId> additionalProtocols,
            List<InetSocketAddress> listeners,
            long maxRequestBodyBytes,
            int maxHeaderBytes,
            Duration idleTimeout,
            Duration headerReadTimeout,
            Duration requestTimeout,
            int maxConnections,
            int maxConcurrentRequests,
            Duration shutdownGracePeriod,
            SSLContext tls
    ) {
        this(
                services,
                Assembler.inListOrder(List.copyOf(services), interceptors),
                metricsSinks,
                metricKeys,
                metricsFactory,
                ServerSetting.METRICS_CHILD_GRACE.defaultValue(),
                authenticators,
                authenticationDisabled,
                authorizer,
                additionalProtocols,
                listeners,
                maxRequestBodyBytes,
                maxHeaderBytes,
                idleTimeout,
                headerReadTimeout,
                requestTimeout,
                maxConnections,
                maxConcurrentRequests,
                shutdownGracePeriod,
                tls,
                ServerLifecycles.of(List.of()),
                null);
    }

    /** A configuration with no metric keys registered and no metrics factory. */
    public ServerConfig(
            List<Service> services,
            List<ScopedInterceptor> interceptors,
            List<MetricsSink> metricsSinks,
            List<Authenticator> authenticators,
            boolean authenticationDisabled,
            Authorizer authorizer,
            Set<ShapeId> additionalProtocols,
            List<InetSocketAddress> listeners,
            long maxRequestBodyBytes,
            int maxHeaderBytes,
            Duration idleTimeout,
            Duration headerReadTimeout,
            Duration requestTimeout,
            int maxConnections,
            int maxConcurrentRequests,
            Duration shutdownGracePeriod,
            SSLContext tls
    ) {
        this(
                services,
                interceptors,
                metricsSinks,
                List.of(),
                (MetricsWriterFactory) null,
                authenticators,
                authenticationDisabled,
                authorizer,
                additionalProtocols,
                listeners,
                maxRequestBodyBytes,
                maxHeaderBytes,
                idleTimeout,
                headerReadTimeout,
                requestTimeout,
                maxConnections,
                maxConcurrentRequests,
                shutdownGracePeriod,
                tls);
    }

    /** A configuration with no metrics factory. */
    public ServerConfig(
            List<Service> services,
            List<ScopedInterceptor> interceptors,
            List<MetricsSink> metricsSinks,
            List<MetricKey> metricKeys,
            List<Authenticator> authenticators,
            boolean authenticationDisabled,
            Authorizer authorizer,
            Set<ShapeId> additionalProtocols,
            List<InetSocketAddress> listeners,
            long maxRequestBodyBytes,
            int maxHeaderBytes,
            Duration idleTimeout,
            Duration headerReadTimeout,
            Duration requestTimeout,
            int maxConnections,
            int maxConcurrentRequests,
            Duration shutdownGracePeriod,
            SSLContext tls
    ) {
        this(
                services,
                interceptors,
                metricsSinks,
                metricKeys,
                (MetricsWriterFactory) null,
                authenticators,
                authenticationDisabled,
                authorizer,
                additionalProtocols,
                listeners,
                maxRequestBodyBytes,
                maxHeaderBytes,
                idleTimeout,
                headerReadTimeout,
                requestTimeout,
                maxConnections,
                maxConcurrentRequests,
                shutdownGracePeriod,
                tls);
    }

    /**
     * @throws IllegalArgumentException if there are metrics sinks and a metrics factory: a sink receives the
     *         records the server makes, and with a factory it makes none
     */
    public ServerConfig {
        services = List.copyOf(services);
        Objects.requireNonNull(interceptorOrder, "interceptorOrder");
        Objects.requireNonNull(lifecycles, "lifecycles");
        metricsSinks = List.copyOf(metricsSinks);
        metricKeys = List.copyOf(metricKeys);
        ServerSetting.METRICS_CHILD_GRACE.cast(Objects.requireNonNull(metricsChildGrace, "metricsChildGrace"));
        if (metricsFactory != null && !metricsSinks.isEmpty()) {
            throw new IllegalArgumentException("A server has metrics sinks or a metrics factory, not both: a sink "
                    + "receives the MetricsRecord the server opens for each request, and with a metrics factory "
                    + "the server opens none. Write to both from the factory's writer instead.");
        }
        authenticators = List.copyOf(authenticators);
        additionalProtocols = Set.copyOf(additionalProtocols);
        listeners = List.copyOf(listeners);
    }
}
