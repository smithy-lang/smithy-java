/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

/**
 * Receives each {@link MetricsRecord} when it is closed. Access logs, metrics and tracing are built on this.
 *
 * <p>A sink is called once per record, on the thread that closed the record, after the record was closed. The
 * record no longer changes, so the sink may keep it or hand it to another thread. Its {@code parent()} may still be
 * open and changing. A child is delivered whenever its creator closes it, which may be before, during or after its
 * parent's delivery and on another thread. A sink is shared by every record
 * and must be safe to call from many threads at once.
 */
@FunctionalInterface
public interface MetricsSink {
    void accept(MetricsRecord record);
}
