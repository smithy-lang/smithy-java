/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.metrics.LevelKey;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsTimer;
import software.amazon.smithy.java.metrics.MetricsWriter;
import software.amazon.smithy.java.metrics.PropertyKey;
import software.amazon.smithy.java.metrics.TimeKey;

/**
 * What the guard promises each side: to the application, the contract of {@link MetricsWriter} whatever is behind
 * it; to the writer behind it, that it is called by one thread at a time, never from inside one of its own calls,
 * never after its close, and closed once.
 */
class GuardedWriterTest {

    private static final CountKey ITEMS = CountKey.of("GuardItems");
    private static final CountKey PAYLOAD = CountKey.of("GuardPayload", MetricUnit.BYTES);
    private static final TimeKey INVENTORY = TimeKey.of("GuardInventory");
    private static final LevelKey QUEUE = LevelKey.of("GuardQueue", MetricUnit.PERCENT);
    private static final PropertyKey TIER = PropertyKey.of("GuardTier");

    /** What the guard reported, in place of the log. */
    private final List<String> reports = new CopyOnWriteArrayList<>();

    @BeforeEach
    void captureReports() {
        GuardedWriter.reporter = (message, unit, failure) -> reports.add(message + " | " + failure);
    }

    @AfterEach
    void restoreReporter() {
        GuardedWriter.reporter = GuardedWriter.LOGGING;
    }

    /**
     * A writer as a factory may make one: no lock, no memory of having been closed. It notes every way in which
     * it is misused, and can be told to do something from inside a call.
     */
    static class Unit implements MetricsWriter {
        final List<String> calls = new CopyOnWriteArrayList<>();
        final AtomicInteger inside = new AtomicInteger();
        final AtomicInteger overlaps = new AtomicInteger();
        final AtomicInteger afterClose = new AtomicInteger();
        final AtomicInteger closes = new AtomicInteger();
        final AtomicInteger closedInsideACall = new AtomicInteger();
        final AtomicInteger writes = new AtomicInteger();
        volatile boolean enabled = true;
        /** Run inside every write, {@code newChild} and {@code unwrap}. */
        volatile Runnable during = () -> {};
        volatile RuntimeException fail;
        volatile RuntimeException failClose;
        volatile CountDownLatch entered;
        volatile CountDownLatch release;
        /** What {@code newChild()} returns; made when first asked for. */
        volatile Unit child;
        volatile boolean nullChild;

        Unit child() {
            Unit child = this.child;
            if (child == null) {
                child = new Unit();
                this.child = child;
            }
            return child;
        }

        void call(String what) {
            if (closes.get() != 0) {
                afterClose.incrementAndGet();
            }
            if (inside.incrementAndGet() != 1) {
                overlaps.incrementAndGet();
            }
            try {
                calls.add(what);
                CountDownLatch entered = this.entered;
                if (entered != null) {
                    entered.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                }
                during.run();
                if (fail != null) {
                    throw fail;
                }
            } finally {
                inside.decrementAndGet();
            }
        }

        @Override
        public boolean isEnabled() {
            return enabled;
        }

        @Override
        public void addCount(String name, double sum, MetricUnit unit, int samples) {
            call("count " + name + " " + sum + " " + unit + " x" + samples);
            writes.incrementAndGet();
        }

        @Override
        public void addTimeNanos(String name, long totalNanos, int samples) {
            call("time " + name + " x" + samples);
        }

        @Override
        public void addLevel(String name, double sum, MetricUnit unit, int samples) {
            call("level " + name + " " + sum + " " + unit + " x" + samples);
        }

        @Override
        public void addProperty(String name, Object value) {
            call("property " + name + " " + value + " " + value.getClass().getSimpleName());
        }

        @Override
        public MetricsWriter newChild() {
            call("newChild");
            if (nullChild) {
                return null;
            }
            return child();
        }

        @Override
        public void close() {
            if (inside.get() != 0) {
                closedInsideACall.incrementAndGet();
            }
            closes.incrementAndGet();
            calls.add("close");
            if (failClose != null) {
                throw failClose;
            }
        }

        @Override
        public <T> T unwrap(Class<T> type) {
            call("unwrap " + type.getSimpleName());
            return type == String.class ? type.cast("underneath") : null;
        }

