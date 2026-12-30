/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Handles that are dropped without a close. Most tests say themselves that the collector has found a handle, by
 * giving its tracker to the detector; those that need a collection wait for one with a limit.
 */
class LeakDetectorTest {

    private static final long HOUR = LeakDetector.REPORT_EVERY_NANOS;

    private final List<MetricsLeak> leaks = new CopyOnWriteArrayList<>();
    private final List<MetricsRecord> delivered = new CopyOnWriteArrayList<>();
    private final MetricsSink sink = new Reporting(leaks, delivered);
    /** Its own, so that a deadline set here is not in the queue that other tests count. */
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);

    private record Reporting(List<MetricsLeak> leaks, List<MetricsRecord> delivered) implements MetricsSink {
        @Override
        public void accept(MetricsRecord record) {
            delivered.add(record);
        }

        @Override
        public boolean leaked(MetricsLeak leak) {
            leaks.add(leak);
            return true;
        }
    }

    @BeforeEach
    void watchAll() {
        // What other tests dropped is not to be counted here.
        LeakDetector.rate(0);
        LeakDetector.live().forEach(LeakDetector.Tracker::cancel);
        MetricsRecord.timer(timer);
        LeakDetector.forgetSites();
        LeakDetector.starter = Runnable::run;
        LeakDetector.rate(LeakDetector.ALL);
    }

    @AfterEach
    void restore() {
        LeakDetector.rate(LeakDetector.DEFAULT_RATE);
        LeakDetector.starter = LeakDetector::startReport;
        LeakDetector.forgetSites();
        MetricsRecord.timer(null);
        timer.shutdownNow();
    }

    private static LeakDetector.Tracker trackerOf(Object handle) {
        return LeakDetector.live().stream().filter(tracker -> tracker.refersTo(handle)).findFirst().orElse(null);
    }

    private static void collect(Object handle, long now) {
        LeakDetector.collected(trackerOf(handle), now);
        // The collector itself must not have been first.
        Reference.reachabilityFence(handle);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("gave up waiting").isLessThan(deadline);
            System.gc();
            Thread.sleep(5);
        }
    }

    // ---- what is reported

    @Test
    void aChildThatWasDroppedIsReportedWithThePlaceItWasMade() {
        var record = MetricsRecord.open(sink);
        MetricsWriter child = record.newChild();
        long found = MetricsLeak.found();
        collect(child, 0);

        assertThat(leaks).hasSize(1);
        MetricsLeak leak = leaks.get(0);
        assertThat(leak.child()).isTrue();
        assertThat(leak.sameSite()).isEqualTo(1);
        assertThat(leak.total()).isEqualTo(found + 1).isEqualTo(MetricsLeak.found());
        // The method of the library that was called, and then the application.
        StackTraceElement[] frames = leak.site().getStackTrace();
        assertThat(frames[0].getMethodName()).isEqualTo("newChild");
        assertThat(frames[1].getMethodName()).isEqualTo("aChildThatWasDroppedIsReportedWithThePlaceItWasMade");
        assertThat(leak.toString()).contains("newChild()").contains(LeakDetector.PROPERTY);
        assertThat(delivered).isEmpty();
        record.close();
    }

    @Test
    void recordsThatTheirOwnerHasToCloseAreWatched() {
        var opened = MetricsRecord.open(sink);
        var lent = MetricsRecord.open(sink, "key");
        MetricsRecord unit = opened.newUnitOfWork();
        for (MetricsRecord record : List.of(opened, lent, unit)) {
            collect(record, 0);
        }
        assertThat(leaks).hasSize(3).allSatisfy(leak -> assertThat(leak.child()).isFalse());
        assertThat(leaks).extracting(leak -> leak.site().getStackTrace()[0].getMethodName())
                .containsExactly("open", "open", "newUnitOfWork");
    }

    @Test
    void aRecordOfALayoutIsNotWatchedButItsChildrenAre() {
        var layout = MetricsLayout.of();
        var record = layout.open(sink);
        MetricsWriter child = record.newChild(MetricsGroup.of("Group"));
        assertThat(trackerOf(record)).isNull();
        assertThat(trackerOf(child)).isNotNull();
        assertThat(MetricsRecord.disabled().newChild()).isSameAs(MetricsRecord.disabled());
        assertThat(trackerOf(MetricsRecord.disabled())).isNull();
        child.close();
        layout.close(record);
    }

    @Test
    void oneReportAnHourForAStackTraceAndACountOfTheRest() {
        var record = MetricsRecord.open(sink);
        long found = MetricsLeak.found();
        List<MetricsWriter> children = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            children.add(record.newChild());
        }
        for (int i = 0; i < 3; i++) {
            collect(children.get(i), i);
        }
        assertThat(leaks).hasSize(1);
        assertThat(MetricsLeak.found()).isEqualTo(found + 3);

        // Another place is reported at once.
        collect(record.newChild(), 3);
        assertThat(leaks).hasSize(2);

        collect(children.get(3), HOUR - 1);
        assertThat(leaks).hasSize(2);
        collect(children.get(4), HOUR);
        assertThat(leaks).hasSize(3);
        assertThat(leaks.get(2).sameSite()).isEqualTo(4);
        assertThat(leaks.get(2).total()).isEqualTo(found + 6);
        record.close();
    }

    private static MetricsWriter deep(MetricsRecord record, int depth) {
        return depth == 0 ? record.newChild() : deep(record, depth - 1);
    }

    private static MetricsWriter siteNumber(MetricsRecord record, int number) {
        // Two places on two lines and a depth: more different stack traces than are told apart.
        return number % 2 == 0
                ? deep(record, number / 2)
                : deep(record, number / 2);
    }

    @Test
    void theNumberOfStackTracesThatAreRememberedIsLimited() {
        var record = MetricsRecord.open(sink);
        long found = MetricsLeak.found();
        int extra = 5;
        for (int i = 0; i < LeakDetector.MAX_SITES + extra; i++) {
            collect(siteNumber(record, i), 0);
        }
        assertThat(leaks).hasSize(LeakDetector.MAX_SITES);
        assertThat(MetricsLeak.found()).isEqualTo(found + LeakDetector.MAX_SITES + extra);
        // An hour later the old ones make room.
        collect(record.newChild(), HOUR);
        assertThat(leaks).hasSize(LeakDetector.MAX_SITES + 1);
        record.close();
    }

    // ---- what is not

    @Test
    void aHandleThatWasClosedIsNotReportedWhateverTheCollectorSaysLater() {
        var record = MetricsRecord.open(sink);
        MetricsWriter child = record.newChild();
        LeakDetector.Tracker ofRecord = trackerOf(record);
        LeakDetector.Tracker ofChild = trackerOf(child);
        long found = MetricsLeak.found();
        // The owner first: the record waits for the child, and is not a leak while it does.
        record.close();
        LeakDetector.collected(ofRecord, 0);
        child.close();
        LeakDetector.collected(ofChild, 0);
        assertThat(delivered).containsExactly(record);
        assertThat(record.isComplete()).isTrue();
        assertThat(leaks).isEmpty();
        assertThat(MetricsLeak.found()).isEqualTo(found);
        assertThat(ofChild.site).isNull();
    }

    @Test
    void aChildClosedAfterTheRecordWasDeliveredWithoutItIsNotReported() {
        var layout = MetricsLayout.of().childGrace(Duration.ZERO);
        var record = layout.open(sink);
        MetricsWriter child = record.newChild();
        LeakDetector.Tracker tracker = trackerOf(child);
        layout.close(record);
        assertThat(record.unclosedChildSites()).hasSize(1);
        assertThat(trackerOf(child)).isSameAs(tracker);
        // A reader cannot take the stack trace from the next one.
        Throwable site = record.unclosedChildSites().get(0);
        site.setStackTrace(new StackTraceElement[0]);
        site.addSuppressed(new IllegalStateException());
        assertThat(site.getStackTrace()).isNotEmpty();
        assertThat(site.getSuppressed()).isEmpty();
        child.close();
        LeakDetector.collected(tracker, 0);
        assertThat(leaks).isEmpty();
        assertThat(record.unclosedChildSites()).hasSize(1);
    }

    @Test
    void aCloseThatDoesNotCloseLeavesTheHandleWatched() {
        var record = MetricsRecord.open(sink, "key");
        MetricsWriter child = record.newChild();
        record.close();
        record.close("another");
        synchronized (record) {
            assertThatThrownBy(child::close).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> record.close("key")).isInstanceOf(IllegalStateException.class);
        }
        assertThat(trackerOf(record)).isNotNull();
        assertThat(trackerOf(child)).isNotNull();
        child.close();
        record.close("key");
        assertThat(trackerOf(record)).isNull();
        assertThat(trackerOf(child)).isNull();
    }

    @Test
    void aSinkThatFailsToTakeARecordDoesNotMakeALeakOfIt() {
        var record = MetricsRecord.open(delivery -> {
            throw new IllegalStateException("sink");
        });
        LeakDetector.Tracker tracker = trackerOf(record);
        long found = MetricsLeak.found();
        assertThatThrownBy(record::close).hasMessage("sink");
        LeakDetector.collected(tracker, 0);
        assertThat(MetricsLeak.found()).isEqualTo(found);
    }

    // ---- the deadline

    @Test
    void aLeakIsReportedWhileTheRecordIsOpenAndTheDeadlineStillDeliversItOnce() throws Exception {
        var layout = MetricsLayout.of().childGrace(Duration.ofMillis(5));
        var record = layout.open(sink);
        MetricsWriter dropped = record.newChild();
        collect(dropped, 0);
        assertThat(leaks).hasSize(1);
        assertThat(record.isOpen()).isTrue();

        layout.close(record);
        await(() -> !delivered.isEmpty());
        assertThat(delivered).containsExactly(record);
        assertThat(record.unclosedChildren()).isEqualTo(1);
        // Its place has been reported, and is not kept.
        assertThat(record.unclosedChildSites()).isEmpty();
    }

    // ---- the sink

    private static List<String> logged(Consumer<List<String>> action) {
        var messages = new CopyOnWriteArrayList<String>();
        var logger = Logger.getLogger("software.amazon.smithy.java.metrics");
        var handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                messages.add(record.getLevel() + " " + record.getMessage() + " " + record.getThrown());
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        logger.addHandler(handler);
        try {
            action.accept(messages);
        } finally {
            logger.removeHandler(handler);
        }
        return messages;
    }

    @Test
    void theLibraryLogsALeakThatTheSinkDoesNotReport() {
        MetricsSink silent = record -> {};
        MetricsSink failing = new MetricsSink() {
            @Override
            public void accept(MetricsRecord record) {}

            @Override
            public boolean leaked(MetricsLeak leak) {
                throw new IllegalStateException("cannot say");
            }
        };
        var messages = logged(all -> {
            collect(MetricsRecord.open(silent), 0);
            collect(MetricsRecord.open(failing), 0);
            var gone = MetricsRecord.open(sink);
            trackerOf(gone).sink.clear();
            collect(gone, 0);
            collect(MetricsRecord.open(sink), 0);
        });
        assertThat(messages).hasSize(3)
                .allSatisfy(message -> assertThat(message).startsWith("WARNING A metrics record")
                        .endsWith("A metrics record was opened here and not closed"));
        assertThat(leaks).hasSize(1);
    }

    @Test
    void sinksThatBlockStopNeitherTheCountNorAnotherReportUntilThereAreManyOfThem() {
        List<Runnable> blocked = new ArrayList<>();
        LeakDetector.starter = blocked::add;
        var record = MetricsRecord.open(sink);
        long found = MetricsLeak.found();
        for (int i = 0; i < LeakDetector.MAX_REPORTS; i++) {
            collect(siteNumber(record, i), 0);
        }
        assertThat(blocked).hasSize(LeakDetector.MAX_REPORTS);
        // No more at once. It is counted, and the next one from there is reported when there is room.
        MetricsWriter[] late = new MetricsWriter[3];
        for (int i = 0; i < late.length; i++) {
            late[i] = record.newChild();
        }
        collect(late[0], 0);
        assertThat(blocked).hasSize(LeakDetector.MAX_REPORTS);
        assertThat(MetricsLeak.found()).isEqualTo(found + LeakDetector.MAX_REPORTS + 1);
        blocked.forEach(Runnable::run);

        LeakDetector.starter = report -> {
            throw new OutOfMemoryError("no thread");
        };
        collect(late[1], 0);
        LeakDetector.starter = Runnable::run;
        leaks.clear();
        collect(late[2], 0);
        assertThat(leaks).hasSize(1);
        assertThat(leaks.get(0).sameSite()).isEqualTo(3);
        record.close();
    }

    // ---- the sample

    @Test
    void aSecondHasItsPermitsAndNoMore() {
        var record = MetricsLayout.of().open(sink);
        LeakDetector.rate(0);
        assertThat(LeakDetector.sample()).isFalse();
        MetricsWriter child = record.newChild();
        assertThat(trackerOf(child)).isNull();
        child.close();

        // The detector's own thread may give permits meanwhile, so this looks at one step at a time.
        LeakDetector.rate(3);
        assertThat(LeakDetector.permits()).isLessThanOrEqualTo(3);
        LeakDetector.rate(Integer.MAX_VALUE);
        assertThat(LeakDetector.permits()).isBetween(1, LeakDetector.MAX_LIVE);
        LeakDetector.rate(LeakDetector.ALL);
        assertThat(LeakDetector.permits()).isEqualTo(LeakDetector.ALL);
        assertThat(LeakDetector.sample()).isTrue();
        assertThat(LeakDetector.permits()).isEqualTo(LeakDetector.ALL);
    }

    @Test
    void noPermitsAreGivenWhileVeryManyHandlesAreWatched() {
        var record = MetricsLayout.of().open(sink);
        List<MetricsWriter> open = new ArrayList<>();
        while (LeakDetector.live().size() <= LeakDetector.MAX_LIVE) {
            for (int i = 0; i < 1_000; i++) {
                open.add(record.newChild());
            }
        }
        LeakDetector.rate(10);
        assertThat(LeakDetector.permits()).isZero();
        open.reversed().forEach(MetricsWriter::close);
        LeakDetector.refill();
        assertThat(LeakDetector.permits()).isBetween(1, 10);
    }

    @Test
    void theSettingIsANumberOrAll() {
        assertThat(LeakDetector.parse(null)).isEqualTo(10);
        assertThat(LeakDetector.parse("0")).isZero();
        assertThat(LeakDetector.parse(" 25 ")).isEqualTo(25);
        assertThat(LeakDetector.parse("All")).isEqualTo(LeakDetector.ALL);
        var messages = logged(all -> {
            for (String value : List.of("-1", "-2", "many")) {
                assertThat(LeakDetector.parse(value)).isEqualTo(10);
                LeakDetector.warnOfSetting(value);
            }
            LeakDetector.warnOfSetting("all");
            LeakDetector.warnOfSetting("5");
            LeakDetector.warnOfSetting(null);
        });
        assertThat(messages).hasSize(3).allSatisfy(message -> assertThat(message).contains(LeakDetector.PROPERTY));
    }

    /** Run in a JVM of its own by the test below. Its argument is whether there is to be a thread. */
    public static final class FirstHandle {
        public static void main(String[] args) {
            var record = MetricsRecord.open(delivery -> {});
            record.newChild().close();
            record.newUnitOfWork().close();
            record.close();
            List<Thread> threads = Thread.getAllStackTraces()
                    .keySet()
                    .stream()
                    .filter(thread -> thread.getName().startsWith("smithy-java-metrics"))
                    .toList();
            boolean asExpected = Boolean.parseBoolean(args[0])
                    // It stays for good, so it is not in the group of whoever made the first handle.
                    ? threads.size() == 1 && threads.get(0).isDaemon()
                            && threads.get(0).getThreadGroup().getParent() == null
                    : threads.isEmpty() && !LeakDetector.isStarted();
            System.exit(asExpected ? 0 : 3);
        }
    }

    @Test
    void theFirstWatchedHandleStartsAThreadAndARateOfZeroNone() throws Exception {
        for (String rate : List.of("0", "10", "not a rate")) {
            Process process = new ProcessBuilder(
                    System.getProperty("java.home") + "/bin/java",
                    "-D" + LeakDetector.PROPERTY + "=" + rate,
                    "-cp",
                    System.getProperty("java.class.path"),
                    FirstHandle.class.getName(),
                    String.valueOf(!rate.equals("0"))).inheritIO().start();
            try {
                assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
                assertThat(process.exitValue()).as(rate).isZero();
            } finally {
                process.destroyForcibly();
            }
        }
    }

    // ---- with the collector

    private static void drop(MetricsRecord record) {
        record.newChild();
    }

    private static void drop(MetricsSink sink) {
        MetricsRecord.open(sink);
    }

    @Test
    void theCollectorFindsAChildOfARecordThatIsStillOpenAndARecord() throws Exception {
        LeakDetector.starter = LeakDetector::startReport;
        var layout = MetricsLayout.of();
        var record = layout.open(sink);
        drop(record);
        await(() -> leaks.size() == 1);
        assertThat(leaks.get(0).child()).isTrue();
        assertThat(record.isOpen()).isTrue();
        drop(sink);
        await(() -> leaks.size() == 2);
        assertThat(leaks.get(1).child()).isFalse();
        layout.close(record);
    }

    /** A sink made for one record, which holds what holds the record's child. */
    private static WeakReference<Object> dropWithASinkThatHoldsTheChild() {
        var holder = new AtomicReference<MetricsWriter>();
        var record = MetricsRecord.open(delivery -> holder.set(null));
        holder.set(record.newChild());
        return new WeakReference<>(holder);
    }

    @Test
    void nothingIsKeptReachableByBeingWatched() throws Exception {
        WeakReference<Object> dropped = dropWithASinkThatHoldsTheChild();
        await(() -> dropped.refersTo(null));
    }

    @Test
    void aCloseThatRacesTheCollectorIsNotALeak() throws Exception {
        long found = MetricsLeak.found();
        var stop = new AtomicBoolean();
        var failure = new AtomicReference<Throwable>();
        var started = new CountDownLatch(3);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            threads.add(Thread.ofPlatform().start(() -> {
                started.countDown();
                try {
                    var record = MetricsLayout.of().open(sink);
                    while (!stop.get()) {
                        // Nothing holds the handles but the calls that close them.
                        record.newChild().close();
                        MetricsRecord.open(sink).close();
                        delivered.clear();
                    }
                } catch (Throwable t) {
                    failure.set(t);
                }
            }));
        }
        try {
            started.await();
            for (int i = 0; i < 100; i++) {
                System.gc();
            }
        } finally {
            stop.set(true);
            for (Thread thread : threads) {
                thread.join();
            }
        }
        assertThat(failure.get()).isNull();
        // A tracker in the queue counts for nothing unless it is live, so this is all there can be.
        synchronized (LeakDetector.class) {
            assertThat(LeakDetector.live()).isEmpty();
            assertThat(MetricsLeak.found()).isEqualTo(found);
        }
    }
}
