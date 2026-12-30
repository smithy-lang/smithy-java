/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.Blackhole;

/**
 * A {@link MetricsRecord} by itself: the whole life of a record written the way a server writes one for a request,
 * and each operation alone.
 *
 * <pre>
 * ./gradlew :metrics:jmh -Pjmh.includes=MetricsRecordBenchmark -Pjmh.profilers=gc -Pjmh.fork=3
 * </pre>
 *
 * <p>The single-operation benchmarks write to a record that already holds what a request's record holds, so a
 * search for an entry costs what it costs there. The record is replaced every so often, because an entry holds at
 * most {@code Integer.MAX_VALUE} samples.
 */
@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class MetricsRecordBenchmark {

    private static final MetricsSink NO_OP = record -> {};
    private static final Object OWNER = new Object();
    private static final int REPLACE_EVERY = 1 << 24;

    // What a server writes for a request, as names.
    private static final String[] PROPERTIES = {
            "RequestId",
            "Service",
            "Operation",
            "Protocol",
            "HttpMethod",
            "Path",
            "RemoteAddress",
            "StatusCode",
            "Outcome"
    };
    private static final String[] PROPERTY_VALUES = {
            "0123456789abcdef0123456789abcdef",
            "smithy.example#OrderService",
            "CreateOrder",
            "smithy.protocols#rpcv2Cbor",
            "POST",
            "/service/OrderService/operation/CreateOrder",
            "10.0.12.34:51234",
            "200",
            "Success"
    };
    private static final String[] COUNTS = {"Fault", "Error", "Failure", "TransmitFailure"};
    private static final String[] TIMES = {
            "Time",
            "RoutingTime",
            "AuthenticationTime",
            "DeserializationTime",
            "HandlerTime",
            "SerializationTime",
            "TransmitTime"
    };

    // The same as keys, and a layout that has a place for each.
    private static final PropertyKey[] PROPERTY_KEYS = new PropertyKey[PROPERTIES.length];
    private static final CountKey[] COUNT_KEYS = new CountKey[COUNTS.length];
    private static final TimeKey[] TIME_KEYS = new TimeKey[TIMES.length];
    private static final CountKey REQUEST_BYTES = CountKey.of("RequestBodyBytes", MetricUnit.BYTES);
    private static final CountKey RESPONSE_BYTES = CountKey.of("ResponseBodyBytes", MetricUnit.BYTES);
    private static final MetricsLayout LAYOUT;
    private static final LevelKey QUEUE = LevelKey.of("QueueDepth");

    static {
        var keys = new ArrayList<MetricKey>();
        for (int i = 0; i < PROPERTIES.length; i++) {
            keys.add(PROPERTY_KEYS[i] = PropertyKey.of(PROPERTIES[i]));
        }
        for (int i = 0; i < COUNTS.length; i++) {
            keys.add(COUNT_KEYS[i] = CountKey.of(COUNTS[i]));
        }
        keys.add(REQUEST_BYTES);
        keys.add(RESPONSE_BYTES);
        for (int i = 0; i < TIMES.length; i++) {
            keys.add(TIME_KEYS[i] = TimeKey.of(TIMES[i]));
        }
        LAYOUT = MetricsLayout.of(keys.toArray(MetricKey[]::new));
    }

    // An application's own entries, written after the first of the server's and before the rest.
    private static final String APP_COUNT = "ItemsOrdered";
    private static final MetricsGroup GROUP = MetricsGroup.of("Dependency");
    private static final String APP_TIME = "InventoryTime";
    private static final String APP_PROPERTY = "CustomerTier";
    private static final String APP_NUMBER = "Shard";
    private static final Integer SHARD = 1234;
    private static final CountKey APP_COUNT_KEY = CountKey.of(APP_COUNT);
    private static final TimeKey APP_TIME_KEY = TimeKey.of(APP_TIME);
    private static final PropertyKey APP_PROPERTY_KEY = PropertyKey.of(APP_PROPERTY);

    private MetricsRecord open;
    private MetricsRecord closed;
    /** As a server's request record is: opened by the layout, the application's entries outside it. */
    private MetricsRecord openInLayout;
    private MetricsRecord closedInLayout;
    private int writes;

    @Setup
    public void setup() {
        open = populated();
        closed = populated();
        closed.close(OWNER);
        openInLayout = populatedInLayout();
        closedInLayout = populatedInLayout();
        LAYOUT.close(closedInLayout);
    }

    private static MetricsRecord populatedInLayout() {
        var record = LAYOUT.open(NO_OP);
        early(record);
        record.addCount(APP_COUNT_KEY, 3);
        record.addTimeNanos(APP_TIME_KEY, 1500);
        record.addProperty(APP_PROPERTY_KEY, "Gold");
        record.addProperty(APP_NUMBER, SHARD);
        late(record);
        return record;
    }

    private MetricsRecord openInLayout() {
        if (++writes == REPLACE_EVERY) {
            writes = 0;
            openInLayout = populatedInLayout();
        }
        return openInLayout;
    }

    /** A record holding everything a request's record holds, with the application's entries in the middle. */
    private static MetricsRecord populated() {
        var record = MetricsRecord.open(NO_OP, OWNER);
        early(record);
        record.addCount(APP_COUNT, 3);
        record.addTimeNanos(APP_TIME, 1500);
        record.addProperty(APP_PROPERTY, "Gold");
        record.addProperty(APP_NUMBER, SHARD);
        late(record);
        return record;
    }

    private static void early(MetricsRecord record) {
        record.addProperty(PROPERTIES[0], PROPERTY_VALUES[0]);
        synchronized (record) {
            record.addProperty(PROPERTIES[1], PROPERTY_VALUES[1]);
            record.addProperty(PROPERTIES[2], PROPERTY_VALUES[2]);
            record.addProperty(PROPERTIES[3], PROPERTY_VALUES[3]);
        }
    }

    private static void late(MetricsRecord record) {
        synchronized (record) {
            for (int i = 0; i < PROPERTIES.length; i++) {
                record.addProperty(PROPERTIES[i], PROPERTY_VALUES[i]);
            }
            for (String count : COUNTS) {
                record.addCount(count, 0, MetricUnit.ONE);
            }
            record.addCount("RequestBodyBytes", 120, MetricUnit.BYTES);
            record.addCount("ResponseBodyBytes", 340, MetricUnit.BYTES);
            for (int i = 0; i < TIMES.length; i++) {
                record.addTimeNanos(TIMES[i], 1000 + i);
            }
        }
    }

    private MetricsRecord open() {
        if (++writes == REPLACE_EVERY) {
            writes = 0;
            open = populated();
        }
        return open;
    }

    // ---- the whole life of a record

    /** Open, what the server writes by name for a successful request, close and delivery. */
    @Benchmark
    public MetricsRecord requestByName() {
        var record = MetricsRecord.open(NO_OP, OWNER);
        early(record);
        late(record);
        record.close(OWNER);
        return record;
    }

    /** The same writes to the record a server without a sink hands out. */
    @Benchmark
    public MetricsRecord requestByNameDisabled() {
        var record = MetricsRecord.disabled();
        early(record);
        late(record);
        record.close(OWNER);
        return record;
    }

    /** The same entries by key, in a record with a layout, with the monitor held around each batch. */
    @Benchmark
    public MetricsRecord requestByKey() {
        var record = requestByKeyOpen();
        requestByKeyFinish(record);
        return record;
    }

    private static MetricsRecord requestByKeyOpen() {
        var record = LAYOUT.open(NO_OP);
        record.addProperty(PROPERTY_KEYS[0], PROPERTY_VALUES[0]);
        synchronized (record) {
            record.addProperty(PROPERTY_KEYS[1], PROPERTY_VALUES[1]);
            record.addProperty(PROPERTY_KEYS[2], PROPERTY_VALUES[2]);
            record.addProperty(PROPERTY_KEYS[3], PROPERTY_VALUES[3]);
        }
        return record;
    }

    private static void requestByKeyFinish(MetricsRecord record) {
        synchronized (record) {
            for (int i = 0; i < PROPERTY_KEYS.length; i++) {
                record.addProperty(PROPERTY_KEYS[i], PROPERTY_VALUES[i]);
            }
            for (CountKey count : COUNT_KEYS) {
                record.addCount(count, 0);
            }
            record.addCount(REQUEST_BYTES, 120);
            record.addCount(RESPONSE_BYTES, 340);
            for (int i = 0; i < TIME_KEYS.length; i++) {
                record.addTimeNanos(TIME_KEYS[i], 1000 + i);
            }
        }
        LAYOUT.close(record);
    }

    /** The same entries by name, in a record with a layout: each name is found in the layout's table. */
    @Benchmark
    public MetricsRecord requestByNameInLayout() {
        var record = LAYOUT.open(NO_OP);
        early(record);
        late(record);
        LAYOUT.close(record);
        return record;
    }

    @Benchmark
    public MetricsRecord openAndClose() {
        var record = MetricsRecord.open(NO_OP);
        record.close();
        return record;
    }

    @Benchmark
    public MetricsRecord openOneCountAndClose() {
        var record = MetricsRecord.open(NO_OP);
        record.addCount(APP_COUNT, 1);
        record.close();
        return record;
    }

    // ---- single writes to a record that holds a request's entries

    @Benchmark
    public void addCountByName() {
        open().addCount(APP_COUNT, 1);
    }

    /** The entry written last, so a search goes through all the others. */
    @Benchmark
    public void addTimeByNameLastEntry() {
        open().addTimeNanos("TransmitTime", 1);
    }

    @Benchmark
    public void addTimeByName() {
        open().addTimeNanos(APP_TIME, 1);
    }

    @Benchmark
    public void addLevelByNameDisabled() {
        MetricsRecord.disabled().addLevel("QueueDepth", 3);
    }

    @Benchmark
    public void addPropertyByName() {
        open().addProperty(APP_PROPERTY, "Gold");
    }

    @Benchmark
    public void addNumberPropertyByName() {
        open().addProperty(APP_NUMBER, SHARD);
    }

    @Benchmark
    public void timerByName() {
        try (var timer = open().startTimer(APP_TIME)) {
            // Nothing: the cost of the timer itself.
        }
    }

    // ---- the same by key: an entry of the layout, and an application's entry outside it

    @Benchmark
    public void addTimeByKeyInLayout() {
        openInLayout().addTimeNanos(TIME_KEYS[6], 1);
    }

    @Benchmark
    public void addTimeByNameInLayout() {
        openInLayout().addTimeNanos("TransmitTime", 1);
    }

    @Benchmark
    public void addCountByKey() {
        openInLayout().addCount(APP_COUNT_KEY, 1);
    }

    @Benchmark
    public void addCountByNameBesideLayout() {
        openInLayout().addCount(APP_COUNT, 1);
    }

    @Benchmark
    public void addPropertyByKey() {
        openInLayout().addProperty(APP_PROPERTY_KEY, "Gold");
    }

    @Benchmark
    public void timerByKey() {
        try (var timer = openInLayout().startTimer(APP_TIME_KEY)) {
            // Nothing: the cost of the timer itself.
        }
    }

    @Benchmark
    public void addLevelByKeyDisabled() {
        MetricsRecord.disabled().addLevel(QUEUE, 3);
    }

    @Benchmark
    public String propertyByKeyInLayout() {
        return closedInLayout.property(PROPERTY_KEYS[8]);
    }

    @Benchmark
    public String propertyByNameInLayout() {
        return closedInLayout.property("Outcome");
    }

    @Benchmark
    public long timeNanosByKeyInLayout() {
        return closedInLayout.timeNanos(TIME_KEYS[0]);
    }

    @Benchmark
    public double countByKey() {
        return closedInLayout.count(APP_COUNT_KEY);
    }

    @Benchmark
    public void forEachInLayout(Blackhole blackhole) {
        closedInLayout.forEach(new Consumer(blackhole));
    }

    /** A request's record with three application metrics by key: open, write, close. */
    @Benchmark
    public MetricsRecord requestByKeyWithApplicationKeys() {
        var record = requestByKeyOpen();
        record.addCount(APP_COUNT_KEY, 3);
        record.addTimeNanos(APP_TIME_KEY, 1500);
        record.addProperty(APP_PROPERTY_KEY, "Gold");
        requestByKeyFinish(record);
        return record;
    }

    /** A child of a record that stays open: made and closed. */
    @Benchmark
    public MetricsRecord child() {
        var child = open.newChild();
        child.close();
        return child;
    }

    @Benchmark
    public MetricsRecord childWithOneCount() {
        var child = open.newChild();
        child.addCount(APP_COUNT, 1);
        child.close();
        return child;
    }

    /** A child of a group that the record already has. */
    @Benchmark
    public MetricsRecord groupChildWithOneCount() {
        var child = open.newChild(GROUP);
        child.addCount(APP_COUNT, 1);
        child.close();
        return child;
    }

    /** A unit of work of its own: a record, which is what a child was before children wrote to their parent. */
    @Benchmark
    public MetricsRecord unitOfWork() {
        var unit = open.newUnitOfWork();
        unit.close();
        return unit;
    }

    @Benchmark
    public MetricsRecord unitOfWorkWithOneCount() {
        var unit = open.newUnitOfWork();
        unit.addCount(APP_COUNT, 1);
        unit.close();
        return unit;
    }

    /** A whole record that has one child: opened, a count through the child, both closed. */
    @Benchmark
    public MetricsRecord openOneChildAndClose() {
        var record = MetricsRecord.open(NO_OP);
        var child = record.newChild();
        child.addCount(APP_COUNT, 1);
        child.close();
        record.close();
        return record;
    }

    /** The same with the child in a group, which the record has to make room for. */
    @Benchmark
    public MetricsRecord openOneGroupChildAndClose() {
        var record = MetricsRecord.open(NO_OP);
        var child = record.newChild(GROUP);
        child.addCount(APP_COUNT, 1);
        child.close();
        record.close();
        return record;
    }

    /** The child closes after the record's owner: the record waits, a deadline is set and cancelled. */
    @Benchmark
    public MetricsRecord openOneChildAndCloseTheChildLast() {
        var record = MetricsRecord.open(NO_OP);
        var child = record.newChild();
        child.addCount(APP_COUNT, 1);
        record.close();
        child.close();
        return record;
    }

    // ---- reads of a closed record

    @Benchmark
    public String propertyByName() {
        return closed.property("Operation");
    }

    @Benchmark
    public String propertyByNameLastEntry() {
        return closed.property("Outcome");
    }

    @Benchmark
    public double countByName() {
        return closed.count(APP_COUNT);
    }

    @Benchmark
    public long timeByName() {
        return closed.time("Time").toNanos();
    }

    @Benchmark
    public void forEach(Blackhole blackhole) {
        closed.forEach(new Consumer(blackhole));
    }

    private static final class Consumer implements MetricsVisitor {
        private final Blackhole blackhole;

        Consumer(Blackhole blackhole) {
            this.blackhole = blackhole;
        }

        @Override
        public void count(String name, double sum, int samples, MetricUnit unit) {
            blackhole.consume(name);
            blackhole.consume(sum);
        }

        @Override
        public void time(String name, long totalNanos, int samples, MetricUnit firstUnit) {
            blackhole.consume(name);
            blackhole.consume(totalNanos);
        }

        @Override
        public void property(String name, String value) {
            blackhole.consume(name);
            blackhole.consume(value);
        }
    }

    @Benchmark
    public Object metricsSnapshot() {
        return closed.metrics();
    }
}