        void assertUsedProperly() {
            assertThat(overlaps).as("calls that overlapped").hasValue(0);
            assertThat(afterClose).as("calls after close").hasValue(0);
            assertThat(closedInsideACall).as("closes from inside a call").hasValue(0);
            assertThat(closes.get()).as("closes").isLessThanOrEqualTo(1);
        }
    }

    private static GuardedWriter loaned(Unit unit) {
        return GuardedWriter.adopt(unit, false);
    }

    private static GuardedWriter owned(Unit unit) {
        return GuardedWriter.adopt(unit, true);
    }

    // ---- forwarding

    @Test
    void everyWriteReachesTheUnitThroughTheSameMethod() {
        // A unit that says which of its methods was called, the defaults included.
        var seen = new ArrayList<String>();
        var unit = new Unit() {
            @Override
            public void addCount(String name, double value) {
                seen.add("addCount(String, double)");
            }

            @Override
            public void addCount(String name, double value, MetricUnit unit) {
                seen.add("addCount(String, double, MetricUnit)");
            }

            @Override
            public void addCount(String name, double sum, MetricUnit unit, int samples) {
                seen.add("addCount(String, double, MetricUnit, int)");
            }

            @Override
            public void addCount(CountKey key, double value) {
                seen.add("addCount(CountKey, double)");
            }

            @Override
            public void addCount(CountKey key, double sum, int samples) {
                seen.add("addCount(CountKey, double, int)");
            }

            @Override
            public void addTime(String name, Duration time) {
                seen.add("addTime(String, Duration)");
            }

            @Override
            public void addTimeNanos(String name, long nanos) {
                seen.add("addTimeNanos(String, long)");
            }

            @Override
            public void addTimeNanos(String name, long totalNanos, int samples) {
                seen.add("addTimeNanos(String, long, int)");
            }

            @Override
            public void addTime(TimeKey key, Duration time) {
                seen.add("addTime(TimeKey, Duration)");
            }

            @Override
            public void addTimeNanos(TimeKey key, long nanos) {
                seen.add("addTimeNanos(TimeKey, long)");
            }

            @Override
            public void addTimeNanos(TimeKey key, long totalNanos, int samples) {
                seen.add("addTimeNanos(TimeKey, long, int)");
            }

            @Override
            public void addLevel(String name, double value) {
                seen.add("addLevel(String, double)");
            }

            @Override
            public void addLevel(String name, double value, MetricUnit unit) {
                seen.add("addLevel(String, double, MetricUnit)");
            }

            @Override
            public void addLevel(String name, double sum, MetricUnit unit, int samples) {
                seen.add("addLevel(String, double, MetricUnit, int)");
            }

            @Override
            public void addLevel(LevelKey key, double value) {
                seen.add("addLevel(LevelKey, double)");
            }

            @Override
            public void addLevel(LevelKey key, double sum, int samples) {
                seen.add("addLevel(LevelKey, double, int)");
            }

            @Override
            public void addProperty(String name, Object value) {
                seen.add("addProperty(String, Object)");
            }

            @Override
            public void addProperty(PropertyKey key, Object value) {
                seen.add("addProperty(PropertyKey, Object)");
            }

            @Override
            public MetricsTimer startTimer(String name) {
                throw new AssertionError("The unit is not asked for a timer");
            }

            @Override
            public MetricsTimer startTimer(TimeKey key) {
                throw new AssertionError("The unit is not asked for a timer");
            }
        };
        MetricsWriter writer = loaned(unit);

        writer.addCount("A", 1);
        writer.addCount("A", 1, MetricUnit.BYTES);
        writer.addCount("A", 1, MetricUnit.BYTES, 2);
        writer.addCount(ITEMS, 1);
        writer.addCount(PAYLOAD, 1, 2);
        writer.addTime("B", Duration.ofMillis(1));
        writer.addTimeNanos("B", 1);
        writer.addTimeNanos("B", 1, 2);
        writer.addTime(INVENTORY, Duration.ofMillis(1));
        writer.addTimeNanos(INVENTORY, 1);
        writer.addTimeNanos(INVENTORY, 1, 2);
        writer.addLevel("C", 1);
        writer.addLevel("C", 1, MetricUnit.PERCENT);
        writer.addLevel("C", 1, MetricUnit.PERCENT, 2);
        writer.addLevel(QUEUE, 1);
        writer.addLevel(QUEUE, 1, 2);
        writer.addProperty("D", "text");
        writer.addProperty(TIER, "text");

        assertThat(seen).containsExactly(
                "addCount(String, double)",
                "addCount(String, double, MetricUnit)",
                "addCount(String, double, MetricUnit, int)",
                "addCount(CountKey, double)",
                "addCount(CountKey, double, int)",
                "addTime(String, Duration)",
                "addTimeNanos(String, long)",
                "addTimeNanos(String, long, int)",
                "addTime(TimeKey, Duration)",
                "addTimeNanos(TimeKey, long)",
                "addTimeNanos(TimeKey, long, int)",
                "addLevel(String, double)",
                "addLevel(String, double, MetricUnit)",
                "addLevel(String, double, MetricUnit, int)",
                "addLevel(LevelKey, double)",
                "addLevel(LevelKey, double, int)",
                "addProperty(String, Object)",
                "addProperty(PropertyKey, Object)");
        assertThat(writer.isEnabled()).isTrue();
        assertThat(reports).isEmpty();
    }

