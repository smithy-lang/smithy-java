/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.net.ssl.SSLContext;
import software.amazon.smithy.java.metrics.MetricKey;
import software.amazon.smithy.java.metrics.MetricsSink;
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
 * @param metricsChildGrace how long a request's metrics wait, once the request has ended, for a child that the
 *        application has not closed
 * @param authenticators authenticators by scheme
 * @param authenticationDisabled whether operations with auth schemes may run without an authenticator
 * @param authorizer the authorizer, or null
 * @param additionalProtocols protocols to enable on every service in addition to those named by its traits
 * @param listeners where to listen, and which listeners speak TLS
 * @param maxRequestBodyBytes largest request body accepted for a non-streaming operation
 * @param maxHeaderBytes largest request line plus headers accepted
 * @param idleTimeout how long a connection may sit idle between requests
 * @param headerReadTimeout how long a request's head may take to arrive once its first byte has
 * @param requestTimeout the deadline given to each request, or null for none
 * @param maxConnections most connections open at once
 * @param maxConcurrentRequests most requests in flight at once, or 0 for no limit
 * @param shutdownGracePeriod how long shutdown waits for in-flight requests
 * @param requestIdHeader the header a request's id is taken from and every response has, or null for none
 * @param healthChecks what answers a load balancer, by path
 * @param shutdownDelay how long the server serves on, with its health checks failing, before shutdown begins
 * @param tls the TLS context of the listeners that speak TLS, or null if none does
 * @param lifecycles what the server's plugins acquire at start and release at stop, in the order it starts, with
 *        the one claim of this configuration
 * @param assembly the report of the resolution that made this configuration, or null for one put together by hand
 */
public record ServerConfig(
        List<Service> services,
        InterceptorOrder interceptorOrder,
        List<MetricsSink> metricsSinks,
        List<MetricKey> metricKeys,
        Duration metricsChildGrace,
        List<Authenticator> authenticators,
        boolean authenticationDisabled,
        Authorizer authorizer,
        Set<ShapeId> additionalProtocols,
        List<Listener> listeners,
        long maxRequestBodyBytes,
        int maxHeaderBytes,
        Duration idleTimeout,
        Duration headerReadTimeout,
        Duration requestTimeout,
        int maxConnections,
        int maxConcurrentRequests,
        Duration shutdownGracePeriod,
        String requestIdHeader,
        Map<String, HealthCheck> healthChecks,
        Duration shutdownDelay,
        SSLContext tls,
        ServerLifecycles lifecycles,
        AssemblyReport assembly) {

    /**
     * An address to listen on.
     *
     * @param tls whether connections to it speak TLS, with the server's TLS context, or plaintext
     */
    public record Listener(InetSocketAddress address, boolean tls) {
        public Listener {
            Objects.requireNonNull(address, "address");
        }
    }

    /** An interceptor and the operations it applies to. */
    public record ScopedInterceptor(ServerInterceptor interceptor, InterceptorScope scope) {}

    /**
     * A configuration whose interceptors are a plain list: at every point they run in the order of the list. Every
     * listener speaks TLS if there is a TLS context.
     */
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
                Assembler.inListOrder(List.copyOf(services), interceptors),
                metricsSinks,
                metricKeys,
                ServerSetting.METRICS_CHILD_GRACE.defaultValue(),
                authenticators,
                authenticationDisabled,
                authorizer,
                additionalProtocols,
                listeners.stream().map(address -> new Listener(address, tls != null)).toList(),
                maxRequestBodyBytes,
                maxHeaderBytes,
                idleTimeout,
                headerReadTimeout,
                requestTimeout,
                maxConnections,
                maxConcurrentRequests,
                shutdownGracePeriod,
                null,
                Map.of(),
                ServerSetting.SHUTDOWN_DELAY.defaultValue(),
                tls,
                ServerLifecycles.of(List.of()),
                null);
    }

    /** A configuration with no metric keys registered. */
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

    public ServerConfig {
        services = List.copyOf(services);
        Objects.requireNonNull(interceptorOrder, "interceptorOrder");
        Objects.requireNonNull(lifecycles, "lifecycles");
        metricsSinks = List.copyOf(metricsSinks);
        metricKeys = List.copyOf(metricKeys);
        ServerSetting.METRICS_CHILD_GRACE.cast(Objects.requireNonNull(metricsChildGrace, "metricsChildGrace"));
        authenticators = List.copyOf(authenticators);
        additionalProtocols = Set.copyOf(additionalProtocols);
        listeners = List.copyOf(listeners);
        ServerSetting.REQUEST_ID_HEADER.cast(requestIdHeader);
        healthChecks = Collections.unmodifiableMap(new LinkedHashMap<>(healthChecks));
        ServerSetting.SHUTDOWN_DELAY.cast(Objects.requireNonNull(shutdownDelay, "shutdownDelay"));
        for (var listener : listeners) {
            if (listener.tls() && tls == null) {
                throw new IllegalArgumentException("A listener that speaks TLS needs a TLS context: "
                        + listener.address());
            }
        }
    }
}
