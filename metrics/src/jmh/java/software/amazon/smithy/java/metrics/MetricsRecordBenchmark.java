/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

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

    // An application's own entries, written after the first of the server's and before the rest.
    private static final String APP_COUNT = "ItemsOrdered";
    private static final String APP_TIME = "InventoryTime";
    private static final String APP_PROPERTY = "CustomerTier";
    private static final String APP_NUMBER = "Shard";
    private static final Integer SHARD = 1234;

    private MetricsRecord open;
    private MetricsRecord closed;
    private int writes;

    @Setup
    public void setup() {
        open = populated();
        closed = populated();
        closed.close(OWNER);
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
        closed.forEach(new MetricsVisitor() {
            @Override
            public void count(String name, double sum, int samples, MetricUnit unit) {
                blackhole.consume(name);
                blackhole.consume(sum);
            }

            @Override
            public void time(String name, long totalNanos, int samples) {
                blackhole.consume(name);
                blackhole.consume(totalNanos);
            }

            @Override
            public void property(String name, String value) {
                blackhole.consume(name);
                blackhole.consume(value);
            }
        });
    }

    @Benchmark
    public Object metricsSnapshot() {
        return closed.metrics();
    }
}
