/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.acmeshaped;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.metrics.LevelKey;
import software.amazon.smithy.java.metrics.Metric;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsGroup;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsVisitor;
import software.amazon.smithy.java.metrics.MetricsWriter;
import software.amazon.smithy.java.metrics.PropertyKey;
import software.amazon.smithy.java.metrics.TimeKey;

/**
 * A bridge between {@link MetricsWriter} and a Acme-style metrics library is thin in both directions; these tests
 * say exactly how thin, and where it is not a bridge at all. They run against a copy of the shape of Acme's
 * types ({@link AcmeShapeTest} holds the copy to the original), with {@link RecordingAcmeMetrics} behaving as
 * Acme's {@code DefaultMetrics}.
 *
 * <p>The forward bridge is exercised here as a plain object, called from one thread and never after its close,
 * which is how a server calls it. What a server adds around it (any thread, late writes, the loan) is tested
 * with the server.
 */
class AcmeShapedBridgeTest {

    private static final CountKey ITEMS = CountKey.of("BridgeItems");
    private static final CountKey PAYLOAD = CountKey.of("BridgePayload", MetricUnit.BYTES);
    private static final TimeKey DEPENDENCY = TimeKey.of("BridgeDependency");
    private static final LevelKey LOAD = LevelKey.of("BridgeLoad", MetricUnit.PERCENT);
    private static final PropertyKey OPERATION = PropertyKey.of("BridgeOperation");

    // ---- the Acme-shaped object itself

    @Test
    void contributorsShareARecordThatIsReportedWhenTheLastHasClosed() {
        var factory = new RecordingAcmeMetrics.Factory();
        AcmeMetrics root = factory.newMetrics();
        AcmeMetrics contributor = root.newMetrics();
        AcmeMetrics grouped = root.newMetrics(new AcmeGroup("ServiceMetrics"));
        assertThat(contributor).isNotSameAs(root);

        root.addProperty("Operation", "GetMenu");
        contributor.addCount("Items", 2, AcmeUnit.ONE, 1);
        grouped.addCount("Items", 1, AcmeUnit.ONE);

        root.close();
        assertThat(factory.reported).isEmpty();
        contributor.addCount("Items", 3, AcmeUnit.ONE, 1);
        contributor.close();
        assertThat(factory.reported).isEmpty();
        grouped.close();

        assertThat(factory.reported).containsExactly(List.of(
                "property Operation=GetMenu",
                "count Items=2.0  x1",
                "[ServiceMetrics] count Items=1.0  x1",
                "count Items=3.0  x1"));
        assertThat(factory.closes).hasValue(3);
    }

