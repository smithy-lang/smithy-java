/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Shows that a bridge to a Acme-style metrics library is a small adapter in both directions, and where it is not
 * one. {@link AcmeLike} has the shape of such a library's interface, including its rule that
 * {@code newMetrics()} is another contributor to the <em>same</em> record; it is not that library.
 */
class AcmeShapedBridgeTest {

    /** The shape of the foreign interface. */
    interface AcmeLike {
        String DEFAULT_GROUP = "";

        AcmeLike newMetrics(String group);

        /** Another contributor to the same record, in the default group. */
        default AcmeLike newMetrics() {
            return newMetrics(DEFAULT_GROUP);
        }

        void addDate(String name, double epochMillis);

        void addCount(String name, double value, String unit, int repeat);

        void addLevel(String name, double value, String unit, int repeat);

        void addTime(String name, double value, String unit, int repeat);

        void addProperty(String name, CharSequence value);

        void close();
    }

    /** The foreign library's factory: each call is a new, independent record. */
    interface AcmeLikeFactory {
        AcmeLike newMetrics();
    }

    /** A foreign record that writes what it is told as lines, and "emits" them on close. */
    static final class Recording implements AcmeLike {
        final List<String> lines = new ArrayList<>();
        final List<List<String>> emitted;

        Recording(List<List<String>> emitted) {
            this.emitted = emitted;
        }

        @Override
        public AcmeLike newMetrics(String group) {
            return this;
        }

        @Override
        public void addDate(String name, double epochMillis) {
            lines.add("date " + name);
        }

        @Override
        public void addCount(String name, double value, String unit, int repeat) {
            lines.add("count " + name + "=" + value + " " + unit + " x" + repeat);
        }

        @Override
        public void addLevel(String name, double value, String unit, int repeat) {
            lines.add("level " + name + "=" + value + " " + unit + " x" + repeat);
        }

        @Override
        public void addTime(String name, double value, String unit, int repeat) {
            lines.add("time " + name + "=" + value + " " + unit + " x" + repeat);
        }

        @Override
        public void addProperty(String name, CharSequence value) {
            lines.add("property " + name + "=" + value);
        }

        @Override
        public void close() {
            emitted.add(lines);
        }
    }

    // ---- forward: a sink that writes each closed record to the foreign library

    static final class ForwardSink implements MetricsSink {
        private final AcmeLikeFactory factory;

        ForwardSink(AcmeLikeFactory factory) {
            this.factory = factory;
        }

        @Override
        public void accept(MetricsRecord record) {
            AcmeLike acme = factory.newMetrics();
            Instant start = record.startTime();
            acme.addDate("StartTime", start.toEpochMilli());
            acme.addDate("EndTime", start.plus(record.duration()).toEpochMilli());
            record.forEach(new MetricsVisitor() {
                @Override
                public void count(String name, double sum, int samples, MetricUnit unit) {
                    acme.addCount(name, sum, unit(unit), samples);
                }

                @Override
                public void time(String name, long totalNanos, int samples) {
                    acme.addTime(name, totalNanos / 1e6, "ms", samples);
                }

                @Override
                public void level(String name, double sum, int samples, MetricUnit unit) {
                    acme.addLevel(name, sum, unit(unit), samples);
                }

                @Override
                public void property(String name, String value) {
                    acme.addProperty(name, value);
                }
            });
            acme.close();
        }

        private static String unit(MetricUnit unit) {
            return switch (unit) {
                case ONE -> "";
                case PERCENT -> "%";
                case BYTES -> "B";
                case KILOBYTES -> "kB";
                case MEGABYTES -> "MB";
                case GIGABYTES -> "GB";
                case NANOSECONDS -> "ns";
                case MICROSECONDS -> "us";
                case MILLISECONDS -> "ms";
                case SECONDS -> "s";
            };
        }
    }

    // ---- reverse: the foreign interface over a MetricsRecord, for code that takes the foreign type

    static final class ReverseAdapter implements AcmeLike {
        private final MetricsRecord record;
        /** Whether this adapter made the record and so ends it. */
        private final boolean owner;

        ReverseAdapter(MetricsRecord record, boolean owner) {
            this.record = record;
            this.owner = owner;
        }

        @Override
        public AcmeLike newMetrics(String group) {
            if (!DEFAULT_GROUP.equals(group)) {
                // There are no groups here, and a child would change the meaning.
                throw new UnsupportedOperationException("Metric groups are not supported: " + group);
            }
            // Another contributor to the same record. Its close() ends nothing.
            return new ReverseAdapter(record, false);
        }

        @Override
        public void addDate(String name, double epochMillis) {
            if (name.equals("StartTime") || name.equals("EndTime")) {
                return; // The record keeps its own times.
            }
            record.addProperty(name, Instant.ofEpochMilli((long) epochMillis).toString());
        }

        @Override
        public void addCount(String name, double value, String unit, int repeat) {
            record.addCount(name, value, unit(unit), repeat);
        }

        @Override
        public void addLevel(String name, double value, String unit, int repeat) {
            record.addLevel(name, value, unit(unit), repeat);
        }

