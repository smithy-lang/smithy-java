/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsSink;

/**
 * The server's metrics sinks as one sink that never throws: a sink that fails is logged, and the others still get
 * the record. Every record of a request, and every child the application makes from it, is delivered through this,
 * so closing a child never throws a sink's failure into application code.
 */
final class MetricsSinks implements MetricsSink {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(MetricsSinks.class);

    /** At most one warning in this many nanoseconds says that a record was delivered with a child open. */
    private static final long WARN_EVERY_NANOS = 10_000_000_000L;

    private final MetricsSink[] sinks;
    /** When the last warning about an incomplete record was given, and how many have been passed over since. */
    private final AtomicLong lastWarning = new AtomicLong(System.nanoTime() - WARN_EVERY_NANOS);
    private final AtomicLong unreported = new AtomicLong();

    private MetricsSinks(MetricsSink[] sinks) {
        this.sinks = sinks;
    }

    /** The sink for a server's configuration, or null if it has none. */
    static MetricsSink of(List<MetricsSink> sinks) {
        return sinks.isEmpty() ? null : new MetricsSinks(sinks.toArray(MetricsSink[]::new));
    }

    @Override
    public void accept(MetricsRecord record) {
        if (!record.isComplete()) {
            incomplete(record);
        }
        for (var sink : sinks) {
            try {
                sink.accept(record);
            } catch (Throwable t) {
                LOGGER.warn("{} failed", sink.getClass().getName(), t);
            }
        }
    }

    /**
     * Says that the application left a child of a record open. Rare unless something is wrong, and then it is
     * every request, so one warning stands for all of those since the last.
     */
    private void incomplete(MetricsRecord record) {
        try {
            long now = System.nanoTime();
            long last = lastWarning.get();
            if (now - last < WARN_EVERY_NANOS || !lastWarning.compareAndSet(last, now)) {
                unreported.incrementAndGet();
                return;
            }
            var sites = record.unclosedChildSites();
            LOGGER.warn(
                    "A request's metrics were delivered with {} child writer(s) still open, {} other record(s) "
                            + "since the last warning: a writer from MetricsWriter.newChild() was not closed within "
                            + "the grace period after the request ended. Use newUnitOfWork() for work that goes on "
                            + "after the request. Run with -Dsmithy.java.metrics.traceChildren=true to see where "
                            + "the child was made.",
                    record.unclosedChildren(),
                    unreported.getAndSet(0),
                    sites.isEmpty() ? null : sites.get(0));
        } catch (Throwable t) {
            // Saying it must not cost the record its delivery.
        }
    }
}