    @Test
    void aClosedContributorRefusesAdditionsAndChildrenButNotACloseOrItsFactory() {
        var factory = new RecordingAcmeMetrics.Factory();
        AcmeMetrics metrics = factory.newMetrics();
        metrics.close();

        assertThatThrownBy(() -> metrics.addProperty("A", "b")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> metrics.addDate("A", 1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> metrics.addCount("A", 1, AcmeUnit.ONE, 1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> metrics.addCount("A", true)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> metrics.addLevel("A", 1, AcmeUnit.ONE, 1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> metrics.addTime("A", 1, AcmeUnit.SECOND, 1))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> metrics.addMetric("A", 1, AcmeUnit.ONE)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> metrics.addRatio("A", 0.5, 2)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(metrics::newMetrics).isInstanceOf(IllegalStateException.class);
        assertThat(factory.usedAfterClose).hasValue(9);

        metrics.close();
        assertThat(factory.closes).hasValue(1);
        assertThat(metrics.discard()).isFalse();
        assertThat(metrics.getMetricsFactory()).isSameAs(factory);
        assertThat(factory.reported).containsExactly(List.of());
    }

    @Test
    void aDiscardedContributorIgnoresWhatIsDoneToItAndItsRecordIsNotReported() {
        var factory = new RecordingAcmeMetrics.Factory();
        AcmeMetrics metrics = factory.newMetrics();
        metrics.addProperty("A", "b");

        assertThat(metrics.discard()).isTrue();
        metrics.addProperty("C", "d");
        assertThat(metrics.newMetrics()).isSameAs(metrics);
        metrics.close();

        assertThat(factory.reported).isEmpty();
        assertThat(factory.usedAfterClose).hasValue(0);
    }

    @Test
    void theFactoryStartsUnrelatedRecords() {
        var factory = new RecordingAcmeMetrics.Factory();
        AcmeMetrics first = factory.newMetrics();
        AcmeMetrics second = factory.newMetrics();
        first.addProperty("Name", "first");
        second.addProperty("Name", "second");
        second.close();
        first.close();

        assertThat(factory.reported).containsExactly(
                List.of("property Name=second"),
                List.of("property Name=first"));
    }

    // ---- forward: a MetricsWriter that writes straight through

    @Test
    void whatIsWrittenReachesTheAcmeObjectAtOnceWithUnitsAndSampleCounts() {
        var factory = new RecordingAcmeMetrics.Factory();
        MetricsWriter writer = AcmeWriter.factory(factory).open();
        RecordingAcmeMetrics acme = factory.started.get(0);

        writer.addProperty("Operation", "GetMenu");
        writer.addProperty(OPERATION, new StringBuilder("ByKey"));
        writer.addProperty("Attempt", 2);
        writer.addProperty("Absent", null);
        writer.addCount("Items", 2);
        writer.addCount(ITEMS, 3);
        writer.addCount(PAYLOAD, 1024, 2);
        writer.addCount("Elapsed", 4, MetricUnit.SECONDS, 3);
        writer.addTime("Time", Duration.ofMillis(3));
        writer.addTimeNanos(DEPENDENCY, 1_500_000);
        writer.addTimeNanos("Dependency", 3_000_000, 2);
        writer.addLevel("QueueDepth", 4);
        writer.addLevel(LOAD, 150, 2);

        // Nothing is kept on the way: it is all there before the unit of work has ended.
        assertThat(acme.lines()).containsExactly(
                "property Operation=GetMenu",
                "property BridgeOperation=ByKey",
                "property Attempt=2",
                "count Items=2.0  x1",
                "count BridgeItems=3.0  x1",
                "count BridgePayload=1024.0 B x2",
                "count Elapsed=4.0 s x3",
                "time Time=3.0 ms x1",
                "time BridgeDependency=1.5 ms x1",
                "time Dependency=3.0 ms x2",
                "level QueueDepth=4.0  x1",
                "level BridgeLoad=75.0 % x2");
        assertThat(factory.reported).isEmpty();

        writer.close();
        assertThat(factory.reported).containsExactly(acme.lines());
        assertThat(factory.usedAfterClose).hasValue(0);
    }

    @Test
    void everyUnitHasAAcmeUnit() {
        var factory = new RecordingAcmeMetrics.Factory();
        MetricsWriter writer = AcmeWriter.factory(factory).open();
        for (MetricUnit unit : MetricUnit.values()) {
            writer.addCount(unit.name(), 1, unit);
        }
        assertThat(factory.started.get(0).lines()).containsExactly(
                "count ONE=1.0  x1",
                "count PERCENT=1.0 % x1",
                "count BYTES=1.0 B x1",
                "count KILOBYTES=1.0 kB x1",
                "count MEGABYTES=1.0 MB x1",
                "count GIGABYTES=1.0 GB x1",
                "count NANOSECONDS=1.0 ns x1",
                "count MICROSECONDS=1.0 us x1",
                "count MILLISECONDS=1.0 ms x1",
                "count SECONDS=1.0 s x1");
    }

    @Test
    void aTimerWritesATime() {
        var factory = new RecordingAcmeMetrics.Factory();
        MetricsWriter writer = AcmeWriter.factory(factory).open();
        try (var timer = writer.startTimer(DEPENDENCY)) {
            assertThat(timer).isNotNull();
        }
        assertThat(factory.started.get(0).lines()).singleElement()
                .asString()
                .startsWith("time BridgeDependency=")
                .endsWith(" ms x1");
    }

    @Test
    void aChildIsAnotherContributorToTheSameAcmeRecord() {
        var factory = new RecordingAcmeMetrics.Factory();
        MetricsWriter request = AcmeWriter.factory(factory).open();
        request.addProperty("Name", "request");

        // One that ends before the request and one that outlives it.
        try (MetricsWriter early = request.newChild()) {
            early.addCount("Calls", 1);
        }
        MetricsWriter late = request.newChild();
        request.addCount("Calls", 1);
        request.close();

        // The request has ended; its Acme record waits for the child, which shares its names.
        assertThat(factory.reported).isEmpty();
        late.addCount("Calls", 1);
        late.close();

        assertThat(factory.started).hasSize(1);
        assertThat(factory.reported).containsExactly(List.of(
                "property Name=request",
                "count Calls=1.0  x1",
                "count Calls=1.0  x1",
                "count Calls=1.0  x1"));
        assertThat(factory.closes).hasValue(3);
    }

    @Test
    void aUnitOfWorkOfItsOwnIsAnAcmeRecordOfItsOwn() {
        var factory = new RecordingAcmeMetrics.Factory();
        MetricsWriter request = AcmeWriter.factory(factory).open();
        request.addProperty("Name", "request");

        MetricsWriter child = request.newUnitOfWork();
        child.addProperty("Name", "child");
        try (MetricsWriter grandchild = child.newUnitOfWork()) {
            grandchild.addProperty("Name", "grandchild");
        }
        request.close();
        child.close();

        assertThat(factory.reported).containsExactly(
                List.of("property Name=grandchild"),
                List.of("property Name=request"),
                List.of("property Name=child"));
    }

    @Test
    void unwrapGivesTheAcmeObjectItselfForWhatHasNoCounterpart() {
        var factory = new RecordingAcmeMetrics.Factory();
        MetricsWriter writer = AcmeWriter.factory(factory).open();

        AcmeMetrics acme = writer.unwrap(AcmeMetrics.class);
        assertThat(acme).isSameAs(factory.started.get(0));
        assertThat(writer.unwrap(RecordingAcmeMetrics.class)).isSameAs(acme);
        assertThat(writer.unwrap(MetricsRecord.class)).isNull();

        // Dates, ratios, dimensions, groups and the factory: on the Acme object, as a library would.
        acme.addDate("StartTime", 1000);
        acme.addRatio("CacheHit", 0.95, 400, new AcmeDimension("Store", "Hardline"));
        acme.addMetric("TaxCalcTime", 57, 3, AcmeUnit.MILLISECOND, new AcmeDimension("Store", "Hardline"));
        try (AcmeMetrics grouped = acme.newMetrics(new AcmeGroup("ServiceMetrics"))) {
            grouped.addCount("Calls", 1, AcmeUnit.ONE);
        }
        assertThat(acme.getMetricsFactory()).isSameAs(factory);
        writer.close();

        assertThat(factory.reported).containsExactly(List.of(
                "date StartTime=1000",
                "ratio CacheHit=0.95 of 400 [AcmeDimension[name=Store, value=Hardline]]",
                "metric TaxCalcTime=57.0 ms x3 [AcmeDimension[name=Store, value=Hardline]]",
                "[ServiceMetrics] count Calls=1.0  x1"));
    }

    @Test
    void aDiscardedAcmeObjectIsNotReported() {
        var factory = new RecordingAcmeMetrics.Factory();
        MetricsWriter writer = AcmeWriter.factory(factory).open();
        writer.addCount("Items", 1);
        assertThat(writer.unwrap(AcmeMetrics.class).discard()).isTrue();
        writer.addCount("Items", 1);
        writer.close();
        assertThat(factory.reported).isEmpty();
    }

    // ---- reverse: Acme's abstract class over a MetricsWriter

    @Test
    void codeWrittenAgainstTheAcmeTypeWritesToARequestsRecord() {
        var delivered = new ArrayList<MetricsRecord>();
        // The request's record, on loan from a server.
        var request = MetricsRecord.open(delivered::add, this);
        AcmeMetrics acme = new WriterBackedAcmeMetrics(request);

        acme.addCount("Items", 5, AcmeUnit.ONE, 2);
        acme.addCount("Retried", true);
        acme.addCount("Payload", 512, AcmeUnit.BYTE);
        acme.addTime("Dependency", 1.5, AcmeUnit.MILLISECOND, 3);
        acme.addTime("Tiny", 0.0000004, AcmeUnit.MILLISECOND);
        acme.addTime("Long", 2, AcmeUnit.MINUTE);
        acme.addLevel("Load", 150, AcmeUnit.PERCENT, 2);
        acme.addLevel("Depth", 4, AcmeUnit.ONE);
        acme.addProperty("Tenant", new StringBuilder("acme"));
        acme.addProperty("Absent", null);
        acme.addDate("StartTime", 1);
        acme.addDate("EndTime", 2);
        acme.addDate("Deadline", 0.6);

        assertThat(request.metrics()).containsExactly(
                new Metric.Count("Items", 5, 2, MetricUnit.ONE),
                new Metric.Count("Retried", 1, 1, MetricUnit.ONE),
                new Metric.Count("Payload", 512, 1, MetricUnit.BYTES),
                new Metric.Time("Dependency", Duration.ofNanos(1_500_000), 3),
                new Metric.Time("Tiny", Duration.ZERO, 1),
                new Metric.Time("Long", Duration.ofMinutes(2), 1),
                new Metric.Level("Load", 300, 2, MetricUnit.PERCENT),
                new Metric.Level("Depth", 4, 1, MetricUnit.ONE),
                new Metric.Property("Tenant", "acme"),
                new Metric.Property("Deadline", "1970-01-01T00:00:00.001Z"));
        assertThat(acme.discard()).isFalse();
    }

    @Test
    void everyUnitThatHasACounterpartIsMapped() {
        var request = MetricsRecord.open(record -> {});
        AcmeMetrics acme = new WriterBackedAcmeMetrics(request);
        AcmeUnit[] units = {AcmeUnit.ONE,
                AcmeUnit.PERCENT,
                AcmeUnit.BYTE,
                AcmeUnit.KILOBYTE,
                AcmeUnit.MEGABYTE,
                AcmeUnit.GIGABYTE,
                AcmeUnit.NANOSECOND,
                AcmeUnit.MICROSECOND,
                AcmeUnit.MILLISECOND,
                AcmeUnit.SECOND};
        for (int i = 0; i < units.length; i++) {
            acme.addCount("Unit" + i, 1, units[i]);
        }
        assertThat(request.metrics()).extracting(metric -> ((Metric.Count) metric).unit())
                .containsExactly(MetricUnit.values());
    }

    @Test
    void whatHasNoCounterpartIsRefused() {
        var request = MetricsRecord.open(record -> {});
        AcmeMetrics acme = new WriterBackedAcmeMetrics(request);

        assertThatThrownBy(() -> acme.addCount("Volts", 1, AcmeUnit.VOLT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> acme.addCount("Minutes", 1, AcmeUnit.MINUTE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> acme.addLevel("Volts", 1, AcmeUnit.VOLT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> acme.addTime("Bytes", 1, AcmeUnit.BYTE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> acme.addTime("Forever", Double.POSITIVE_INFINITY, AcmeUnit.SECOND))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> acme.addTime("Nothing", Double.NaN, AcmeUnit.SECOND))
                .isInstanceOf(IllegalArgumentException.class);
        // Beyond a long of nanoseconds: refused, where rounding would have recorded Long.MAX_VALUE.
        assertThatThrownBy(() -> acme.addTime("Ages", 1e10, AcmeUnit.SECOND))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> acme.addDate("Never", Double.NaN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> acme.addDate("FarAway", 1e18)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> acme.addMetric("TaxCalcTime", 57, 3, AcmeUnit.MILLISECOND))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> acme.addMetric("TaxCalcTime", 57, AcmeUnit.MILLISECOND))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> acme.addRatio("CacheHit", 0.95, 400))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(acme::getMetricsFactory).isInstanceOf(UnsupportedOperationException.class);

        assertThat(request.metrics()).isEmpty();
    }

    @Test
    void anAdapterOverARequestsWriterEndsItselfAndNotTheRequest() {
        var delivered = new ArrayList<MetricsRecord>();
        var request = MetricsRecord.open(delivered::add, this);
        AcmeMetrics acme = new WriterBackedAcmeMetrics(request);
        // In Acme this is another contributor to the same record.
        AcmeMetrics contributor = acme.newMetrics();
        AcmeMetrics byGroup = acme.newMetrics(AcmeGroup.DEFAULT_GROUP);

        contributor.addCount("Items", 1, AcmeUnit.ONE);
        byGroup.addCount("Items", 1, AcmeUnit.ONE);
        contributor.close();
        byGroup.close();
        acme.addCount("Items", 1, AcmeUnit.ONE);
        acme.close();
        acme.close();

        // Nothing was ended but the adapters themselves, each of which is now closed as a Acme object is.
        assertThat(request.isOpen()).isTrue();
        assertThat(delivered).isEmpty();
        assertThat(request.count("Items")).isEqualTo(3);
        assertThatThrownBy(() -> acme.addCount("Items", 1, AcmeUnit.ONE)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> contributor.addProperty("A", "b")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(acme::newMetrics).isInstanceOf(IllegalStateException.class);
        assertThat(acme.discard()).isFalse();
        assertThat(request.count("Items")).isEqualTo(3);
    }

    @Test
    void aContributorThatOutlivesTheRequestHoldsItsRecordAsItHoldsAnAcmeRecord() {
        var delivered = new ArrayList<MetricsRecord>();
        var request = MetricsRecord.open(delivered::add, this);
        AcmeMetrics acme = new WriterBackedAcmeMetrics(request);
        AcmeMetrics contributor = acme.newMetrics();
        AcmeMetrics grouped = contributor.newMetrics(new AcmeGroup("ServiceMetrics", Map.of("Operation", "Charge")));

        request.close(this);
        // The request's end is the server's. The contributors are children of the record, which waits for them.
        assertThat(delivered).isEmpty();
        contributor.addCount("Late", 1, AcmeUnit.ONE);
        grouped.addLevel("Depth", 10, AcmeUnit.ONE, 3);
        // The adapter itself writes to the request's own writer, which has ended.
        acme.addCount("Late", 100, AcmeUnit.ONE);
        contributor.close();
        assertThat(delivered).isEmpty();
        grouped.close();

        assertThat(delivered).containsExactly(request);
        assertThat(request.metrics()).containsExactly(new Metric.Count("Late", 1, 1, MetricUnit.ONE));
        var group = MetricsGroup.of("ServiceMetrics", Map.of("Operation", "Charge"));
        assertThat(request.groups()).containsExactly(group);
        assertThat(request.metrics(group)).containsExactly(new Metric.Level("Depth", 30, 3, MetricUnit.ONE));
    }

    // ---- the two directions agree

    /** What a handler does with the metrics it is given, written once and run against both kinds of unit of work. */
    private static void handle(MetricsWriter metrics) {
        var service = MetricsGroup.of("ServiceMetrics", Map.of("ServiceName", "Payments"));
        metrics.addCount("Items", 2);
        metrics.addProperty("Tier", "owner");
        try (MetricsWriter call = metrics.newChild()) {
            call.addCount("Items", 3);
            call.addCount("Bytes", 100, MetricUnit.BYTES, 4);
            call.addTimeNanos("Call", 2_000_000);
            call.addLevel("Depth", 30, MetricUnit.ONE, 3);
            call.addProperty("Tier", "child");
            try (MetricsWriter nested = call.newChild(service)) {
                nested.addCount("Calls", 1);
                nested.addLevel("Depth", 8, MetricUnit.ONE, 2);
            }
        }
        MetricsWriter late = metrics.newChild(service);
        try (MetricsWriter again = metrics.newChild(service)) {
            again.addCount("Calls", 1);
            again.addTimeNanos("Latency", 6_000_000, 3);
            again.addProperty("Operation", "Charge");
        }
        metrics.addTimeNanos("Call", 1_000_000);
        metrics.addLevel("Depth", 5);
        // Closed after the owner, by the caller.
        late.addCount("Calls", 1);
        late.addLevel("Depth", 1);
        HELD.set(late);
    }

    private static final ThreadLocal<MetricsWriter> HELD = new ThreadLocal<>();
    private static final AcmeGroup SERVICE = new AcmeGroup("ServiceMetrics", Map.of("ServiceName", "Payments"));

    /** A record, as a sink sees it, in the terms of {@link RecordingAcmeMetrics.Total}. */
    private static Map<RecordingAcmeMetrics.Key, RecordingAcmeMetrics.Total> totals(MetricsRecord record) {
        var totals = new HashMap<RecordingAcmeMetrics.Key, RecordingAcmeMetrics.Total>();
        var groups = new ArrayList<MetricsGroup>();
        groups.add(MetricsGroup.DEFAULT);
        groups.addAll(record.groups());
        for (MetricsGroup group : groups) {
            AcmeGroup acme = AcmeGroup.of(group);
            record.forEach(group, new MetricsVisitor() {
                @Override
                public void count(String name, double sum, int samples, MetricUnit unit) {
                    totals.put(new RecordingAcmeMetrics.Key(acme, "count", name),
                            new RecordingAcmeMetrics.Total(sum, samples, null));
                }

                @Override
                public void time(String name, long totalNanos, int samples) {
                    totals.put(new RecordingAcmeMetrics.Key(acme, "time", name),
                            new RecordingAcmeMetrics.Total(totalNanos / 1e6, samples, null));
                }

                @Override
                public void level(String name, double sum, int samples, MetricUnit unit) {
                    totals.put(new RecordingAcmeMetrics.Key(acme, "level", name),
                            new RecordingAcmeMetrics.Total(sum, samples, null));
                }

                @Override
                public void property(String name, String value) {
                    totals.put(new RecordingAcmeMetrics.Key(acme, "property", name),
                            new RecordingAcmeMetrics.Total(0, 0, value));
                }
            });
        }
        return totals;
    }

    @Test
    void theSameCodeReportsTheSameThroughARecordAndThroughAnAcmeRecord() {
        var delivered = new ArrayList<MetricsRecord>();
        var record = MetricsRecord.open(delivered::add);
        handle(record);
        record.close();
        assertThat(delivered).isEmpty();
        HELD.get().close();
        assertThat(delivered).containsExactly(record);

        var factory = new RecordingAcmeMetrics.Factory();
        MetricsWriter acme = AcmeWriter.factory(factory).open();
        handle(acme);
        acme.close();
        assertThat(factory.reported).isEmpty();
        HELD.get().close();
        assertThat(factory.reported).hasSize(1);

        Map<RecordingAcmeMetrics.Key, RecordingAcmeMetrics.Total> ours = totals(record);
        Map<RecordingAcmeMetrics.Key, RecordingAcmeMetrics.Total> theirs = factory.totals.get(0);
        assertThat(ours.keySet()).isEqualTo(theirs.keySet());
        assertThat(ours).hasSize(9);
        for (var entry : ours.entrySet()) {
            RecordingAcmeMetrics.Total a = entry.getValue();
            RecordingAcmeMetrics.Total b = theirs.get(entry.getKey());
            assertThat(a.samples()).as(entry.getKey().toString()).isEqualTo(b.samples());
            assertThat(a.text()).as(entry.getKey().toString()).isEqualTo(b.text());
            // A level goes through a division and a multiplication on its way to Acme and back.
            assertThat(a.sum()).as(entry.getKey().toString()).isCloseTo(b.sum(), within(Math.abs(b.sum()) * 1e-12));
        }
        // What it adds up to, spelled out for the entries that more than one writer wrote to.
        assertThat(ours.get(new RecordingAcmeMetrics.Key("count", "Items")))
                .isEqualTo(new RecordingAcmeMetrics.Total(5, 2, null));
        assertThat(ours.get(new RecordingAcmeMetrics.Key("level", "Depth")))
                .isEqualTo(new RecordingAcmeMetrics.Total(35, 4, null));
        assertThat(ours.get(new RecordingAcmeMetrics.Key("property", "Tier")).text()).isEqualTo("child");
        assertThat(ours.get(new RecordingAcmeMetrics.Key(SERVICE, "count", "Calls")))
                .isEqualTo(new RecordingAcmeMetrics.Total(3, 3, null));
        assertThat(ours.get(new RecordingAcmeMetrics.Key(SERVICE, "level", "Depth")))
                .isEqualTo(new RecordingAcmeMetrics.Total(9, 3, null));
    }

    @Test
    void theSameCodeAgainstTheAcmeTypeReportsTheSameOverARecordAndOverAnAcmeRecord() {
        var delivered = new ArrayList<MetricsRecord>();
        var record = MetricsRecord.open(delivered::add);
        AcmeMetrics adapter = WriterBackedAcmeMetrics.factory(() -> record).newMetrics();
        library(adapter);
        assertThat(delivered).containsExactly(record);

        var factory = new RecordingAcmeMetrics.Factory();
        library(factory.newMetrics());
        assertThat(factory.reported).hasSize(1);

        Map<RecordingAcmeMetrics.Key, RecordingAcmeMetrics.Total> ours = totals(record);
        Map<RecordingAcmeMetrics.Key, RecordingAcmeMetrics.Total> theirs = factory.totals.get(0);
        assertThat(ours.keySet()).isEqualTo(theirs.keySet());
        for (var entry : ours.entrySet()) {
            RecordingAcmeMetrics.Total a = entry.getValue();
            RecordingAcmeMetrics.Total b = theirs.get(entry.getKey());
            assertThat(a.samples()).as(entry.getKey().toString()).isEqualTo(b.samples());
            assertThat(a.text()).as(entry.getKey().toString()).isEqualTo(b.text());
            assertThat(a.sum()).as(entry.getKey().toString()).isCloseTo(b.sum(), within(Math.abs(b.sum()) * 1e-12));
        }
        assertThat(ours.get(new RecordingAcmeMetrics.Key("level", "Depth")))
                .isEqualTo(new RecordingAcmeMetrics.Total(10 * 3 + 4 * 2 + 7, 6, null));
        assertThat(ours.get(new RecordingAcmeMetrics.Key(new AcmeGroup("ServiceMetrics"), "level", "Latency")))
                .isEqualTo(new RecordingAcmeMetrics.Total(24, 4, null));
    }

    /** What a library written against the Acme type does, closing its contributors in an order of its own. */
    private static void library(AcmeMetrics metrics) {
        var service = new AcmeGroup("ServiceMetrics");
        AcmeMetrics first = metrics.newMetrics();
        AcmeMetrics grouped = first.newMetrics(service);
        AcmeMetrics groupedAgain = metrics.newMetrics(service);
        metrics.addLevel("Depth", 10, AcmeUnit.ONE, 3);
        first.addLevel("Depth", 4, AcmeUnit.ONE, 2);
        first.addCount("Items", 2, AcmeUnit.ONE, 2);
        grouped.addLevel("Latency", 5, AcmeUnit.MILLISECOND, 3);
        groupedAgain.addLevel("Latency", 9, AcmeUnit.MILLISECOND, 1);
        grouped.addCount("Calls", 1, AcmeUnit.ONE);
        metrics.addProperty("Tier", "gold");
        // The first contributor is closed before the record's owner, the others after it.
        first.close();
        metrics.addLevel("Depth", 7, AcmeUnit.ONE);
        metrics.close();
        groupedAgain.addCount("Calls", 1, AcmeUnit.ONE);
        groupedAgain.close();
        grouped.close();
    }

    @Test
    void groupsThatOnlyLookAlikeStayApartOnBothSides() {
        // A name that reads like another group's name and attributes.
        var plain = MetricsGroup.of("G {a=b}");
        var attributed = MetricsGroup.of("G", Map.of("a", "b"));
        var delivered = new ArrayList<MetricsRecord>();
        var factory = new RecordingAcmeMetrics.Factory();
        for (MetricsWriter writer : List.of(MetricsRecord.open(delivered::add), AcmeWriter.factory(factory).open())) {
            try (MetricsWriter first = writer.newChild(plain); MetricsWriter second = writer.newChild(attributed)) {
                first.addCount("Calls", 1);
                second.addCount("Calls", 10);
            }
            writer.close();
        }
        Map<RecordingAcmeMetrics.Key, RecordingAcmeMetrics.Total> ours = totals(delivered.get(0));
        assertThat(ours).isEqualTo(factory.totals.get(0)).hasSize(2);
        assertThat(ours.get(new RecordingAcmeMetrics.Key(AcmeGroup.of(plain), "count", "Calls")).sum()).isEqualTo(1);
        assertThat(ours.get(new RecordingAcmeMetrics.Key(AcmeGroup.of(attributed), "count", "Calls")).sum())
                .isEqualTo(10);
    }

    @Test
    void aLevelOfManySamplesIsItsMeanOnTheWayToAcmeAndBack() {
        var factory = new RecordingAcmeMetrics.Factory();
        MetricsWriter writer = AcmeWriter.factory(factory).open();
        writer.addLevel("Depth", 30, MetricUnit.ONE, 3);
        writer.addLevel("Third", 1, MetricUnit.ONE, 3);
        // Too small to be divided: the mean is zero, and so is what Acme makes of it.
        writer.addLevel("Tiny", Double.MIN_VALUE * 2, MetricUnit.ONE, 5);
        writer.close();
        var totals = factory.totals.get(0);
        assertThat(factory.reported.get(0)).contains("level Depth=10.0  x3");
        assertThat(totals.get(new RecordingAcmeMetrics.Key("level", "Depth")))
                .isEqualTo(new RecordingAcmeMetrics.Total(30, 3, null));
        assertThat(totals.get(new RecordingAcmeMetrics.Key("level", "Third")).sum()).isCloseTo(1, within(1e-12));
        assertThat(totals.get(new RecordingAcmeMetrics.Key("level", "Tiny")))
                .isEqualTo(new RecordingAcmeMetrics.Total(0, 5, null));

        var delivered = new ArrayList<MetricsRecord>();
        try (AcmeMetrics acme =
                WriterBackedAcmeMetrics.factory(() -> MetricsRecord.open(delivered::add)).newMetrics()) {
            acme.addLevel("Depth", 10, AcmeUnit.ONE, 3);
        }
        assertThat(delivered.get(0).find(Metric.Level.class, "Depth"))
                .isEqualTo(new Metric.Level("Depth", 30, 3, MetricUnit.ONE));
    }

    @Test
    void aGroupIsTheSameGroupOnBothSides() {
        var group = MetricsGroup.of("ServiceMetrics", Map.of("b", "2", "a", "1"));
        AcmeGroup acme = AcmeGroup.of(group);
        assertThat(acme).isEqualTo(new AcmeGroup("ServiceMetrics", Map.of("a", "1", "b", "2")));
        assertThat(acme.toMetricsGroup()).isEqualTo(group);
        assertThat(AcmeGroup.of(MetricsGroup.DEFAULT)).isSameAs(AcmeGroup.DEFAULT_GROUP);
        assertThat(AcmeGroup.DEFAULT_GROUP.toMetricsGroup()).isSameAs(MetricsGroup.DEFAULT);
        assertThat(new AcmeGroup("G")).isEqualTo(new AcmeGroup("G", Map.of()));
        // What a group of this library cannot be is refused, not changed into something else.
        assertThatThrownBy(() -> new AcmeGroup("G", Map.of("", "1")).toMetricsGroup())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anAdapterAnswersWithTheFactoryItWasGivenAlsoOnceClosed() {
        var delivered = new ArrayList<MetricsRecord>();
        AcmeMetricsFactory factory = WriterBackedAcmeMetrics.factory(() -> MetricsRecord.open(delivered::add));
        var request = MetricsRecord.open(delivered::add, this);
        AcmeMetrics acme = new WriterBackedAcmeMetrics(request, factory);

        assertThat(acme.getMetricsFactory()).isSameAs(factory);
        assertThat(acme.newMetrics().getMetricsFactory()).isSameAs(factory);
        acme.close();
        assertThat(acme.getMetricsFactory()).isSameAs(factory);
    }

    @Test
    void theReverseFactoryStartsUnrelatedRecordsWhetherOrNotARequestIsRunning() {
        var delivered = new ArrayList<MetricsRecord>();
        AcmeMetricsFactory factory = WriterBackedAcmeMetrics.factory(() -> MetricsRecord.open(delivered::add));

        AcmeMetrics first = factory.newMetrics();
        first.addProperty("Name", "first");
        assertThat(first.getMetricsFactory()).isSameAs(factory);
        first.close();
        // After the first has ended, and with no request anywhere.
        AcmeMetrics second = first.getMetricsFactory().newMetrics();
        second.addProperty("Name", "second");
        second.close();

        assertThat(delivered).hasSize(2);
        assertThat(delivered.get(0).property("Name")).isEqualTo("first");
        assertThat(delivered.get(1).property("Name")).isEqualTo("second");
        assertThat(delivered.get(0).parent()).isNull();
        assertThat(delivered.get(1).parent()).isNull();
    }

    @Test
    void anOwnedWriterIsClosedWhenTheLastContributorClosesInEitherOrder() {
        for (boolean rootFirst : new boolean[] {true, false}) {
            var delivered = new ArrayList<MetricsRecord>();
            AcmeMetrics root = WriterBackedAcmeMetrics.factory(() -> MetricsRecord.open(delivered::add)).newMetrics();
            AcmeMetrics contributor = root.newMetrics();
            AcmeMetrics first = rootFirst ? root : contributor;
            AcmeMetrics second = rootFirst ? contributor : root;

            first.addCount("Items", 1, AcmeUnit.ONE);
            first.close();
            first.close();
            assertThat(delivered).isEmpty();
            // The one that is still open goes on recording into the same record.
            second.addCount("Items", 2, AcmeUnit.ONE);
            assertThatThrownBy(() -> first.addCount("Items", 4, AcmeUnit.ONE))
                    .isInstanceOf(IllegalStateException.class);
            second.close();
            second.close();

            assertThat(delivered).hasSize(1);
            assertThat(delivered.get(0).count("Items")).isEqualTo(3);
        }
    }

    /** A writer that is not safe for threads and fails when it is misused, as a factory's plain writer may be. */
    private static final class Fragile implements MetricsWriter {
        final AtomicInteger inside = new AtomicInteger();
        final AtomicInteger overlaps = new AtomicInteger();
        final AtomicInteger writes = new AtomicInteger();
        final AtomicInteger closes = new AtomicInteger();
        final AtomicInteger afterClose = new AtomicInteger();
        /** The writer and its children that are open: the unit of work ends when the last has closed. */
        final AtomicInteger handles = new AtomicInteger(1);
        volatile CountDownLatch entered;
        volatile CountDownLatch release;

        private void call() {
            if (closes.get() != 0) {
                afterClose.incrementAndGet();
            }
            if (inside.incrementAndGet() != 1) {
                overlaps.incrementAndGet();
            }
            try {
                CountDownLatch entered = this.entered;
                if (entered != null) {
                    entered.countDown();
                    release.await(10, TimeUnit.SECONDS);
                }
                Thread.onSpinWait();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            } finally {
                inside.decrementAndGet();
            }
        }

        @Override
        public void addCount(String name, double sum, MetricUnit unit, int samples) {
            call();
            writes.incrementAndGet();
        }

        @Override
        public void addTimeNanos(String name, long totalNanos, int samples) {
            call();
        }

        @Override
        public void addLevel(String name, double sum, MetricUnit unit, int samples) {
            call();
        }

        @Override
        public void addProperty(String name, Object value) {
            call();
        }

        /** A child is this writer again: the same entries, and the unit of work waits for its close. */
        @Override
        public MetricsWriter newChild() {
            call();
            handles.incrementAndGet();
            return new Handle(this);
        }

        @Override
        public MetricsWriter newChild(MetricsGroup group) {
            return newChild();
        }

        @Override
        public MetricsWriter newUnitOfWork() {
            throw new AssertionError("not used");
        }

        @Override
        public void close() {
            if (handles.decrementAndGet() == 0) {
                if (inside.get() != 0) {
                    overlaps.incrementAndGet();
                }
                closes.incrementAndGet();
            }
        }
    }

    /** A child of a test writer: writes go to the writer, and its close is one of the closes the writer waits for. */
    private static final class Handle implements MetricsWriter {
        private final MetricsWriter writer;
        private final AtomicBoolean closed = new AtomicBoolean();

        Handle(MetricsWriter writer) {
            this.writer = writer;
        }

        @Override
        public void addCount(String name, double sum, MetricUnit unit, int samples) {
            writer.addCount(name, sum, unit, samples);
        }

        @Override
        public void addTimeNanos(String name, long totalNanos, int samples) {
            writer.addTimeNanos(name, totalNanos, samples);
        }

        @Override
        public void addLevel(String name, double sum, MetricUnit unit, int samples) {
            writer.addLevel(name, sum, unit, samples);
        }

        @Override
        public void addProperty(String name, Object value) {
            writer.addProperty(name, value);
        }

        @Override
        public MetricsWriter newChild() {
            return writer.newChild();
        }

        @Override
        public MetricsWriter newChild(MetricsGroup group) {
            return writer.newChild(group);
        }

        @Override
        public MetricsWriter newUnitOfWork() {
            return writer.newUnitOfWork();
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                writer.close();
            }
        }
    }

    @Test
    void aWriteUnderWayIsFinishedBeforeTheLastCloseEndsTheWriter() throws Exception {
        var writer = new Fragile();
        AcmeMetrics root = WriterBackedAcmeMetrics.factory(() -> writer).newMetrics();
        AcmeMetrics contributor = root.newMetrics();
        root.close();

        writer.entered = new CountDownLatch(1);
        writer.release = new CountDownLatch(1);
        var writing = Thread.ofPlatform().start(() -> contributor.addCount("Items", 1, AcmeUnit.ONE));
        assertThat(writer.entered.await(10, TimeUnit.SECONDS)).isTrue();
        // The write is inside the writer. The last contributor is closed from another thread: it has to wait.
        var closing = Thread.ofPlatform().start(contributor::close);
        awaitBlocked(closing);
        assertThat(writer.closes).hasValue(0);
        writer.release.countDown();
        writing.join(10_000);
        closing.join(10_000);

        assertThat(writer.writes).hasValue(1);
        assertThat(writer.closes).hasValue(1);
        assertThat(writer.overlaps).hasValue(0);
        assertThat(writer.afterClose).hasValue(0);
    }

    @Test
    void aContributorIsNeverRegisteredOverAWriterThatTheLastCloseHasEnded() throws Exception {
        for (int round = 0; round < 500; round++) {
            var writer = new Fragile();
            AcmeMetrics root = WriterBackedAcmeMetrics.factory(() -> writer).newMetrics();
            var barrier = new CyclicBarrier(2);
            var made = new AtomicReference<AcmeMetrics>();
            var refused = new AtomicReference<Throwable>();
            var making = Thread.ofPlatform().start(() -> {
                try {
                    barrier.await(10, TimeUnit.SECONDS);
                    made.set(root.newMetrics());
                } catch (IllegalStateException e) {
                    refused.set(e);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            barrier.await(10, TimeUnit.SECONDS);
            root.close();
            making.join(10_000);

            if (made.get() != null) {
                // Registered in time: the writer is still open, and it is the contributor's close that ends it.
                assertThat(writer.closes).hasValue(0);
                made.get().addCount("Items", 1, AcmeUnit.ONE);
                made.get().close();
                assertThat(writer.writes).hasValue(1);
            } else {
                assertThat(refused.get()).isInstanceOf(IllegalStateException.class);
            }
            assertThat(writer.closes).hasValue(1);
            assertThat(writer.afterClose).hasValue(0);
            assertThat(writer.overlaps).hasValue(0);
        }
    }

    @Test
    void contributorsWritingAndClosingAtOnceNeverOverlapInTheWriterOrWriteToItOnceItIsClosed() throws Exception {
        for (int round = 0; round < 200; round++) {
            var writer = new Fragile();
            AcmeMetrics root = WriterBackedAcmeMetrics.factory(() -> writer).newMetrics();
            int threads = 4;
            var contributors = new AcmeMetrics[threads];
            for (int i = 0; i < threads; i++) {
                contributors[i] = i == 0 ? root : root.newMetrics();
            }
            var barrier = new CyclicBarrier(threads);
            var workers = new Thread[threads];
            for (int i = 0; i < threads; i++) {
                AcmeMetrics mine = contributors[i];
                workers[i] = Thread.ofPlatform().start(() -> {
                    try {
                        barrier.await(10, TimeUnit.SECONDS);
                        for (int n = 0; n < 20; n++) {
                            mine.addCount("Items", 1, AcmeUnit.ONE);
                        }
                        mine.close();
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                });
            }
            for (Thread worker : workers) {
                worker.join(10_000);
            }

            assertThat(writer.writes).hasValue(threads * 20);
            assertThat(writer.closes).hasValue(1);
            assertThat(writer.overlaps).hasValue(0);
            assertThat(writer.afterClose).hasValue(0);
        }
    }

    @Test
    void theLastCloseFromTwoThreadsEndsTheWriterOnce() throws Exception {
        for (int round = 0; round < 500; round++) {
            var writer = new Fragile();
            AcmeMetrics root = WriterBackedAcmeMetrics.factory(() -> writer).newMetrics();
            var barrier = new CyclicBarrier(2);
            var other = Thread.ofPlatform().start(() -> {
                try {
                    barrier.await(10, TimeUnit.SECONDS);
                    root.close();
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            barrier.await(10, TimeUnit.SECONDS);
            root.close();
            other.join(10_000);
            assertThat(writer.closes).hasValue(1);
        }
    }

    /** A writer that, from inside a call, does to the adapter in front of it what {@link #inside} says. */
    private static final class CallsBack implements MetricsWriter {
        final List<String> calls = new ArrayList<>();
        Runnable inside = () -> {};
        RuntimeException failClose;
        int depth;
        int deepest;

        @Override
        public void addCount(String name, double sum, MetricUnit unit, int samples) {
            deepest = Math.max(deepest, ++depth);
            try {
                calls.add("count " + name + " enter");
                inside.run();
                calls.add("count " + name + " exit");
            } finally {
                depth--;
            }
        }

        @Override
        public void addTimeNanos(String name, long totalNanos, int samples) {}

        @Override
        public void addLevel(String name, double sum, MetricUnit unit, int samples) {}

        @Override
        public void addProperty(String name, Object value) {
            calls.add("property " + name + "=" + value);
        }

        int handles = 1;

        @Override
        public MetricsWriter newChild() {
            handles++;
            return new Handle(this);
        }

        @Override
        public MetricsWriter newChild(MetricsGroup group) {
            return newChild();
        }

        @Override
        public MetricsWriter newUnitOfWork() {
            throw new AssertionError("not used");
        }

        @Override
        public void close() {
            if (--handles != 0) {
                return;
            }
            calls.add(depth == 0 ? "close" : "close inside a call");
            if (failClose != null) {
                throw failClose;
            }
        }
    }

    @Test
    void aWriterThatClosesTheLastContributorFromInsideACallIsClosedWhenThatCallHasReturned() {
        var writer = new CallsBack();
        AcmeMetrics root = WriterBackedAcmeMetrics.factory(() -> writer).newMetrics();
        writer.inside = root::close;

        root.addCount("Items", 1, AcmeUnit.ONE);

        assertThat(writer.calls).containsExactly("count Items enter", "count Items exit", "close");
        assertThatThrownBy(() -> root.addCount("Items", 1, AcmeUnit.ONE)).isInstanceOf(IllegalStateException.class);
        root.close();
        assertThat(writer.calls).hasSize(3);
    }

    @Test
    void aWriterThatClosesTheLastContributorAndThenFailsIsStillClosedOnceAfterItsCall() {
        var writer = new CallsBack();
        AcmeMetrics root = WriterBackedAcmeMetrics.factory(() -> writer).newMetrics();
        writer.inside = () -> {
            root.close();
            throw new IllegalArgumentException("and then it fails");
        };

        assertThatThrownBy(() -> root.addCount("Items", 1, AcmeUnit.ONE)).hasMessage("and then it fails");

        // The call did not return normally, and the close it owed was made all the same, after it.
        assertThat(writer.calls).containsExactly("count Items enter", "close");
        root.close();
        root.close();
        assertThat(writer.calls).hasSize(2);
    }

    @Test
    void whenTheCloseThatIsOwedFailsTooTheCallerIsToldWhatTheCallThrew() {
        var writer = new CallsBack();
        writer.failClose = new IllegalStateException("cannot close");
        AcmeMetrics root = WriterBackedAcmeMetrics.factory(() -> writer).newMetrics();
        writer.inside = () -> {
            root.close();
            throw new IllegalArgumentException("and then it fails");
        };

        assertThatThrownBy(() -> root.addCount("Items", 1, AcmeUnit.ONE))
                .hasMessage("and then it fails")
                .satisfies(thrown -> assertThat(thrown.getSuppressed()).singleElement()
                        .isSameAs(writer.failClose));
        assertThat(writer.calls).containsExactly("count Items enter", "close");

        // If the call itself went well, a close that fails is what the caller is told.
        var second = new CallsBack();
        second.failClose = new IllegalStateException("cannot close");
        AcmeMetrics other = WriterBackedAcmeMetrics.factory(() -> second).newMetrics();
        second.inside = other::close;
        assertThatThrownBy(() -> other.addCount("Items", 1, AcmeUnit.ONE)).isSameAs(second.failClose);
        assertThat(second.calls).containsExactly("count Items enter", "count Items exit", "close");

        // A writer that throws one and the same exception from the call and from the close: that exception,
        // as it is, and the close is not tried again.
        var third = new CallsBack();
        third.failClose = new IllegalStateException("always this one");
        AcmeMetrics same = WriterBackedAcmeMetrics.factory(() -> third).newMetrics();
        third.inside = () -> {
            same.close();
            throw third.failClose;
        };
        assertThatThrownBy(() -> same.addCount("Items", 1, AcmeUnit.ONE))
                .isSameAs(third.failClose)
                .satisfies(thrown -> assertThat(thrown.getSuppressed()).isEmpty());
        same.close();
        assertThat(third.calls).containsExactly("count Items enter", "close");
    }

    @Test
    void aWriterThatAddsAPropertyFromInsideACallIsRefusedBeforeTheValueIsAsked() {
        var writer = new CallsBack();
        AcmeMetrics root = WriterBackedAcmeMetrics.factory(() -> writer).newMetrics();
        AcmeMetrics contributor = root.newMetrics();
        CharSequence untouchable = new CharSequence() {
            @Override
            public int length() {
                throw new AssertionError("looked at");
            }

            @Override
            public char charAt(int index) {
                throw new AssertionError("looked at");
            }

            @Override
            public CharSequence subSequence(int start, int end) {
                throw new AssertionError("looked at");
            }

            @Override
            public String toString() {
                throw new AssertionError("turned into text with the monitor held");
            }
        };
        var refused = new AtomicReference<Throwable>();
        writer.inside = () -> {
            try {
                contributor.addProperty("Tenant", untouchable);
            } catch (Throwable t) {
                refused.set(t);
            }
        };

        root.addCount("Items", 1, AcmeUnit.ONE);

        assertThat(refused.get()).isInstanceOf(IllegalStateException.class);
        assertThat(writer.calls).containsExactly("count Items enter", "count Items exit");
    }

    @Test
    void aWriterThatWritesThroughAnotherContributorFromInsideACallIsNotEnteredTwice() {
        var writer = new CallsBack();
        AcmeMetrics root = WriterBackedAcmeMetrics.factory(() -> writer).newMetrics();
        AcmeMetrics contributor = root.newMetrics();
        var refused = new AtomicReference<Throwable>();
        writer.inside = () -> {
            try {
                contributor.addCount("Nested", 1, AcmeUnit.ONE);
            } catch (IllegalStateException e) {
                refused.set(e);
            }
        };

        root.addCount("Items", 1, AcmeUnit.ONE);

        assertThat(refused.get()).isInstanceOf(IllegalStateException.class);
        assertThat(writer.deepest).isEqualTo(1);
        assertThat(writer.calls).containsExactly("count Items enter", "count Items exit");
        // The refusal was of that one call: both contributors go on working, and close the writer in the end.
        writer.inside = () -> {};
        contributor.addCount("Later", 1, AcmeUnit.ONE);
        contributor.close();
        root.close();
        assertThat(writer.calls).containsExactly(
                "count Items enter",
                "count Items exit",
                "count Later enter",
                "count Later exit",
                "close");
    }

    @Test
    void aPropertyValueThatClosesItsAdapterWhileItIsTurnedIntoTextIsNotWritten() {
        var writer = new CallsBack();
        AcmeMetrics root = WriterBackedAcmeMetrics.factory(() -> writer).newMetrics();
        CharSequence closes = new CharSequence() {
            @Override
            public int length() {
                return 0;
            }

            @Override
            public char charAt(int index) {
                throw new IndexOutOfBoundsException();
            }

            @Override
            public CharSequence subSequence(int start, int end) {
                return this;
            }

            @Override
            public String toString() {
                root.close();
                return "text";
            }
        };

        assertThatThrownBy(() -> root.addProperty("Tenant", closes)).isInstanceOf(IllegalStateException.class);

        // The writer was closed by the value, with no call under way, and was not called afterwards.
        assertThat(writer.calls).containsExactly("close");
    }

    @Test
    void aLibrarysAcmeObjectOverAAcmeBackedWriterEndsUpInTheAcmeRecord() {
        var factory = new RecordingAcmeMetrics.Factory();
        MetricsWriter request = AcmeWriter.factory(factory).open();

        // What a handler does when it does not know what is underneath.
        AcmeMetrics acme = request.unwrap(AcmeMetrics.class);
        assertThat(acme).isSameAs(factory.started.get(0));
        // And if it wrapped the writer all the same, the entries arrive where they would have.
        AcmeMetrics wrapped = new WriterBackedAcmeMetrics(request);
        wrapped.addCount("Items", 5, AcmeUnit.ONE, 2);
        wrapped.addTime("Dependency", 1.5, AcmeUnit.MILLISECOND, 3);
        wrapped.close();
        request.close();

        assertThat(factory.reported).containsExactly(List.of(
                "count Items=5.0  x2",
                "time Dependency=1.5 ms x3"));
    }

    /** A writer whose children fail to close as they are told to, and note that they were closed. */
    private static final class ClosesBadly implements MetricsWriter {
        final List<String> closed = new ArrayList<>();
        final Map<String, RuntimeException> failures = new HashMap<>();
        Runnable inside = () -> {};
        Runnable whileMakingAChild = () -> {};
        private final String name;
        private final ClosesBadly root;
        private int children;

        ClosesBadly() {
            this.name = "root";
            this.root = this;
        }

        private ClosesBadly(ClosesBadly root, String name) {
            this.name = name;
            this.root = root;
        }

        @Override
        public void addCount(String name, double sum, MetricUnit unit, int samples) {
            root.inside.run();
        }

        @Override
        public void addTimeNanos(String name, long totalNanos, int samples) {}

        @Override
        public void addLevel(String name, double sum, MetricUnit unit, int samples) {}

        @Override
        public void addProperty(String name, Object value) {}

        @Override
        public MetricsWriter newChild() {
            root.whileMakingAChild.run();
            return new ClosesBadly(root, "child " + ++root.children);
        }

        @Override
        public MetricsWriter newChild(MetricsGroup group) {
            return newChild();
        }

        @Override
        public MetricsWriter newUnitOfWork() {
            throw new AssertionError("not used");
        }

        @Override
        public void close() {
            root.closed.add(name);
            RuntimeException failure = root.failures.get(name);
            if (failure != null) {
                throw failure;
            }
        }
    }

    @Test
    void everyCloseThatIsOwedIsMadeWhateverTheOthersThrow() {
        var writer = new ClosesBadly();
        AcmeMetrics acme = WriterBackedAcmeMetrics.factory(() -> writer).newMetrics();
        AcmeMetrics first = acme.newMetrics();
        AcmeMetrics second = acme.newMetrics();
        AcmeMetrics third = acme.newMetrics();
        var firstFailure = new IllegalStateException("first");
        var thirdFailure = new IllegalStateException("third");
        writer.failures.put("child 1", firstFailure);
        writer.failures.put("child 3", thirdFailure);
        // From inside a call, the writer closes the three contributors: their closes are owed to the call.
        writer.inside = () -> {
            first.close();
            second.close();
            third.close();
        };

        // The call itself went well. The first close that fails is what the caller is told, the others go
        // with it, and every one of them was made.
        assertThatThrownBy(() -> acme.addCount("Items", 1, AcmeUnit.ONE)).isSameAs(firstFailure);
        assertThat(firstFailure.getSuppressed()).containsExactly(thirdFailure);
        assertThat(writer.closed).containsExactly("child 1", "child 2", "child 3");
        // Closed for good: nothing is owed twice.
        writer.inside = () -> {};
        first.close();
        second.close();
        third.close();
        acme.addCount("Items", 1, AcmeUnit.ONE);
        assertThat(writer.closed).containsExactly("child 1", "child 2", "child 3");

        // When the call fails too, the call's failure is the one, and the closes go with it.
        AcmeMetrics fourth = acme.newMetrics();
        AcmeMetrics fifth = acme.newMetrics();
        var fourthFailure = new IllegalStateException("fourth");
        writer.failures.put("child 4", fourthFailure);
        var callFailure = new IllegalArgumentException("the call");
        writer.inside = () -> {
            fourth.close();
            fifth.close();
            throw callFailure;
        };
        assertThatThrownBy(() -> acme.addCount("Items", 1, AcmeUnit.ONE)).isSameAs(callFailure);
        assertThat(callFailure.getSuppressed()).containsExactly(fourthFailure);
        assertThat(writer.closed).containsExactly("child 1", "child 2", "child 3", "child 4", "child 5");
    }

    @Test
    void aChildThatWasMadeBeforeAnOwedCloseFailedIsClosedAndNotLost() {
        var writer = new ClosesBadly();
        AcmeMetrics acme = WriterBackedAcmeMetrics.factory(() -> writer).newMetrics();
        AcmeMetrics first = acme.newMetrics();
        AcmeMetrics second = acme.newMetrics();
        var failure = new IllegalStateException("first");
        writer.failures.put("child 1", failure);
        // While it makes the third child, the writer closes the first two. The first of those closes fails,
        // after the third child exists and before anybody has it.
        writer.whileMakingAChild = () -> {
            first.close();
            second.close();
        };
        assertThatThrownBy(acme::newMetrics).isSameAs(failure);
        writer.whileMakingAChild = () -> {};

        // Every owed close was made, and the child that was never handed out was closed too, once.
        assertThat(writer.closed).containsExactly("child 1", "child 2", "child 3");
        acme.close();
        assertThat(writer.closed).containsExactly("child 1", "child 2", "child 3", "root");
    }

    private static void awaitBlocked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.BLOCKED) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.onSpinWait();
        }
    }
}