    @Test
    void theGuardOverridesEveryMethodOfTheInterface() throws Exception {
        // A default that the guard inherited would look at its arguments before the guard's own test, and would
        // call the guard's methods rather than the unit's.
        for (var method : MetricsWriter.class.getMethods()) {
            if (Modifier.isStatic(method.getModifiers())) {
                continue;
            }
            assertThat(GuardedWriter.class.getMethod(method.getName(), method.getParameterTypes()).getDeclaringClass())
                    .as(method.toString())
                    .isEqualTo(GuardedWriter.class);
        }
    }

    @Test
    void aTimerAddsItsTimeThroughTheGuard() {
        var unit = new Unit();
        var writer = loaned(unit);

        try (var timer = writer.startTimer("Named")) {
            assertThat(unit.calls).isEmpty();
        }
        var byKey = writer.startTimer(INVENTORY);
        byKey.close();
        byKey.close();

        assertThat(unit.calls).containsExactly("time Named x1", "time GuardInventory x1");
    }

    @Test
    void unwrapAsksTheUnit() {
        var unit = new Unit();
        var writer = loaned(unit);
        assertThat(writer.unwrap(String.class)).isEqualTo("underneath");
        assertThat(writer.unwrap(MetricsRecord.class)).isNull();
        // Not the guard, and not the unit unless the unit says so.
        assertThat(writer.unwrap(GuardedWriter.class)).isNull();
        assertThat(writer.unwrap(MetricsWriter.class)).isNull();
        unit.assertUsedProperly();
    }

    // ---- properties

    @Test
    void aPropertyValueReachesTheUnitAsTextOrABoxedPrimitive() {
        var unit = new Unit();
        var writer = loaned(unit);

        writer.addProperty("Text", "gold");
        writer.addProperty("Number", 7);
        writer.addProperty("Flag", true);
        writer.addProperty(TIER, 2.5);
        writer.addProperty("Builder", new StringBuilder("made"));
        writer.addProperty(TIER, MetricUnit.BYTES);
        writer.addProperty("Absent", null);
        writer.addProperty(TIER, null);

        assertThat(unit.calls).containsExactly(
                "property Text gold String",
                "property Number 7 Integer",
                "property Flag true Boolean",
                "property GuardTier 2.5 Double",
                "property Builder made String",
                "property GuardTier BYTES String");
    }

    @Test
    void whatAPropertyValuesToStringThrowsIsTheCallers() {
        var unit = new Unit();
        var writer = loaned(unit);
        Object value = new Object() {
            @Override
            public String toString() {
                throw new IllegalArgumentException("mine");
            }
        };

        assertThatThrownBy(() -> writer.addProperty("Tenant", value)).hasMessage("mine");
        assertThatThrownBy(() -> writer.addProperty(TIER, value)).hasMessage("mine");

        assertThat(unit.calls).isEmpty();
        assertThat(reports).isEmpty();
    }

    @Test
    void aPropertyValueThatWritesToTheSameWriterWhileItIsTurnedIntoTextSimplyWrites() {
        var unit = new Unit();
        var writer = loaned(unit);
        Object value = new Object() {
            @Override
            public String toString() {
                writer.addCount("FromToString", 1);
                return "text";
            }
        };

        writer.addProperty("Tenant", value);

        // No lock is held while the value is turned into text, so this is one write after another.
        assertThat(unit.calls).containsExactly("count FromToString 1.0 ONE x1", "property Tenant text String");
        assertThat(reports).isEmpty();
        unit.assertUsedProperly();
    }

