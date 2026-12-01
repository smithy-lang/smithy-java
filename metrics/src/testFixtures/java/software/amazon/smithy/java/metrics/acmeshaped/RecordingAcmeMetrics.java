/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.acmeshaped;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A {@link AcmeMetrics} that behaves as Acme's {@code DefaultMetrics} does over a reporter. Every contributor
 * made with {@link #newMetrics} is an object of its own that writes to the same record; the record is reported,
 * as a list of lines, when the last contributor has closed; {@code close} does something once; and <em>any other
 * use of a contributor after it has been closed throws {@code IllegalStateException}</em>. After
 * {@link #discard()} a contributor ignores what is done to it, and its record is not reported.
 *
 * <p>It is safe to use from several threads, as the standard Acme reporters are.
 */
public final class RecordingAcmeMetrics extends AcmeMetrics {

    /** A {@link AcmeMetricsFactory} of these, which keeps what was reported. */
    public static final class Factory implements AcmeMetricsFactory {
        /** The records reported so far, in the order they were completed. */
        public final List<List<String>> reported = new CopyOnWriteArrayList<>();
        /** Every record started, reported or not, in the order they were started. */
        public final List<RecordingAcmeMetrics> started = new CopyOnWriteArrayList<>();
        /** How many contributors were closed, discards not counted. */
        public final AtomicInteger closes = new AtomicInteger();
        /** How many times a contributor was used after it had been closed, and so threw. */
        public final AtomicInteger usedAfterClose = new AtomicInteger();

        @Override
        public RecordingAcmeMetrics newMetrics() {
            var metrics = new RecordingAcmeMetrics(this, new Report(), AcmeGroup.DEFAULT_GROUP);
            started.add(metrics);
            return metrics;
        }
    }

    /** One record, shared by its contributors. */
    private static final class Report {
        final List<String> lines = new ArrayList<>();
        int open;
        boolean discarded;
    }

    private final Factory factory;
    private final Report report;
    private final AcmeGroup group;
    /** 0: open, 1: closed, 2: discarded. Guarded by the report. */
    private int state;

    private RecordingAcmeMetrics(Factory factory, Report report, AcmeGroup group) {
        this.factory = factory;
        this.report = report;
        this.group = group;
        synchronized (report) {
            report.open++;
        }
    }

    /** What has been written to this contributor's record so far, by every contributor. */
    public List<String> lines() {
        synchronized (report) {
            return List.copyOf(report.lines);
        }
    }

    public boolean isClosed() {
        synchronized (report) {
            return state != 0;
        }
    }

    /** As {@code DefaultMetrics.isNotOpen()}: throws once closed, and is true once closed or discarded. */
    private boolean isNotOpen(String what) {
        if (state == 1) {
            factory.usedAfterClose.incrementAndGet();
            throw new IllegalStateException("Metrics instances may not be used once closed: " + what);
        }
        return state != 0;
    }

    private void line(String line) {
        synchronized (report) {
            if (isNotOpen(line)) {
                return;
            }
            report.lines.add(group.equals(AcmeGroup.DEFAULT_GROUP) ? line : "[" + group.name() + "] " + line);
        }
    }

    @Override
    public AcmeMetricsFactory getMetricsFactory() {
        return factory;
    }

    @Override
    public AcmeMetrics newMetrics(AcmeGroup group) {
        synchronized (report) {
            if (isNotOpen("newMetrics")) {
                return this;
            }
            return new RecordingAcmeMetrics(factory, report, group);
        }
    }

    @Override
    public boolean discard() {
        synchronized (report) {
            if (state != 0) {
                return false;
            }
            state = 2;
            report.discarded = true;
            report.open--;
            return true;
        }
    }

    @Override
    public void close() {
        synchronized (report) {
            if (state != 0) {
                return;
            }
            state = 1;
            factory.closes.incrementAndGet();
            if (--report.open == 0 && !report.discarded) {
                factory.reported.add(List.copyOf(report.lines));
            }
        }
    }

    @Override
    public void addProperty(String name, CharSequence value) {
        line("property " + name + "=" + value);
    }

    @Override
    public void addDate(String name, double value) {
        line("date " + name + "=" + (long) value);
    }

    @Override
    public void addCount(String name, double value, AcmeUnit unit, int repeat) {
        line("count " + name + "=" + value + " " + unit + " x" + repeat);
    }

    @Override
    public void addLevel(String name, double value, AcmeUnit unit, int repeat) {
        line("level " + name + "=" + value + " " + unit + " x" + repeat);
    }

    @Override
    public void addTime(String name, double value, AcmeUnit unit, int repeat) {
        line("time " + name + "=" + value + " " + unit + " x" + repeat);
    }

    @Override
    public void addMetric(String name, double value, int repeat, AcmeUnit unit, AcmeDimension... dimensions) {
        line("metric " + name + "=" + value + " " + unit + " x" + repeat + " " + Arrays.toString(dimensions));
    }

    @Override
    public void addRatio(String name, double ratio, int count, AcmeDimension... dimensions) {
        line("ratio " + name + "=" + ratio + " of " + count + " " + Arrays.toString(dimensions));
    }
}
