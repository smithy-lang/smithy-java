/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

/**
 * Receives each {@link MetricsRecord} when it is delivered: whole, or as it is when a child was left open. Access logs, metrics and tracing are built on this.
 *
 * <p>A sink sees a unit of work whole, once it is over. To have each entry written to another metrics library
 * as it is made, and that library's own object as the unit of work, see {@link MetricsWriterFactory}.
 *
 * <p>A sink is called once per record, when the record and every child of it have been closed, on the thread
 * that made the last of those closes. If the record's owner has closed it and a child stays open, the record is
 * delivered when its grace period is over ({@link MetricsLayout#childGrace}), with
 * {@link MetricsRecord#isComplete()} false: on a virtual thread of its own; or, if there is no grace period or
 * no deadline can be set, on the thread that closes the record; or, if the virtual thread cannot be started, on
 * the library's timer thread. What a sink throws is thrown from the {@code close()} that called it; on a thread
 * of the library's it goes to that thread's uncaught-exception handler. Either way the record no longer changes,
 * so the sink may keep it or hand it to another thread. No monitor of the record is held.
 *
 * <p>A record started with {@link MetricsRecord#newUnitOfWork()} is delivered on its own, by the same rules;
 * its {@code parent()} may still be open and changing, or long delivered. A sink is shared by every record and
 * must be safe to call from many threads at once.
 */
@FunctionalInterface
public interface MetricsSink {
    void accept(MetricsRecord record);

    /**
     * Told when a child of one of this sink's records, or such a record itself, was garbage collected without
     * having been closed. The default does nothing and returns false, and the library then logs a warning with
     * the JDK's {@link System.Logger}, under {@code software.amazon.smithy.java.metrics}. Override it to report
     * leaks elsewhere.
     *
     * <p>It is called once an hour at most for each place in the code that leaks, on a virtual thread. A record
     * opened by a {@link MetricsLayout} is not watched itself; its children are. A leak is reported by the
     * library if this throws, or if the sink itself has been garbage collected, as one made for a single record
     * may be. If many calls have not returned, or very many different places leak, further leaks are only counted
     * ({@link MetricsLeak#found()}). Records of different sinks that leak from the same place share a report.
     *
     * @return true if the leak has been reported; false to have it logged
     */
    default boolean leaked(MetricsLeak leak) {
        return false;
    }
}