    @Test
    void aPropertyValueThatClosesTheChildItIsWrittenToIsNotWritten() {
        var unit = new Unit();
        var child = owned(unit);
        Object value = new Object() {
            @Override
            public String toString() {
                child.close();
                return "text";
            }
        };

        child.addProperty("Tenant", value);

        assertThat(unit.calls).containsExactly("close");
        unit.assertUsedProperly();
    }

    @Test
    void twoThreadsWhoseValuesWriteToEachOthersWriterDoNotWaitForEachOther() throws Exception {
        var unitA = new Unit();
        var unitB = new Unit();
        var a = loaned(unitA);
        var b = loaned(unitB);
        // Both threads are inside their value's toString before either goes on to write to the other writer.
        var barrier = new CyclicBarrier(2);
        Object toB = new Object() {
            @Override
            public String toString() {
                await(barrier);
                b.addCount("FromA", 1);
                return "a";
            }
        };
        Object toA = new Object() {
            @Override
            public String toString() {
                await(barrier);
                a.addCount("FromB", 1);
                return "b";
            }
        };

        var first = Thread.ofPlatform().start(() -> a.addProperty("P", toB));
        var second = Thread.ofPlatform().start(() -> b.addProperty("P", toA));
        first.join(10_000);
        second.join(10_000);

        assertThat(first.isAlive()).isFalse();
        assertThat(second.isAlive()).isFalse();
        assertThat(unitA.calls).containsExactlyInAnyOrder("count FromB 1.0 ONE x1", "property P a String");
        assertThat(unitB.calls).containsExactlyInAnyOrder("count FromA 1.0 ONE x1", "property P b String");
    }

    // ---- the loan and the end

    @Test
    void closingARequestsWriterDoesNothingAndTheOwnersEndClosesItOnce() {
        var unit = new Unit();
        var writer = loaned(unit);

        writer.close();
        try (MetricsWriter lent = writer) {
            lent.addCount("Items", 1);
        }
        assertThat(writer.isEnded()).isFalse();
        assertThat(unit.calls).containsExactly("count Items 1.0 ONE x1");

        writer.end();
        writer.end();
        writer.close();

        assertThat(writer.isEnded()).isTrue();
        assertThat(unit.closes).hasValue(1);
        unit.assertUsedProperly();
    }

    @Test
    void closingAChildEndsItOnce() {
        var unit = new Unit();
        var child = owned(unit);

        child.addCount("Items", 1);
        child.close();
        child.close();
        child.end();

        assertThat(unit.calls).containsExactly("count Items 1.0 ONE x1", "close");
    }

    @Test
    void onceEndedNothingReachesTheUnitAndNoArgumentIsLookedAt() {
        var unit = new Unit();
        var writer = loaned(unit);
        writer.end();
        Object untouchable = new Object() {
            @Override
            public String toString() {
                throw new AssertionError("looked at");
            }
        };

        writer.addCount("A", 1);
        writer.addCount((String) null, 1, null, -5);
        writer.addCount((CountKey) null, 1);
        writer.addCount((CountKey) null, 1, 0);
        writer.addTime("B", null);
        writer.addTime((TimeKey) null, null);
        writer.addTimeNanos((TimeKey) null, 1);
        writer.addTimeNanos((String) null, 1, 0);
        writer.addLevel((LevelKey) null, 1);
        writer.addLevel((String) null, 1, null);
        writer.addProperty((String) null, untouchable);
        writer.addProperty((PropertyKey) null, untouchable);
        assertThat(writer.startTimer((String) null)).isSameAs(MetricsTimer.none());
        assertThat(writer.startTimer((TimeKey) null)).isSameAs(MetricsTimer.none());
        assertThat(writer.newChild()).isSameAs(MetricsRecord.disabled());
        assertThat(writer.unwrap(String.class)).isNull();
        // It was enabled, and says so still: only the disabled writer is not.
        assertThat(writer.isEnabled()).isTrue();

        assertThat(unit.calls).containsExactly("close");
        assertThat(reports).isEmpty();
        unit.assertUsedProperly();
    }

    @Test
    void aTimerThatOutlivesTheUnitOfWorkAddsNothing() {
        var unit = new Unit();
        var writer = loaned(unit);
        var timer = writer.startTimer(INVENTORY);

        writer.end();
        timer.close();

        assertThat(unit.calls).containsExactly("close");
        unit.assertUsedProperly();
    }

