/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import javax.net.ssl.SSLContext;
import software.amazon.smithy.java.metrics.MetricKey;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.server.auth.Authenticator;
import software.amazon.smithy.java.server.auth.Authorizer;
import software.amazon.smithy.java.server.interceptors.InterceptorScope;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Immutable server configuration, produced by {@link ServerBuilder}.
 *
 * @param services the services to host
 * @param interceptors interceptors with their scopes, in registration order
 * @param metricsSinks where each request's metrics record goes when the request ends; empty for no metrics
 * @param metricKeys keys of the application's own metrics that get a fixed place in each request's record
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
 */
public record ServerConfig(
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
        SSLContext tls) {

    /** An interceptor and the operations it applies to. */
    public record ScopedInterceptor(ServerInterceptor interceptor, InterceptorScope scope) {}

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
        interceptors = List.copyOf(interceptors);
        metricsSinks = List.copyOf(metricsSinks);
        metricKeys = List.copyOf(metricKeys);
        authenticators = List.copyOf(authenticators);
        additionalProtocols = Set.copyOf(additionalProtocols);
        listeners = List.copyOf(listeners);
    }
}
