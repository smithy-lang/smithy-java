/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

/**
 * Receives each {@link MetricsRecord} when it is closed. Access logs, metrics and tracing are built on this.
 *
 * <p>A sink sees a unit of work whole, once it is over. To have each entry written to another metrics library
 * as it is made, and that library's own object as the unit of work, see {@link MetricsWriterFactory}.
 *
 * <p>A sink is called once per record, when the record and every child of it have been closed, on the thread
 * that made the last of those closes. If the record's owner has closed it and a child stays open, the record is
 * delivered when its grace period runs out ({@link MetricsLayout#childGrace}), on a thread of its own, and its
 * {@link MetricsRecord#isComplete()} is false. Either way the record no longer changes, so the sink may keep it
 * or hand it to another thread. No monitor of the record is held.
 *
 * <p>A record started with {@link MetricsRecord#newUnitOfWork()} is delivered on its own, whenever it is closed;
 * its {@code parent()} may still be open and changing, or long delivered. A sink is shared by every record and
 * must be safe to call from many threads at once.
 */
@FunctionalInterface
public interface MetricsSink {
    void accept(MetricsRecord record);
}