    @Test
    void aWriteUnderWayIsFinishedBeforeTheUnitIsClosed() throws Exception {
        var unit = new Unit();
        var writer = loaned(unit);
        unit.entered = new CountDownLatch(1);
        unit.release = new CountDownLatch(1);
        var release = unit.release;
        var writing = Thread.ofPlatform().start(() -> writer.addCount("Slow", 1));
        var ending = Thread.ofPlatform().unstarted(writer::end);
        try {
            assertThat(unit.entered.await(10, TimeUnit.SECONDS)).isTrue();
            // The write is inside the unit. The request ends on another thread: the end waits for it.
            ending.start();
            awaitBlocked(ending);
            assertThat(unit.closes).hasValue(0);
            assertThat(writer.isEnded()).isFalse();
        } finally {
            unit.entered = null;
            release.countDown();
        }
        writing.join(10_000);
        ending.join(10_000);
        assertThat(writing.isAlive()).isFalse();
        assertThat(ending.isAlive()).isFalse();
        // A write that begins once the end has been made finds the unit of work ended.
        writer.addCount("Late", 1);

        assertThat(unit.calls).containsExactly("count Slow 1.0 ONE x1", "close");
        unit.assertUsedProperly();
    }

    @Test
    void aWriteThatWaitsWhileAnotherIsUnderWayIsMadeAfterIt() throws Exception {
        var unit = new Unit();
        var writer = loaned(unit);
        unit.entered = new CountDownLatch(1);
        unit.release = new CountDownLatch(1);
        var release = unit.release;
        var first = Thread.ofPlatform().start(() -> writer.addCount("First", 1));
        var second = Thread.ofPlatform().unstarted(() -> writer.addCount("Second", 1));
        try {
            assertThat(unit.entered.await(10, TimeUnit.SECONDS)).isTrue();
            second.start();
            awaitBlocked(second);
            assertThat(unit.calls).containsExactly("count First 1.0 ONE x1");
        } finally {
            unit.entered = null;
            release.countDown();
        }
        first.join(10_000);
        second.join(10_000);

        assertThat(unit.calls).containsExactly("count First 1.0 ONE x1", "count Second 1.0 ONE x1");
        assertThat(unit.overlaps).hasValue(0);
    }

    @Test
    void threadsThatWriteWhileTheUnitOfWorkEndsNeverOverlapInTheUnitOrReachItOnceClosed() throws Exception {
        for (int round = 0; round < 200; round++) {
            var unit = new Unit();
            var writer = loaned(unit);
            int threads = 4;
            var barrier = new CyclicBarrier(threads + 1);
            var workers = new Thread[threads];
            for (int i = 0; i < threads; i++) {
                int mine = i;
                workers[i] = Thread.ofPlatform().start(() -> {
                    await(barrier);
                    for (int n = 0; n < 50; n++) {
                        switch ((mine + n) % 4) {
                            case 0 -> writer.addCount(ITEMS, 1);
                            case 1 -> writer.addProperty(TIER, "gold");
                            case 2 -> writer.newChild().close();
                            default -> writer.startTimer(INVENTORY).close();
                        }
                    }
                });
            }
            await(barrier);
            Thread.onSpinWait();
            writer.end();
            for (Thread worker : workers) {
                worker.join(10_000);
            }

            assertThat(unit.closes).hasValue(1);
            unit.assertUsedProperly();
            assertThat(unit.calls.get(unit.calls.size() - 1)).isEqualTo("close");
        }
    }

    @Test
    void theEndFromTwoThreadsClosesTheUnitOnce() throws Exception {
        for (int round = 0; round < 500; round++) {
            var unit = new Unit();
            var writer = owned(unit);
            var barrier = new CyclicBarrier(2);
            var other = Thread.ofPlatform().start(() -> {
                await(barrier);
                writer.close();
            });
            await(barrier);
            writer.end();
            other.join(10_000);
            assertThat(unit.closes).hasValue(1);
        }
    }

    // ---- children