        @Override
        public void addTime(String name, double value, String unit, int repeat) {
            double nanos = switch (unit) {
                case "ms" -> value * 1e6;
                case "us" -> value * 1e3;
                case "s" -> value * 1e9;
                case "ns" -> value;
                default -> throw new IllegalArgumentException("Not a unit of time: " + unit);
            };
            record.addTimeNanos(name, Math.round(nanos), repeat);
        }

        @Override
        public void addProperty(String name, CharSequence value) {
            record.addProperty(name, value.toString());
        }

        @Override
        public void close() {
            if (owner) {
                record.close();
            }
        }

        private static MetricUnit unit(String unit) {
            return switch (unit) {
                case "" -> MetricUnit.ONE;
                case "%" -> MetricUnit.PERCENT;
                case "B" -> MetricUnit.BYTES;
                case "ms" -> MetricUnit.MILLISECONDS;
                default -> throw new IllegalArgumentException("No such unit here: " + unit);
            };
        }
    }

    @Test
    void aClosedRecordIsWrittenToTheForeignLibraryWithSumsAndSampleCounts() {
        var emitted = new ArrayList<List<String>>();
        var sink = new ForwardSink(() -> new Recording(emitted));

        var record = MetricsRecord.open(sink);
        record.addProperty("Operation", "GetMenu");
        record.addCount("Items", 2);
        record.addCount("Items", 3);
        record.addCount("Payload", 512, MetricUnit.BYTES);
        record.addTime("Time", Duration.ofMillis(3));
        record.addTimeNanos("Dependency", 500_000);
        record.addTimeNanos("Dependency", 1_500_000);
        record.addLevel("QueueDepth", 4);
        record.addLevel("QueueDepth", 6);
        record.close();

        assertThat(emitted).containsExactly(List.of(
                "date StartTime",
                "date EndTime",
                "property Operation=GetMenu",
                "count Items=5.0  x2",
                "count Payload=512.0 B x1",
                "time Time=3.0 ms x1",
                "time Dependency=2.0 ms x2",
                "level QueueDepth=10.0  x2"));
    }

    @Test
    void childrenAreEmittedAsRecordsOfTheirOwnBeforeOrAfterTheRoot() {
        var emitted = new ArrayList<List<String>>();
        var sink = new ForwardSink(() -> new Recording(emitted));

        var root = MetricsRecord.open(sink, this);
        root.addProperty("Name", "root");
        try (var early = root.newChild()) {
            early.addProperty("Name", "early");
        }
        var late = root.newChild();
        late.addProperty("Name", "late");
        root.close(this);
        late.close();

        assertThat(emitted).extracting(lines -> lines.get(2))
                .containsExactly("property Name=early", "property Name=root", "property Name=late");
    }

    @Test
    void codeWrittenAgainstTheForeignInterfaceWritesToARecord() {
        var delivered = new ArrayList<MetricsRecord>();
        // The request's record, on loan from a server.
        var request = MetricsRecord.open(delivered::add, this);
        AcmeLike acme = new ReverseAdapter(request, false);

        acme.addCount("Items", 5, "", 2);
        acme.addTime("Dependency", 1.5, "ms", 3);
        acme.addTime("Tiny", 0.0000004, "ms", 1);
        acme.addLevel("Load", 150, "%", 2);
        acme.addProperty("Tenant", new StringBuilder("acme"));
        acme.addDate("StartTime", 1);
        acme.addDate("Deadline", 0);

        // The default group is another contributor to the same record.
        AcmeLike contributor = acme.newMetrics();
        contributor.addCount("Items", 1, "", 1);
        contributor.close();
        assertThat(request.isOpen()).isTrue();

        // Closing the adapter does not end a record that is on loan.
        acme.close();
        assertThat(request.isOpen()).isTrue();
        assertThat(delivered).isEmpty();

        assertThatThrownBy(() -> acme.newMetrics("other")).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> acme.addCount("Volts", 1, "V", 1)).isInstanceOf(IllegalArgumentException.class);

        request.close(this);
        assertThat(request.metrics()).containsExactly(
                new Metric.Count("Items", 6, 3, MetricUnit.ONE),
                new Metric.Time("Dependency", Duration.ofNanos(1_500_000), 3),
                new Metric.Time("Tiny", Duration.ZERO, 1),
                new Metric.Level("Load", 150, 2, MetricUnit.PERCENT),
                new Metric.Property("Tenant", "acme"),
                new Metric.Property("Deadline", "1970-01-01T00:00:00Z"));
    }

    @Test
    void aRecordFromTheForeignFactoryIsAnIndependentUnitOfWork() {
        var delivered = new ArrayList<MetricsRecord>();
        var request = MetricsRecord.open(delivered::add, this);
        // What a bridge's factory does inside a request: a child, owned by whoever asked for it.
        AcmeLikeFactory factory = () -> new ReverseAdapter(request.newChild(), true);

        AcmeLike unit = factory.newMetrics();
        unit.addProperty("Dependency", "Payments");
        unit.close();

        assertThat(delivered).hasSize(1);
        assertThat(delivered.get(0).parent()).isSameAs(request);
        assertThat(delivered.get(0).property("Dependency")).isEqualTo("Payments");
        assertThat(request.property("Dependency")).isNull();
    }
}
