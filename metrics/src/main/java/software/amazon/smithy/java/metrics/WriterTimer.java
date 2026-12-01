/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

/**
 * The timer of any {@link MetricsWriter} other than a {@link MetricsRecord}, which has its own: it calls back
 * through the interface.
 */
final class WriterTimer implements MetricsTimer {

    static final WriterTimer NONE = new WriterTimer(null, null, 0);

    private final MetricsWriter writer;
    /** The name or the {@link TimeKey} to add the time to. */
    private final Object id;
    private final long startNanos;
    private boolean stopped;

    WriterTimer(MetricsWriter writer, Object id, long startNanos) {
        this.writer = writer;
        this.id = id;
        this.startNanos = startNanos;
    }

    @Override
    public void close() {
        if (writer != null && !stopped) {
            stopped = true;
            long nanos = System.nanoTime() - startNanos;
            if (id instanceof TimeKey key) {
                writer.addTimeNanos(key, nanos);
            } else {
                writer.addTimeNanos((String) id, nanos);
            }
        }
    }
}