    @Test
    void aChildIsBehindAGuardOfItsOwnThatItsCreatorCloses() {
        var unit = new Unit();
        var writer = loaned(unit);

        MetricsWriter child = writer.newChild();
        assertThat(child).isInstanceOf(GuardedWriter.class).isNotSameAs(writer);
        child.addCount("Calls", 1);
        // A child outlives its parent.
        writer.end();
        child.addCount("Calls", 2);
        MetricsWriter grandchild = child.newChild();
        assertThat(grandchild).isInstanceOf(GuardedWriter.class);
        child.close();
        child.close();
        child.addCount("Late", 1);

        assertThat(unit.calls).containsExactly("newChild", "close");
        assertThat(unit.child().calls).containsExactly(
                "count Calls 1.0 ONE x1",
                "count Calls 2.0 ONE x1",
                "newChild",
                "close");
        unit.assertUsedProperly();
        unit.child().assertUsedProperly();
    }

    @Test
    void aUnitThatCannotMakeAChildGivesTheWriterThatRecordsNothing() {
        var unit = new Unit();
        var writer = loaned(unit);

        unit.nullChild = true;
        assertThat(writer.newChild()).isSameAs(MetricsRecord.disabled());
        unit.nullChild = false;
        unit.fail = new IllegalStateException("no children today");
        assertThat(writer.newChild()).isSameAs(MetricsRecord.disabled());
        unit.fail = null;

        // One report for the unit, for the first of the two.
        assertThat(reports).hasSize(1);
        assertThat(reports.get(0)).contains("newChild() returned null");
        // The guard is not left busy: the unit goes on being written to, and is closed.
        writer.addCount("Items", 1);
        writer.end();
        assertThat(unit.calls).containsExactly("newChild", "newChild", "count Items 1.0 ONE x1", "close");
    }

    @Test
    void aChildThatCannotBeUsedIsClosedOnceAndNotHandedOut() {
        var unit = new Unit();
        var writer = loaned(unit);

        // Records nothing.
        unit.child().enabled = false;
        assertThat(writer.newChild()).isSameAs(MetricsRecord.disabled());
        assertThat(unit.child().calls).containsExactly("close");
        assertThat(reports).isEmpty();

        // Cannot even say whether it does, and fails to close as well.
        var broken = new Unit() {
            @Override
            public boolean isEnabled() {
                throw new IllegalStateException("broken");
            }
        };
        broken.failClose = new IllegalStateException("and cannot close");
        unit.child = broken;
        assertThat(writer.newChild()).isSameAs(MetricsRecord.disabled());
        assertThat(broken.calls).containsExactly("close");
        assertThat(reports).hasSize(2);

        // The shared writer that records nothing: nothing to close, nothing to say.
        var sharing = new Unit() {
            @Override
            public MetricsWriter newChild() {
                return MetricsWriter.disabled();
            }
        };
        assertThat(loaned(sharing).newChild()).isSameAs(MetricsRecord.disabled());
        assertThat(reports).hasSize(2);
    }

    @Test
    void aUnitOfWorkThatRecordsNothingIsClosedAndNotGuarded() {
        var unit = new Unit();
        unit.enabled = false;
        assertThat(GuardedWriter.adopt(unit, false)).isNull();
        assertThat(unit.calls).containsExactly("close");
        assertThat(GuardedWriter.adopt(MetricsWriter.disabled(), false)).isNull();
        assertThat(reports).isEmpty();
    }

    // ---- a unit that fails

    @Test
    void whatTheUnitThrowsStaysBehindTheGuardAndIsReportedOnce() {
        var unit = new Unit();
        unit.fail = new IllegalArgumentException("broken backend");
        unit.failClose = new IllegalStateException("cannot close");
        var writer = loaned(unit);

        writer.addCount("A", 1);
        writer.addCount(ITEMS, 1);
        writer.addTimeNanos(INVENTORY, 1);
        writer.addLevel(QUEUE, 1);
        writer.addProperty(TIER, "gold");
        writer.startTimer("Named").close();
        assertThat(writer.newChild()).isSameAs(MetricsRecord.disabled());
        assertThat(writer.unwrap(String.class)).isNull();
        // An argument the unit cannot take is the same to the guard: it cannot tell the two apart.
        writer.addCount((CountKey) null, 1);
        writer.end();

        assertThat(unit.closes).hasValue(1);
        assertThat(reports).hasSize(2);
        assertThat(reports.get(0)).contains("broken backend");
        assertThat(reports.get(1)).contains("close() failed").contains("cannot close");
        unit.assertUsedProperly();
    }

