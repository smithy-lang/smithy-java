/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.util.Objects;

/**
 * Times a piece of work; made by {@link MetricsWriter#startTimer}. Closing it adds the elapsed time to the writer
 * it came from, once. Use it from one thread.
 *
 * <pre>{@code
 * try (var timer = metrics.startTimer(INVENTORY)) {
 *     inventory.reserve(items);
 * }
 * }</pre>
 */
public interface MetricsTimer extends AutoCloseable {

    /** Stops the timer and adds the time since it was started. Only the first call does anything. */
    @Override
    void close();

    /**
     * For an implementation of {@link MetricsWriter}: a timer that, when closed, adds the elapsed time to
     * {@code writer} under {@code name}. Reads the clock.
     */
    static MetricsTimer start(MetricsWriter writer, String name) {
        Objects.requireNonNull(writer, "writer");
        return new WriterTimer(writer, Objects.requireNonNull(name, "name"), System.nanoTime());
    }

    /**
     * For an implementation of {@link MetricsWriter}: a timer that, when closed, adds the elapsed time to the
     * entry of {@code key} in {@code writer}. Reads the clock.
     */
    static MetricsTimer start(MetricsWriter writer, TimeKey key) {
        Objects.requireNonNull(writer, "writer");
        return new WriterTimer(writer, Objects.requireNonNull(key, "key"), System.nanoTime());
    }

    /** The timer that does nothing, for a writer that records nothing or has ended. There is one. */
    static MetricsTimer none() {
        return WriterTimer.NONE;
    }
}
