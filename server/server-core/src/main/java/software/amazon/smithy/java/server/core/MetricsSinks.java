/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.util.List;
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

    private final MetricsSink[] sinks;

    private MetricsSinks(MetricsSink[] sinks) {
        this.sinks = sinks;
    }

    /** The sink for a server's configuration, or null if it has none. */
    static MetricsSink of(List<MetricsSink> sinks) {
        return sinks.isEmpty() ? null : new MetricsSinks(sinks.toArray(MetricsSink[]::new));
    }

    @Override
    public void accept(MetricsRecord record) {
        for (var sink : sinks) {
            try {
                sink.accept(record);
            } catch (Throwable t) {
                LOGGER.warn("{} failed", sink.getClass().getName(), t);
            }
        }
    }
}