    @Test
    void aTimerForNothingIsTheTimerThatDoesNothing() {
        var unit = new Unit();
        var writer = loaned(unit);

        assertThat(writer.startTimer((String) null)).isSameAs(MetricsTimer.none());
        assertThat(writer.startTimer((TimeKey) null)).isSameAs(MetricsTimer.none());

        assertThat(reports).hasSize(1);
        assertThat(unit.calls).isEmpty();
    }

    @Test
    void aReporterThatThrowsDoesNotComeBetweenTheGuardAndACloseItOwes() {
        GuardedWriter.reporter = (message, unit, failure) -> {
            throw new IllegalStateException("the log is broken too");
        };

        // A unit that cannot be adopted is closed all the same.
        var broken = new Unit() {
            @Override
            public boolean isEnabled() {
                throw new IllegalStateException("broken");
            }
        };
        assertThat(GuardedWriter.adopt(broken, false)).isNull();
        assertThat(broken.closes).hasValue(1);

        // A unit that fails, and whose close was put off until its call had returned, is closed all the same.
        var unit = new Unit();
        var child = owned(unit);
        unit.during = child::close;
        unit.fail = new IllegalArgumentException("broken backend");
        child.addCount("Items", 1);
        assertThat(unit.closes).hasValue(1);
        unit.assertUsedProperly();

        // And a child is handed over although the parent's failure could not be reported.
        var parent = new Unit();
        var writer = loaned(parent);
        parent.fail = new IllegalArgumentException("broken backend");
        writer.addCount("Items", 1);
        parent.fail = null;
        assertThat(writer.newChild()).isInstanceOf(GuardedWriter.class);
    }

    // ---- a unit that calls back

    @Test
    void aUnitThatCallsBackIntoItsGuardIsNotEnteredAgain() {
        var unit = new Unit();
        var writer = loaned(unit);
        var nestedChild = new AtomicReference<MetricsWriter>();
        var nestedUnwrap = new AtomicReference<Object>("unset");
        unit.during = () -> {
            unit.during = () -> {};
            writer.addCount("Nested", 1);
            writer.addProperty(TIER, "nested");
            nestedChild.set(writer.newChild());
            nestedUnwrap.set(writer.unwrap(String.class));
            // A timer does not call the unit, so it is made; what it adds later is an ordinary write.
            writer.startTimer(INVENTORY).close();
        };

        writer.addCount("Outer", 1);

        assertThat(unit.calls).containsExactly("count Outer 1.0 ONE x1");
        assertThat(nestedChild.get()).isSameAs(MetricsRecord.disabled());
        assertThat(nestedUnwrap.get()).isNull();
        // Said once, by the call that was under way, though it returned normally.
        assertThat(reports).hasSize(1);
        assertThat(reports.get(0)).contains("called back");
        unit.assertUsedProperly();

        // The guard is not left busy.
        writer.addCount("After", 1);
        writer.end();
        assertThat(unit.calls).containsExactly("count Outer 1.0 ONE x1", "count After 1.0 ONE x1", "close");
        assertThat(reports).hasSize(1);
    }

    @Test
    void whatGoesWrongWhileAUnitCallsBackIsSaidOnlyOnceTheGuardHasLetGo() {
        var unit = new Unit();
        var writer = owned(unit);
        var heldWhileReporting = new ArrayList<Boolean>();
        GuardedWriter.reporter = (message, name, failure) -> {
            heldWhileReporting.add(Thread.holdsLock(writer));
            reports.add(message);
        };
        var timers = new ArrayList<MetricsTimer>();
        unit.during = () -> {
            unit.during = () -> {};
            // Neither is a call on the unit, so neither is refused as nested; both fail on their own.
            timers.add(writer.startTimer((String) null));
            timers.add(writer.startTimer((TimeKey) null));
            writer.close();
        };

        writer.addCount("Outer", 1);

        assertThat(timers).containsExactly(MetricsTimer.none(), MetricsTimer.none());
        // One diagnostic for the unit, made after the call under way had let go of the monitor.
        assertThat(reports).hasSize(1);
        assertThat(heldWhileReporting).containsExactly(false);
        // And the close that came during the call is made once, after it.
        assertThat(unit.calls).containsExactly("count Outer 1.0 ONE x1", "close");
        unit.assertUsedProperly();
    }

