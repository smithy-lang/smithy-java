/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.net.SocketAddress;
import java.time.Duration;
import javax.net.ssl.SSLSession;
import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.metrics.MetricsWriter;
import software.amazon.smithy.java.server.ConnectionInfo;
import software.amazon.smithy.java.server.RequestContext;

/**
 * What remains of a request's context once its exchange has ended: values only, with no reference to the exchange,
 * its buffers or the connection, so it can be kept by whoever receives it.
 */
final class CompletedContext implements RequestContext, ConnectionInfo {

    private final String requestId;
    private final ApiOperation<?, ?> operation;
    private final Identity identity;
    private final Context attributes;
    private final SocketAddress remoteAddress;
    private final SocketAddress localAddress;
    private final SSLSession tlsSession;
    private final boolean cancelled;
    private final MetricsWriter metrics;

    /**
     * @param copyAttributes false to report no attributes, used when copying them failed
     */
    CompletedContext(ServerCall call, boolean copyAttributes) {
        this.requestId = call.requestId();
        this.operation = call.operation();
        this.identity = call.identity();
        if (copyAttributes) {
            // A copy: later changes to the request's attributes do not change what was reported.
            var copy = Context.create();
            call.attributes().copyTo(copy);
            this.attributes = Context.unmodifiableView(copy);
        } else {
            this.attributes = Context.empty();
        }
        this.cancelled = call.isCancelled();
        // The request's own record, not a copy: it is still open when the completion hooks run.
        this.metrics = call.metrics();
        var connection = call.connection();
        this.remoteAddress = connection.remoteAddress();
        this.localAddress = connection.localAddress();
        this.tlsSession = connection.tlsSession();
    }

    @Override
    public String requestId() {
        return requestId;
    }

    @Override
    public ApiOperation<?, ?> operation() {
        return operation;
    }

    @Override
    public Identity identity() {
        return identity;
    }

    @Override
    public Duration remainingTime() {
        return null;
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public ConnectionInfo connection() {
        return this;
    }

    @Override
    public Context attributes() {
        return attributes;
    }

    @Override
    public MetricsWriter metrics() {
        return metrics;
    }

    @Override
    public SocketAddress remoteAddress() {
        return remoteAddress;
    }

    @Override
    public SocketAddress localAddress() {
        return localAddress;
    }

    @Override
    public SSLSession tlsSession() {
        return tlsSession;
    }
}
