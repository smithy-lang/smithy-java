/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnixDomainSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class MetricsRecordTest {

    private final List<MetricsRecord> delivered = new CopyOnWriteArrayList<>();
    private final MetricsSink sink = delivered::add;

    @Test
    void countsTimesAndLevelsAccumulateByName() {
        var record = MetricsRecord.open(sink);
        record.addCount("Items", 2);
        record.addCount("Items", 3);
        record.addCount("Bytes", 10, MetricUnit.BYTES, 4);
        record.addTime("Call", Duration.ofMillis(2));
        record.addTimeNanos("Call", 1_000_000);
        record.addTimeNanos("Batch", 6_000, 3);
        record.addLevel("Depth", 4);
        record.addLevel("Depth", 6);
        record.addLevel("Load", 150, MetricUnit.PERCENT, 2);
        record.close();

        assertThat(record.count("Items")).isEqualTo(5);
        assertThat(record.find(Metric.Count.class, "Items")).isEqualTo(new Metric.Count("Items", 5, 2, MetricUnit.ONE));
        assertThat(record.find(Metric.Count.class, "Bytes"))
                .isEqualTo(new Metric.Count("Bytes", 10, 4, MetricUnit.BYTES));
        assertThat(record.time("Call")).isEqualTo(Duration.ofMillis(3));
        assertThat(record.find(Metric.Time.class, "Batch"))
                .isEqualTo(new Metric.Time("Batch", Duration.ofNanos(6_000), 3, MetricUnit.NANOSECONDS));
        assertThat(record.find(Metric.Level.class, "Depth"))
                .isEqualTo(new Metric.Level("Depth", 10, 2, MetricUnit.ONE));
        assertThat(record.find(Metric.Level.class, "Load"))
                .isEqualTo(new Metric.Level("Load", 150, 2, MetricUnit.PERCENT));
        assertThat(record.count("Absent")).isZero();
        assertThat(record.time("Absent")).isNull();
        assertThat(record.property("Absent")).isNull();
        assertThat(record.find(Metric.Count.class, "Call")).isNull();
    }

    @Test
    void theSameNameMayBeUsedForDifferentKinds() {
        var record = MetricsRecord.open(sink);
        record.addCount("X", 1);
        record.addTimeNanos("X", 5);
        record.addLevel("X", 7);
        record.addProperty("X", "text");

        assertThat(record.metrics()).containsExactly(
                new Metric.Count("X", 1, 1, MetricUnit.ONE),
                new Metric.Time("X", Duration.ofNanos(5), 1, MetricUnit.NANOSECONDS),
                new Metric.Level("X", 7, 1, MetricUnit.ONE),
                new Metric.Property("X", "text"));
    }

    @Test
    void anIncompatibleUnitForAnEntryIsRejected() {
        var record = MetricsRecord.open(sink);
        record.addCount("Size", 1, MetricUnit.BYTES);

        assertThatThrownBy(() -> record.addCount("Size", 1, MetricUnit.SECONDS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Size");
        assertThat(record.count("Size")).isEqualTo(1);
    }

    @Test
    void samplesMustBePositive() {
        var record = MetricsRecord.open(sink);
        assertThatThrownBy(() -> record.addCount("A", 1, MetricUnit.ONE, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> record.addTimeNanos("A", 1, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(record.metrics()).isEmpty();
    }

    @Test
    void aSumIsNeverKeptWithoutItsSamples() {
        var record = MetricsRecord.open(sink);
        // One large batch keeps its mean: 33,554,432 samples whose mean is 1.
        record.addLevel("Depth", 33_554_432, MetricUnit.ONE, 33_554_432);
        var depth = record.find(Metric.Level.class, "Depth");
        assertThat(depth.samples()).isEqualTo(33_554_432);
        assertThat(depth.sum() / depth.samples()).isEqualTo(1.0);

        // An entry holds up to Integer.MAX_VALUE samples.
        record.addCount("Many", 10, MetricUnit.ONE, Integer.MAX_VALUE - 1);
        record.addCount("Many", 1);
        assertThat(record.find(Metric.Count.class, "Many"))
                .isEqualTo(new Metric.Count("Many", 11, Integer.MAX_VALUE, MetricUnit.ONE));
        // One more is refused, and neither the sum nor the samples change.
        assertThatThrownBy(() -> record.addCount("Many", 5)).isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> record.addCount("Many", 5, MetricUnit.ONE, Integer.MAX_VALUE))
                .isInstanceOf(ArithmeticException.class);
        assertThat(record.find(Metric.Count.class, "Many"))
                .isEqualTo(new Metric.Count("Many", 11, Integer.MAX_VALUE, MetricUnit.ONE));
    }

    @Test
    void timesAreExactNanoseconds() {
        var record = MetricsRecord.open(sink);
        // Beyond what a double can count in ones.
        long large = 9_007_199_254_740_993L;
        record.addTimeNanos("Long", large);
        record.addTimeNanos("Long", 2);
        record.addTimeNanos("Negative", -5);
        assertThat(record.time("Long")).isEqualTo(Duration.ofNanos(large + 2));
        assertThat(record.time("Negative")).isEqualTo(Duration.ofNanos(-5));

        record.addTimeNanos("Full", Long.MAX_VALUE);
        assertThatThrownBy(() -> record.addTimeNanos("Full", 1)).isInstanceOf(ArithmeticException.class);
        assertThat(record.find(Metric.Time.class, "Full"))
                .isEqualTo(new Metric.Time("Full", Duration.ofNanos(Long.MAX_VALUE), 1, MetricUnit.NANOSECONDS));

        var seen = new ArrayList<Long>();
        record.forEach(new MetricsVisitor() {
            @Override
            public void time(String name, long totalNanos, int samples, MetricUnit firstUnit) {
                seen.add(totalNanos);
            }
        });
        assertThat(seen).containsExactly(large + 2, -5L, Long.MAX_VALUE);
    }

    @Test
    void countsAndLevelsAreDoubles() {
        var record = MetricsRecord.open(sink);
        record.addCount("Fraction", 0.25);
        record.addCount("Fraction", 0.5);
        record.addCount("Negative", -3);
        record.addLevel("NotANumber", Double.NaN);
        record.addLevel("Infinite", Double.POSITIVE_INFINITY);

        assertThat(record.count("Fraction")).isEqualTo(0.75);
        assertThat(record.count("Negative")).isEqualTo(-3);
        assertThat(record.find(Metric.Level.class, "NotANumber").sum()).isNaN();
        assertThat(record.find(Metric.Level.class, "Infinite").sum()).isEqualTo(Double.POSITIVE_INFINITY);
    }

    @Test
    void aClosedRecordLooksAtNothing() {
        var record = MetricsRecord.open(sink);
        record.close();
        var rendered = new AtomicInteger();
        var value = new Object() {
            @Override
            public String toString() {
                rendered.incrementAndGet();
                throw new IllegalStateException("must not be asked");
            }
        };

        // None of these is validated, converted or timed: the record is over.
        record.addCount(null, 1, null);
        record.addCount("A", 1, MetricUnit.ONE, -1);
        record.addLevel(null, 1, null, 0);
        record.addTime("A", null);
        record.addTimeNanos((String) null, 1, 0);
        record.addProperty((String) null, value);
        record.addProperty("P", value);
        synchronized (record) {
            record.addProperty("P", value);
            record.close();
        }
        assertThat(record.startTimer((String) null)).isSameAs(MetricsRecord.disabled().startTimer("x"));

        assertThat(rendered).hasValue(0);
        assertThat(record.metrics()).isEmpty();
        assertThat(delivered).containsExactly(record);
    }

    @Test
    void anOpenRecordChecksItsArguments() {
        var record = MetricsRecord.open(sink);
        assertThatThrownBy(() -> record.addCount((String) null, 1)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> record.addCount("A", 1, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> record.addTime("A", null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> record.addProperty((String) null, "v")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> record.startTimer((String) null)).isInstanceOf(NullPointerException.class);
        assertThat(record.metrics()).isEmpty();
    }

    @Test
    void theLastPropertyWinsAndNullIsIgnored() {
        var record = MetricsRecord.open(sink);
        record.addProperty("Tier", "gold");
        record.addProperty("Tier", null);
        assertThat(record.property("Tier")).isEqualTo("gold");
        record.addProperty("Tier", "silver");
        record.addProperty("Missing", null);

        assertThat(record.property("Tier")).isEqualTo("silver");
        assertThat(record.metrics()).containsExactly(new Metric.Property("Tier", "silver"));
    }

    @Test
    void boxedPrimitivesAreRenderedWhenReadAndOtherValuesWhenAdded() {
        var record = MetricsRecord.open(sink);
        var rendered = new AtomicInteger();
        var custom = new Object() {
            @Override
            public String toString() {
                return "custom-" + rendered.incrementAndGet();
            }
        };
        record.addProperty("Custom", custom);
        record.addProperty("Number", 42);
        record.addProperty("Long", 42L);
        record.addProperty("Double", 1.5);
        record.addProperty("Flag", true);
        record.addProperty("Char", 'c');
        record.addProperty("Unit", MetricUnit.BYTES);

        assertThat(rendered).hasValue(1);
        assertThat(record.property("Custom")).isEqualTo("custom-1");
        assertThat(record.property("Custom")).isEqualTo("custom-1");
        assertThat(record.property("Number")).isEqualTo("42");
        assertThat(record.property("Long")).isEqualTo("42");
        assertThat(record.property("Double")).isEqualTo("1.5");
        assertThat(record.property("Flag")).isEqualTo("true");
        assertThat(record.property("Char")).isEqualTo("c");
        assertThat(record.property("Unit")).isEqualTo("BYTES");
    }

    @Test
    void addressesAreRenderedWhenAddedAndNeverUnderTheMonitor() throws Exception {
        var record = MetricsRecord.open(sink);
        var rendered = new AtomicInteger();
        // A path of the application's own, on the default file system: its toString is application code.
        Path real = Path.of("/tmp/metrics.sock");
        var path = (Path) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {Path.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("toString")) {
                        return "application-path-" + rendered.incrementAndGet();
                    }
                    return method.invoke(real, args);
                });
        var unix = UnixDomainSocketAddress.of(path);
        var ip = InetAddress.getByAddress(new byte[] {10, 0, 0, 1});
        var socket = new InetSocketAddress(ip, 443);

        record.addProperty("Unix", unix);
        record.addProperty("Ip", ip);
        record.addProperty("Socket", socket);
        assertThat(rendered).hasValue(1);
        synchronized (record) {
            assertThatThrownBy(() -> record.addProperty("Unix", unix)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> record.addProperty("Ip", ip)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> record.addProperty("Socket", socket)).isInstanceOf(IllegalStateException.class);
        }
        record.close();

        assertThat(record.property("Unix")).isEqualTo("application-path-1");
        assertThat(record.property("Ip")).contains("10.0.0.1");
        assertThat(record.property("Socket")).contains("10.0.0.1").contains("443");
        assertThat(rendered).hasValue(1);
    }

    enum Renamed {
        VALUE {
            @Override
            public String toString() {
                return "renamed-" + RENDERED.incrementAndGet();
            }
        }
    }

    private static final AtomicInteger RENDERED = new AtomicInteger();

    @Test
    void valuesThatCouldRunApplicationCodeOrChangeAreRenderedWhenAdded() {
        var record = MetricsRecord.open(sink);
        int before = RENDERED.get();
        var counter = new AtomicInteger(1);
        var number = new Number() {
            @Override
            public int intValue() {
                return 7;
            }

            @Override
            public long longValue() {
                return 7;
            }

            @Override
            public float floatValue() {
                return 7;
            }

            @Override
            public double doubleValue() {
                return 7;
            }

            @Override
            public String toString() {
                return "custom-number-" + RENDERED.incrementAndGet();
            }
        };
        var address = new SocketAddress() {
            @Override
            public String toString() {
                return "custom-address-" + RENDERED.incrementAndGet();
            }
        };
        var subclass = new InetSocketAddress("127.0.0.1", 1) {
            @Override
            public String toString() {
                return "subclass-" + RENDERED.incrementAndGet();
            }
        };
        record.addProperty("Enum", Renamed.VALUE);
        record.addProperty("Number", number);
        record.addProperty("Address", address);
        record.addProperty("Subclass", subclass);
        record.addProperty("Counter", counter);
        assertThat(RENDERED.get() - before).isEqualTo(4);

        counter.set(99);
        record.close();
        assertThat(record.property("Counter")).isEqualTo("1");
        assertThat(record.property("Enum")).startsWith("renamed-");
        assertThat(record.property("Number")).startsWith("custom-number-");
        assertThat(record.property("Address")).startsWith("custom-address-");
        assertThat(record.property("Subclass")).startsWith("subclass-");
        assertThat(RENDERED.get() - before).isEqualTo(4);
    }

    @Test
    void applicationCodeIsNeverRunWithTheMonitorHeld() {
        var record = MetricsRecord.open(sink);
        record.addCount("A", 1);
        synchronized (record) {
            // Lazy classes and numbers may be batched.
            record.addProperty("Text", "text");
            record.addProperty("Port", 8080);
            assertThatThrownBy(() -> record.addProperty("Enum", MetricUnit.BYTES))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> record.forEach(new MetricsVisitor() {}))
                    .isInstanceOf(IllegalStateException.class);
        }
        record.close();
        synchronized (record) {
            // A closed record is not checked when it is visited: the rule still holds, and is the caller's.
            // Already closed: nothing would be delivered, nothing to reject.
            record.close();
            record.addProperty("Enum", "dropped");
        }
        assertThat(record.property("Enum")).isNull();
        assertThat(record.property("Port")).isEqualTo("8080");

        // A record on loan: close() is a no-op before anything is checked.
        var lent = MetricsRecord.open(sink, this);
        synchronized (lent) {
            lent.close();
            assertThatThrownBy(() -> lent.close(this)).isInstanceOf(IllegalStateException.class);
        }
        lent.close(this);
        assertThat(delivered).containsExactly(record, lent);
    }

    @Test
    void simultaneousFirstReadsOfALazyValueAgree() throws Exception {
        for (int round = 0; round < 100; round++) {
            var record = MetricsRecord.open(sink);
            record.addProperty("Address", 3232235521L);
            record.addProperty("Port", 8080);
            record.close();
            var results = new CopyOnWriteArrayList<String>();
            var start = new CountDownLatch(1);
            var readers = new ArrayList<Thread>();
            Runnable[] reads = {
                    () -> results.add(record.property("Address")),
                    () -> results.add(((Metric.Property) record.metrics().get(0)).value()),
                    () -> record.forEach(new MetricsVisitor() {
                        @Override
                        public void property(String name, String value) {
                            if (name.equals("Address")) {
                                results.add(value);
                            }
                        }
                    })
            };
            for (var read : reads) {
                readers.add(Thread.startVirtualThread(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        return;
                    }
                    read.run();
                }));
            }
            start.countDown();
            for (var reader : readers) {
                reader.join();
            }
            assertThat(results).hasSize(3).containsOnly("3232235521");
            assertThat(record.property("Port")).isEqualTo("8080");
        }
    }

    @Test
    void aValueWhoseTextFailsFailsTheCallerAndLeavesTheRecordUsable() {
        var record = MetricsRecord.open(sink);
        var broken = new Object() {
            @Override
            public String toString() {
                throw new IllegalStateException("no text");
            }
        };

        assertThatThrownBy(() -> record.addProperty("Broken", broken)).hasMessage("no text");
        record.addProperty("Fine", "yes");
        record.close();
        assertThat(delivered).containsExactly(record);
        assertThat(record.property("Broken")).isNull();
        assertThat(record.property("Fine")).isEqualTo("yes");
    }

    @Test
    void growsPastItsInitialCapacity() {
        var record = MetricsRecord.open(sink);
        for (int i = 0; i < 200; i++) {
            record.addCount("Count" + i, i);
            record.addProperty("Property" + i, "v" + i);
        }
        for (int i = 0; i < 200; i++) {
            record.addCount("Count" + i, 1);
        }

        assertThat(record.metrics()).hasSize(400);
        for (int i = 0; i < 200; i++) {
            assertThat(record.count("Count" + i)).isEqualTo(i + 1);
            assertThat(record.property("Property" + i)).isEqualTo("v" + i);
        }
    }

    @Test
    void namesWithTheSameHashAreDifferentEntries() {
        // "Aa" and "BB" have the same hash code.
        assertThat("Aa".hashCode()).isEqualTo("BB".hashCode());
        var record = MetricsRecord.open(sink);
        record.addCount("Aa", 1);
        record.addCount("BB", 2);

        assertThat(record.count("Aa")).isEqualTo(1);
        assertThat(record.count("BB")).isEqualTo(2);
    }

    @Test
    void closeDeliversOnceAndLaterWritesAreDropped() {
        var record = MetricsRecord.open(sink);
        assertThat(record.isEnabled()).isTrue();
        assertThat(record.isOpen()).isTrue();
        record.addCount("Before", 1);
        record.close();
        record.close();

        assertThat(record.isOpen()).isFalse();
        record.addCount("Before", 1);
        record.addCount("After", 1);
        record.addTimeNanos("After", 1);
        record.addLevel("After", 1);
        record.addProperty("After", "x");
        try (var timer = record.startTimer("After")) {
            assertThat(timer).isNotNull();
        }

        assertThat(delivered).containsExactly(record);
        assertThat(record.metrics()).containsExactly(new Metric.Count("Before", 1, 1, MetricUnit.ONE));
        Duration duration = record.duration();
        assertThat(duration).isPositive();
        assertThat(record.duration()).isEqualTo(duration);
    }

    @Test
    void racingClosesDeliverOnce() throws Exception {
        for (int round = 0; round < 200; round++) {
            var deliveries = new AtomicInteger();
            var record = MetricsRecord.open(r -> deliveries.incrementAndGet());
            var start = new CountDownLatch(1);
            var threads = new ArrayList<Thread>();
            for (int i = 0; i < 4; i++) {
                threads.add(Thread.startVirtualThread(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        return;
                    }
                    record.close();
                }));
            }
            start.countDown();
            for (var thread : threads) {
                thread.join();
            }
            assertThat(deliveries).hasValue(1);
        }
    }

    @Test
    void aKeyedRecordIsClosedOnlyWithItsKey() {
        var key = new Object();
        var record = MetricsRecord.open(sink, key);
        try (var lent = record) {
            lent.addCount("A", 1);
        }
        record.close(new Object());
        record.close(null);

        assertThat(record.isOpen()).isTrue();
        assertThat(delivered).isEmpty();
        record.addCount("A", 1);

        record.close(key);
        record.close(key);
        assertThat(delivered).containsExactly(record);
        assertThat(record.count("A")).isEqualTo(2);
    }

    @Test
    void aKeyIsComparedByIdentity() {
        var key = new String("key");
        var record = MetricsRecord.open(sink, key);
        record.close(new String("key"));
        assertThat(record.isOpen()).isTrue();
        record.close(key);
        assertThat(delivered).containsExactly(record);
    }

    @Test
    void theOwnerClosesOnceWhileBorrowersWriteCloseAndTime() throws Exception {
        for (int round = 0; round < 100; round++) {
            var deliveries = new AtomicInteger();
            var atDelivery = new ArrayList<List<Metric>>();
            var key = new Object();
            var record = MetricsRecord.open(r -> {
                deliveries.incrementAndGet();
                atDelivery.add(r.metrics());
            }, key);
            var start = new CountDownLatch(1);
            var threads = new ArrayList<Thread>();
            Runnable[] actions = {
                    () -> record.close(key),
                    () -> record.close(key),
                    record::close,
                    () -> record.close(new Object()),
                    () -> {
                        for (int i = 0; i < 500; i++) {
                            record.addCount("Writes", 1);
                            record.addProperty("Last", i);
                        }
                    },
                    () -> {
                        for (int i = 0; i < 200; i++) {
                            try (var timer = record.startTimer("Timed")) {
                                record.addLevel("Depth", i);
                            }
                        }
                    }
            };
            for (var action : actions) {
                threads.add(Thread.startVirtualThread(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        return;
                    }
                    action.run();
                }));
            }
            start.countDown();
            for (var thread : threads) {
                thread.join();
            }
            assertThat(deliveries).hasValue(1);
            assertThat(record.isOpen()).isFalse();
            // What the sink was given is what the record still holds.
            assertThat(record.metrics()).isEqualTo(atDelivery.get(0));
        }
    }

    @Test
    void aVisitorOfAnOpenRecordSeesTheMomentItStarted() throws Exception {
        var record = MetricsRecord.open(sink);
        record.addCount("Gate", 1);
        // A number is turned into text when it is first read: here, by the visitor, after it has been replaced.
        record.addProperty("Number", 1);
        var visiting = new CountDownLatch(1);
        var changed = new CountDownLatch(1);
        var seen = new ArrayList<String>();
        var visitor = Thread.startVirtualThread(() -> record.forEach(new MetricsVisitor() {
            @Override
            public void count(String name, double sum, int samples, MetricUnit unit) {
                // The first entry. Hold the walk here, before the property is rendered, while another thread
                // changes the record.
                visiting.countDown();
                try {
                    changed.await();
                } catch (InterruptedException e) {
                    return;
                }
                seen.add(name + "=" + sum);
            }

            @Override
            public void property(String name, String value) {
                seen.add(name + "=" + value);
            }
        }));
        assertThat(visiting.await(5, TimeUnit.SECONDS)).isTrue();
        // Not blocked by the visitor, which holds no monitor.
        record.addProperty("Number", 2);
        record.addCount("Gate", 10);
        record.addCount("New", 1);
        changed.countDown();
        visitor.join();

        // The visitor saw the record as it was when the walk began, and rendered the old number only then.
        assertThat(seen).containsExactly("Gate=1.0", "Number=1");
        // Its rendering went into its own copy: the newer value is still the record's.
        assertThat(record.property("Number")).isEqualTo("2");
        assertThat(record.count("Gate")).isEqualTo(11);
        assertThat(record.count("New")).isEqualTo(1);
    }

    @Test
    void aKeyDoesNotCloseARecordOpenedWithoutOne() {
        var record = MetricsRecord.open(sink);
        record.close(new Object());
        assertThat(record.isOpen()).isTrue();
    }

    @Test
    void closingWhileHoldingTheMonitorIsRejectedBeforeTheSinkRuns() {
        var record = MetricsRecord.open(sink);
        synchronized (record) {
            record.addCount("Batched", 1);
            record.addCount("Batched", 1);
            assertThatThrownBy(record::close).isInstanceOf(IllegalStateException.class);
        }
        assertThat(delivered).isEmpty();
        assertThat(record.isOpen()).isTrue();

        record.close();
        assertThat(delivered).containsExactly(record);
        assertThat(record.count("Batched")).isEqualTo(2);
    }

    @Test
    void theSinkAndVisitorsRunWithoutTheMonitor() {
        var held = new ArrayList<Boolean>();
        var record = MetricsRecord.open(r -> held.add(Thread.holdsLock(r)));
        record.addCount("A", 1);
        record.addProperty("P", "v");
        MetricsVisitor visitor = new MetricsVisitor() {
            @Override
            public void count(String name, double sum, int samples, MetricUnit unit) {
                held.add(Thread.holdsLock(record));
                // Re-entering an open record from a visitor is allowed and does not change what is visited.
                record.addCount("FromVisitor", 1);
            }

            @Override
            public void property(String name, String value) {
                held.add(Thread.holdsLock(record));
            }
        };
        record.forEach(visitor);
        record.close();
        record.forEach(visitor);

        assertThat(held).containsOnly(false).hasSize(6);
        assertThat(record.count("FromVisitor")).isEqualTo(1);
    }

    @Test
    void aSinkThatThrowsThrowsFromCloseOnce() {
        var record = MetricsRecord.open(r -> {
            throw new IllegalStateException("sink");
        });
        assertThatThrownBy(record::close).hasMessage("sink");
        record.close();
        assertThat(record.isOpen()).isFalse();
    }

    @Test
    void aUnitOfWorkOfItsOwnIsARecordWithAParent() {
        var root = MetricsRecord.open(sink, this);
        root.addProperty("RequestId", "r-1");
        var first = root.newUnitOfWork();
        var nested = first.newUnitOfWork();
        first.addCount("Calls", 1);
        nested.close();
        first.close();

        assertThat(delivered).containsExactly(nested, first);
        assertThat(nested.parent()).isSameAs(first);
        assertThat(first.parent()).isSameAs(root);
        assertThat(root.parent()).isNull();
        assertThat(nested.root()).isSameAs(root);
        assertThat(first.root()).isSameAs(root);
        assertThat(root.root()).isSameAs(root);
        assertThat(nested.root().property("RequestId")).isEqualTo("r-1");
        assertThat(first.parent().property("RequestId")).isEqualTo("r-1");
        assertThat(root.metrics()).containsExactly(new Metric.Property("RequestId", "r-1"));

        var late = root.newUnitOfWork();
        root.close(this);
        late.addCount("AfterParent", 1);
        var afterClose = root.newUnitOfWork();
        afterClose.close();
        late.close();

        assertThat(delivered).containsExactly(nested, first, root, afterClose, late);
        assertThat(late.count("AfterParent")).isEqualTo(1);
    }

    @Test
    void aTimerAddsItsTimeOnce() throws Exception {
        var record = MetricsRecord.open(sink);
        var timer = record.startTimer("Work");
        Thread.sleep(2);
        timer.close();
        timer.close();

        assertThat(record.find(Metric.Time.class, "Work").samples()).isEqualTo(1);
        assertThat(record.time("Work")).isGreaterThanOrEqualTo(Duration.ofMillis(1));
    }

    @Test
    void manyThreadsMayWriteToOneRecord() throws Exception {
        var record = MetricsRecord.open(sink);
        int threads = 8;
        int writes = 5_000;
        var workers = new ArrayList<Thread>();
        for (int t = 0; t < threads; t++) {
            int id = t;
            workers.add(Thread.startVirtualThread(() -> {
                for (int i = 0; i < writes; i++) {
                    record.addCount("Shared", 1);
                    record.addTimeNanos("SharedTime", 2);
                    record.addCount("Own" + id + "-" + (i % 50), 1);
                    record.addProperty("Last", "thread-" + id);
                }
            }));
        }
        for (var worker : workers) {
            worker.join();
        }
        record.close();

        assertThat(record.count("Shared")).isEqualTo(threads * writes);
        assertThat(record.find(Metric.Count.class, "Shared").samples()).isEqualTo(threads * writes);
        assertThat(record.time("SharedTime")).isEqualTo(Duration.ofNanos(2L * threads * writes));
        for (int t = 0; t < threads; t++) {
            for (int i = 0; i < 50; i++) {
                assertThat(record.count("Own" + t + "-" + i)).isEqualTo(writes / 50);
            }
        }
        assertThat(record.property("Last")).startsWith("thread-");
    }

    @Test
    void writersRacingWithCloseNeverChangeADeliveredRecord() throws Exception {
        for (int round = 0; round < 50; round++) {
            var seen = new ArrayList<List<Metric>>();
            var record = MetricsRecord.open(r -> seen.add(r.metrics()));
            var writer = Thread.startVirtualThread(() -> {
                for (int i = 0; i < 2_000; i++) {
                    record.addCount("N" + (i % 40), 1);
                }
            });
            record.close();
            writer.join();
            assertThat(record.metrics()).isEqualTo(seen.get(0));
        }
    }

    @Test
    void theVisitorSeesEveryEntryInOrder() {
        var record = MetricsRecord.open(sink);
        record.addProperty("Operation", "GetMenu");
        record.addCount("Fault", 0);
        record.addTimeNanos("Time", 1_500);
        record.addLevel("Depth", 3, MetricUnit.ONE);
        record.close();

        var seen = new ArrayList<String>();
        record.forEach(new MetricsVisitor() {
            @Override
            public void count(String name, double sum, int samples, MetricUnit unit) {
                seen.add("count " + name + " " + sum + " " + samples + " " + unit);
            }

            @Override
            public void time(String name, long totalNanos, int samples, MetricUnit firstUnit) {
                seen.add("time " + name + " " + totalNanos + " " + samples);
            }

            @Override
            public void level(String name, double sum, int samples, MetricUnit unit) {
                seen.add("level " + name + " " + sum + " " + samples + " " + unit);
            }

            @Override
            public void property(String name, String value) {
                seen.add("property " + name + " " + value);
            }
        });

        assertThat(seen).containsExactly(
                "property Operation GetMenu",
                "count Fault 0.0 1 ONE",
                "time Time 1500 1",
                "level Depth 3.0 1 ONE");
        assertThat(record.toString()).contains("closed", "Operation=GetMenu", "Time=1500ns", "Fault=0.0");
    }

    @Test
    void theDisabledRecordRecordsNothing() {
        var disabled = MetricsRecord.disabled();
        assertThat(disabled).isSameAs(MetricsRecord.disabled());
        assertThat(disabled.isEnabled()).isFalse();
        assertThat(disabled.isOpen()).isFalse();
        disabled.addCount("A", 1);
        disabled.addProperty("P", "v");
        // Arguments are not looked at.
        disabled.addCount(null, 1, null);
        disabled.addProperty((String) null, new Object());
        try (var timer = disabled.startTimer("T")) {
            assertThat(timer).isSameAs(disabled.startTimer((String) null));
        }
        assertThat(disabled.newChild()).isSameAs(disabled);
        disabled.close();
        disabled.close(this);

        assertThat(disabled.metrics()).isEmpty();
        assertThat(disabled.count("A")).isZero();
        assertThat(disabled.property("P")).isNull();
        assertThat(disabled.time("T")).isNull();
        assertThat(disabled.find(Metric.Count.class, "A")).isNull();
        assertThat(disabled.duration()).isZero();
        assertThat(disabled.parent()).isNull();
        assertThat(disabled.root()).isSameAs(disabled);
        disabled.forEach(new MetricsVisitor() {});
        assertThat(disabled.toString()).contains("disabled");
    }

    @Test
    void theDisabledRecordAllocatesNothing() {
        var bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        var record = MetricsRecord.disabled();
        long thread = Thread.currentThread().threadId();
        long allocated = Long.MAX_VALUE;
        // Compiled code allocates nothing; take the best of several rounds so that the interpreter's and the
        // compiler's own allocations during warm-up do not count.
        for (int round = 0; round < 20 && allocated != 0; round++) {
            long before = bean.getThreadAllocatedBytes(thread);
            for (int i = 0; i < 20_000; i++) {
                useEveryWrite(record, i);
            }
            allocated = bean.getThreadAllocatedBytes(thread) - before;
        }
        assertThat(allocated).isZero();
    }

    private static final Duration ZERO = Duration.ofMillis(1);

    private static void useEveryWrite(MetricsRecord record, int i) {
        record.addCount("Count", i);
        record.addCount("Bytes", i, MetricUnit.BYTES);
        record.addCount("Bytes", i, MetricUnit.BYTES, 2);
        record.addTime("Time", ZERO);
        record.addTimeNanos("Time", i);
        record.addTimeNanos("Time", i, 2);
        record.addLevel("Level", i);
        record.addLevel("Level", i, MetricUnit.PERCENT);
        record.addLevel("Level", i, MetricUnit.PERCENT, 2);
        record.addProperty("Property", "value");
        try (var timer = record.startTimer("Timer")) {
            record.isOpen();
        }
        try (var child = record.newChild()) {
            child.addCount("Child", 1);
        }
        record.close();
    }
}