    @Test
    void aUnitsNewChildAndUnwrapThatCallBackAreNotEnteredAgainEither() {
        var unit = new Unit();
        var writer = loaned(unit);
        unit.during = () -> {
            unit.during = () -> {};
            writer.addCount("Nested", 1);
        };
        assertThat(writer.newChild()).isInstanceOf(GuardedWriter.class);
        unit.during = () -> {
            unit.during = () -> {};
            writer.addCount("Nested", 1);
        };
        assertThat(writer.unwrap(String.class)).isEqualTo("underneath");

        assertThat(unit.calls).containsExactly("newChild", "unwrap String");
        assertThat(reports).hasSize(1);
        unit.assertUsedProperly();
    }

    @Test
    void aChildClosedFromInsideOneOfItsUnitsCallsIsClosedWhenThatCallHasReturned() {
        var unit = new Unit();
        var child = owned(unit);
        unit.during = () -> {
            child.close();
            // Ended already: nothing more is admitted, from this thread or any other.
            child.addCount("AfterTheEnd", 1);
        };

        child.addCount("Items", 1);

        assertThat(child.isEnded()).isTrue();
        assertThat(unit.calls).containsExactly("count Items 1.0 ONE x1", "close");
        assertThat(reports).isEmpty();
        unit.assertUsedProperly();
    }

    @Test
    void aBatchAdmittedAsOneCallIsFollowedByTheCloseThatCameDuringItAlsoIfItFails() {
        // What the pipeline does for its own entries: one admission, the unit written to directly.
        var unit = new Unit();
        var writer = loaned(unit);
        Throwable failure = null;
        int after;
        synchronized (writer) {
            assertThat(writer.begin()).isTrue();
            try {
                writer.unit.addCount("First", 1);
                writer.unit.addCount("Second", 1);
                // The end comes from inside the batch, and then the batch fails.
                writer.end();
                unit.fail = new IllegalArgumentException("third write");
                writer.unit.addCount("Third", 1);
            } catch (Throwable t) {
                failure = writer.fail(t);
            }
            after = writer.finish();
            assertThat(unit.closes).hasValue(0);
        }
        writer.after(failure, after);

        assertThat(unit.calls).containsExactly(
                "count First 1.0 ONE x1",
                "count Second 1.0 ONE x1",
                "count Third 1.0 ONE x1",
                "close");
        assertThat(reports).hasSize(1);
        synchronized (writer) {
            assertThat(writer.begin()).isFalse();
        }
    }

    @Test
    void aBatchThatFailsLeavesTheGuardFreeForTheEnd() {
        var unit = new Unit();
        var writer = loaned(unit);
        Throwable failure = null;
        int after;
        synchronized (writer) {
            assertThat(writer.begin()).isTrue();
            try {
                unit.fail = new IllegalArgumentException("first write");
                writer.unit.addCount("First", 1);
            } catch (Throwable t) {
                failure = writer.fail(t);
            }
            after = writer.finish();
        }
        writer.after(failure, after);
        assertThat(unit.closes).hasValue(0);

        writer.end();
        assertThat(unit.closes).hasValue(1);
    }

    // ---- a caller that holds the monitor

    @Test
    void aCallerMayHoldTheMonitorAroundSeveralWritesButNotToConvertAValue() {
        var unit = new Unit();
        var writer = loaned(unit);
        Object untouchable = new Object() {
            @Override
            public String toString() {
                throw new AssertionError("converted while the monitor was held");
            }
        };

        synchronized (writer) {
            writer.addCount(ITEMS, 1);
            writer.addProperty(TIER, "gold");
            writer.addProperty("Attempt", 2);
            assertThatThrownBy(() -> writer.addProperty("Tenant", untouchable))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> writer.addProperty(TIER, untouchable))
                    .isInstanceOf(IllegalStateException.class);
        }

        assertThat(unit.calls).containsExactly(
                "count GuardItems 1.0 ONE x1",
                "property GuardTier gold String",
                "property Attempt 2 Integer");
        assertThat(reports).isEmpty();
    }

    @Test
    void aChildClosedByACallerThatHoldsItsMonitorIsClosed() {
        var unit = new Unit();
        var child = owned(unit);

        synchronized (child) {
            child.addCount(ITEMS, 1);
            child.close();
            child.addCount(ITEMS, 1);
        }

        assertThat(unit.calls).containsExactly("count GuardItems 1.0 ONE x1", "close");
        unit.assertUsedProperly();
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void awaitBlocked(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.BLOCKED) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.onSpinWait();
        }
    }
}
