/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.time.Duration;
import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.metrics.MetricsWriter;

/**
 * Per-request information given to handlers and interceptors.
 */
public interface RequestContext {

    /** A unique id for this request. Generated on first use, and the same from then on. */
    String requestId();

    /** The operation being called, or null before routing. */
    ApiOperation<?, ?> operation();

    /** The authenticated caller, or null if the request is anonymous or not yet authenticated. */
    Identity identity();

    /**
     * Time left before the request's deadline.
     *
     * @return the remaining time, zero or negative if the deadline has passed, or null if there is no deadline.
     */
    Duration remainingTime();

    /** Whether the caller has gone away or the server has given up on this request. */
    boolean isCancelled();

    ConnectionInfo connection();

    /**
     * Typed attributes scoped to this request, shared by interceptors and the handler: one sets a value under a
     * {@link Context.Key}, another gets it with the same key.
     *
     * <p>A value is set only with its key. To let others read a value that they must not set, keep the key
     * private and publish {@link Context.Key#readOnly()}:
     *
     * <pre>{@code
     * private static final Context.Key<String> TENANT_KEY = Context.key("tenant");
     * public static final Context.ReadKey<String> TENANT = TENANT_KEY.readOnly();
     *
     * context.attributes().put(TENANT_KEY, tenant);                 // the owner
     * String tenant = context.attributes().get(TenantPlugin.TENANT); // anyone
     * }</pre>
     *
     * <p>Copying another context into the attributes throws {@link UnsupportedOperationException}, so that a
     * value cannot be put there without its key. Copying the attributes out is fine. Store immutable values:
     * whoever can read a mutable one can change it.
     */
    Context attributes();

    /**
     * The metrics of this request: one unit of work that the server, the interceptors and the handler all write
     * to. Where it goes is the server's configuration: to the server's metrics sinks when the request ends, or
     * straight to whatever its metrics factory opened.
     *
     * <pre>{@code
     * context.metrics().addCount("ItemsOrdered", items.size());
     * try (var timer = context.metrics().startTimer("InventoryTime")) {
     *     inventory.reserve(items);
     * }
     * }</pre>
     *
     * <p>Never null. If the server has neither a sink nor a factory this is {@link MetricsWriter#disabled()}, on
     * which every call returns at once, so code that records needs no check.
     *
     * <p>The writer is on loan: the server ends the unit of work, after the response has been sent and
     * {@code readAfterExecution} has run, and calling {@code close()} on it does nothing. It may be written from
     * any thread until then; later writes are dropped.
     *
     * <p>A part of the request's work that is done elsewhere, or that ends at another time, takes a child:
     * {@code metrics().newChild()}. What a child writes is the request's, and the request's metrics are reported
     * when the request has ended and every child has been closed, so close each child you make. A child that
     * is left open holds the request's metrics back until the server's grace period is over
     * ({@link ServerBuilder#metricsChildGrace}, five seconds unless set, from when the server closes the
     * request's unit); then they are reported as incomplete.
     *
     * <p>For work that goes on after the response, such as a thread that outlives an event stream, start a unit
     * of work of its own with {@code metrics().newUnitOfWork()}, and close it when the work is done. It is
     * reported on its own, and the request does not wait for it.
     *
     * <p>A writer cannot be read. With metrics sinks, what is underneath is a
     * {@link software.amazon.smithy.java.metrics.MetricsRecord}, which can:
     * {@code metrics().unwrap(MetricsRecord.class)}. With a metrics factory, {@code unwrap} gives the object of
     * the library the factory writes to, for code that wants that object itself. What is done with that object
     * does not pass the server: in particular the server does not know of, and cannot close, a child that is
     * made on it, and the grace period does nothing for one that is left open.
     *
     * <p>The names in {@link ServerMetrics} are written by the server and reserved for it.
     */
    default MetricsWriter metrics() {
        return MetricsWriter.disabled();
    }
}
