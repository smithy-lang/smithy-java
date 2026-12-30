/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.metrics.MetricKind;
import software.amazon.smithy.java.metrics.MetricsLeak;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsSink;

/**
 * The server's metrics sinks as one sink that never throws: a sink that fails is logged, and the others still get
 * the record. Every request's record, and every record the application starts from one with
 * {@code newUnitOfWork()}, is delivered through this. The close of a request's last child may be what delivers
 * the request's record, so it matters that this never throws a sink's failure into application code.
 */
final class MetricsSinks implements MetricsSink {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(MetricsSinks.class);

    /** At most one warning in this many nanoseconds says that a record was delivered with a child open. */
    private static final long WARN_EVERY_NANOS = 10_000_000_000L;

    /** Where it is said that a record was delivered with a child open. Replaced in tests. */
    interface Warning {
        /**
         * @param unclosed how many children of the record were open
         * @param others how many more such records there have been since the last warning
         * @param site where one of the children was made, or null if none of them was watched
         */
        void warn(int unclosed, long others, Throwable site);
    }

    static final Warning LOGGING = (unclosed, others, site) -> LOGGER.warn(
            "A request's metrics were delivered with {} child(ren) still open, and so were those of {} other "
                    + "request(s) since the last warning: a child from MetricsRecord.newChild() was not closed "
                    + "within the grace period after the request ended. Use newUnitOfWork() for work that goes on "
                    + "after the request. Run with -Dsmithy.java.metrics.leakSampling=all to see where one "
                    + "of them was made.",
            unclosed,
            others,
            site);
    static volatile Warning warning = LOGGING;

    /** Where it is said that a child or a record was dropped without a close. Replaced in tests. */
    static final Consumer<MetricsLeak> LOGGING_LEAKS = leak -> LOGGER.warn("{}", leak, leak.site());
    static volatile Consumer<MetricsLeak> leakWarning = LOGGING_LEAKS;

    private final MetricsSink[] sinks;
    /** What any of the sinks wants, asked once. */
    private final Set<MetricKind> wantsCalls;
    /** When the last warning about an incomplete record was given, and how many have been passed over since. */
    private final AtomicLong lastWarning = new AtomicLong(System.nanoTime() - WARN_EVERY_NANOS);
    private final AtomicLong unreported = new AtomicLong();

    private MetricsSinks(MetricsSink[] sinks) {
        this.sinks = sinks;
        var wanted = EnumSet.noneOf(MetricKind.class);
        for (var sink : sinks) {
            wanted.addAll(sink.wantsCalls());
        }
        this.wantsCalls = Set.copyOf(wanted);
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

    @Override
    public Set<MetricKind> wantsCalls() {
        return wantsCalls;
    }

    /** Asks every sink, and says it in the server's log if none of them has reported it. */
    @Override
    public boolean leaked(MetricsLeak leak) {
        boolean told = false;
        for (var sink : sinks) {
            try {
                told |= sink.leaked(leak);
            } catch (Throwable t) {
                LOGGER.warn("{} failed", sink.getClass().getName(), t);
            }
        }
        if (!told) {
            leakWarning.accept(leak);
        }
        return true;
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
            warning.warn(record.unclosedChildren(), unreported.getAndSet(0), sites.isEmpty() ? null : sites.get(0));
        } catch (Throwable t) {
            // Saying it must not cost the record its delivery.
        }
    }
}
