/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.time.Duration;
import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.metrics.MetricsRecord;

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

    /** Typed attributes scoped to this request, shared by interceptors and the handler. */
    Context attributes();

    /**
     * The metrics of this request: one record that the server, the interceptors and the handler all write to, and
     * that goes to the server's metrics sinks when the request ends.
     *
     * <pre>{@code
     * context.metrics().addCount("ItemsOrdered", items.size());
     * try (var timer = context.metrics().startTimer("InventoryTime")) {
     *     inventory.reserve(items);
     * }
     * }</pre>
     *
     * <p>Never null. If the server has no metrics sink this is {@link MetricsRecord#disabled()}, on which every
     * call returns at once, so code that records needs no check.
     *
     * <p>The record is on loan: the server closes it, after the response has been sent and
     * {@code readAfterExecution} has run, and calling {@code close()} on it does nothing. It may be written from
     * any thread until then; later writes are dropped. For work that goes on after the response, such as a thread
     * that outlives an event stream, take a record of its own with {@code metrics().newChild()} while the request
     * is running, and close it when the work is done. Nothing can keep the request's own record open longer: not
     * holding a reference to it, and not wrapping it in another metrics API.
     *
     * <p>The names in {@link ServerMetrics} are written by the server and reserved for it.
     */
    default MetricsRecord metrics() {
        return MetricsRecord.disabled();
    }
}
