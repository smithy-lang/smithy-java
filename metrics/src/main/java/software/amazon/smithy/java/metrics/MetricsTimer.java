/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

/**
 * Times a piece of work; made by {@link MetricsRecord#startTimer}. Closing it adds the elapsed time to the record it
 * came from, once. Use it from one thread.
 *
 * <pre>{@code
 * try (var timer = metrics.startTimer(INVENTORY)) {
 *     inventory.reserve(items);
 * }
 * }</pre>
 */
public final class MetricsTimer implements AutoCloseable {

    /** The timer of a record that records nothing or has ended. */
    static final MetricsTimer NONE = new MetricsTimer(null, null, 0);

    private final MetricsRecord record;
    /** The name or the {@link TimeKey} to add the time to. */
    private final Object id;
    private final long startNanos;
    private boolean stopped;

    MetricsTimer(MetricsRecord record, Object id, long startNanos) {
        this.record = record;
        this.id = id;
        this.startNanos = startNanos;
    }

    /** Stops the timer and adds the time since it was started. Only the first call does anything. */
    @Override
    public void close() {
        if (record != null && !stopped) {
            stopped = true;
            long nanos = System.nanoTime() - startNanos;
            if (id instanceof TimeKey key) {
                record.addTimeNanos(key, nanos);
            } else {
                record.addTimeNanos((String) id, nanos);
            }
        }
    }
}
