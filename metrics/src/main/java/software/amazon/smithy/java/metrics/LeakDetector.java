/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.lang.ref.PhantomReference;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Finds handles, children and records, that were garbage collected without having been closed, and says where
 * they were made. It only reports: it never touches a record, and whether and when a record is delivered does
 * not depend on it.
 *
 * <p>A sample of the handles is watched. A watched handle has a {@link Tracker}: a reference to it on a queue,
 * with the stack trace of its making. Its close cancels the tracker. A daemon thread takes what the collector has
 * put on the queue. Whoever removes the tracker from {@link #LIVE}, the close or that thread, has decided what
 * became of the handle.
 *
 * <p>Nothing here keeps a handle or its record reachable, nor what they hold.
 */
final class LeakDetector {

    /** How many handles are watched a second: a number, or {@code all}. */
    static final String PROPERTY = "smithy.java.metrics.leakSampling";

    static final int DEFAULT_RATE = 10;
    static final int ALL = -1;
    /**
     * About how many handles are watched at most, unless all are to be: each keeps a stack trace. Looked at when
     * permits are given, so handles that are being made at that time can go beyond it.
     */
    static final int MAX_LIVE = 10_000;
    /** How many different stack traces are told apart in an hour. */
    static final int MAX_SITES = 1_000;
    static final long REPORT_EVERY_NANOS = 3_600_000_000_000L;
    private static final long REFILL_EVERY_NANOS = 1_000_000_000L;

    private static final String SETTING = System.getProperty(PROPERTY);
    private static volatile int rate = parse(SETTING);
    /**
     * How many more handles may be watched in this second; negative if all are. Every handle that is made reads
     * this, so it must stay a value that is seldom written: no clock, and no count of what is not watched.
     */
    private static final AtomicInteger PERMITS = new AtomicInteger(Math.min(rate, MAX_LIVE));

    /** The trackers of the open handles that are watched. Keeps them reachable, or they would not be enqueued. */
    private static final Set<Tracker> LIVE = ConcurrentHashMap.newKeySet();
    private static final ReferenceQueue<Object> QUEUE = new ReferenceQueue<>();
    private static final AtomicLong FOUND = new AtomicLong();
    /** The sites that have leaked, by stack trace. Guarded by the class. */
    private static final Map<List<StackTraceElement>, Site> SITES = new HashMap<>();
    /** Reports that are under way. A sink is application code and may block, so there is a limit. */
    static final int MAX_REPORTS = 16;
    private static final Semaphore REPORTS = new Semaphore(MAX_REPORTS);

    /** Starts the thread that tells a sink of a leak. Replaced in tests. */
    static volatile Consumer<Runnable> starter = LeakDetector::startReport;

    private static volatile Thread worker;

    private LeakDetector() {}

    /** A watched handle. A phantom reference: a finalizer that closes the handle still gets its turn. */
    static final class Tracker extends PhantomReference<Object> {
        final boolean child;
        /** Weak: a sink can be a lambda that captures what holds the handle, which would then never be collected. */
        final WeakReference<MetricsSink> sink;
        /**
         * Where the handle was made; null once its leak has been counted. Frames and not a {@code Throwable},
         * which refers to the classes on the stack and so to all that their static fields hold.
         */
        volatile StackTraceElement[] site;

        private Tracker(Object handle, boolean child, MetricsSink sink) {
            super(handle, QUEUE);
            this.child = child;
            this.sink = new WeakReference<>(sink);
            this.site = site();
        }

        /** From now on the collector says nothing of the handle. */
        void cancel() {
            LIVE.remove(this);
            site = null;
            clear();
        }
    }

    private static final class Site {
        long since;
        long reportedAt;
        boolean reported;
    }

    /** What a reader is given as the place where a handle was made: a stack trace, with no link to its classes. */
    private static final class CreationSite extends Throwable {
        private static final long serialVersionUID = 1L;

        CreationSite(boolean child, StackTraceElement[] frames) {
            super(child
                    ? "A child of a metrics record was made here and not closed"
                    : "A metrics record was opened here and not closed", null, false, true);
            super.setStackTrace(frames);
        }

        /** Not the stack of whoever makes this: it would refer to the classes on it. */
        @Override
        public Throwable fillInStackTrace() {
            return this;
        }

        /** Several readers are given the same one, and each is to see where the handle was made. */
        @Override
        public void setStackTrace(StackTraceElement[] frames) {}

        @Override
        public String toString() {
            return getMessage();
        }
    }

    // ---- making and closing a handle

    /** Whether to watch the handle that is being made. */
    static boolean sample() {
        return PERMITS.get() != 0 && take();
    }

    private static boolean take() {
        int permits;
        do {
            permits = PERMITS.get();
            if (permits == 0) {
                return false;
            }
        } while (permits > 0 && !PERMITS.compareAndSet(permits, permits - 1));
        if (worker != null || start()) {
            return true;
        }
        if (permits > 0) {
            PERMITS.incrementAndGet();
        }
        return false;
    }

    /** Makes a tracker. It does nothing until it is given to {@link #watch}. */
    static Tracker tracker(Object handle, boolean child, MetricsSink sink) {
        return new Tracker(handle, child, sink);
    }

    /**
     * Watches a handle from now on. The caller keeps the handle reachable until this has returned, or the
     * collector could be done with it before it is known here.
     */
    static void watch(Tracker tracker) {
        LIVE.add(tracker);
    }

    /** The calling stack, from the method of this library that the application called. */
    private static StackTraceElement[] site() {
        StackTraceElement[] frames = new Throwable().getStackTrace();
        int first = 0;
        while (first + 1 < frames.length && isLibrary(frames[first + 1].getClassName())) {
            first++;
        }
        return Arrays.copyOfRange(frames, first, frames.length);
    }

    private static boolean isLibrary(String name) {
        int nested = name.indexOf('$');
        String outer = nested < 0 ? name : name.substring(0, nested);
        return outer.equals(MetricsRecord.class.getName())
                || outer.equals(UnitRecord.class.getName())
                || outer.equals(ChildRecord.class.getName())
                || outer.equals(LeakDetector.class.getName());
    }

    static Throwable creationSite(boolean child, StackTraceElement[] frames) {
        return new CreationSite(child, frames);
    }

    // ---- the thread

    private static synchronized boolean start() {
        if (worker != null) {
            return true;
        }
        try {
            // Made by whichever thread makes the first watched handle: nothing of that thread's may stay with it.
            ThreadGroup group = Thread.currentThread().getThreadGroup();
            while (group.getParent() != null) {
                group = group.getParent();
            }
            Thread thread = Thread.ofPlatform()
                    .group(group)
                    .daemon()
                    .name("smithy-java-metrics-leaks")
                    .inheritInheritableThreadLocals(false)
                    .unstarted(LeakDetector::run);
            thread.setContextClassLoader(LeakDetector.class.getClassLoader());
            thread.start();
            worker = thread;
            return true;
        } catch (Throwable t) {
            // No thread can be had now. The next handle tries again.
            return false;
        }
    }

    private static void run() {
        warnOfSetting(SETTING);
        while (true) {
            try {
                untilNextRefill(System.nanoTime() + REFILL_EVERY_NANOS);
                refill();
            } catch (Throwable t) {
                // Nothing may end this thread: out of memory for one report is not so for the next.
            }
        }
    }

    /** Takes what the collector finds, until it is time to give permits again. */
    private static void untilNextRefill(long refillAt) throws InterruptedException {
        long wait;
        while ((wait = refillAt - System.nanoTime()) > 0) {
            // Rounded up: a wait of 0 is one without end.
            Reference<?> reference = QUEUE.remove(wait / 1_000_000 + 1);
            if (reference != null) {
                collected((Tracker) reference, System.nanoTime());
            }
        }
    }

    static synchronized void refill() {
        int rate = LeakDetector.rate;
        PERMITS.set(rate < 0 ? ALL : Math.max(0, Math.min(rate, MAX_LIVE - LIVE.size())));
    }

    /**
     * The collector has found the handle of a tracker unreachable.
     *
     * @param now {@link System#nanoTime()}
     */
    static synchronized void collected(Tracker tracker, long now) {
        if (!LIVE.remove(tracker)) {
            return; // It was closed.
        }
        StackTraceElement[] frames = tracker.site;
        tracker.site = null;
        long total = FOUND.incrementAndGet();
        List<StackTraceElement> key = Arrays.asList(frames);
        Site site = SITES.get(key);
        if (site == null) {
            if (SITES.size() >= MAX_SITES) {
                SITES.values().removeIf(old -> now - old.reportedAt >= REPORT_EVERY_NANOS);
                if (SITES.size() >= MAX_SITES) {
                    return; // Counted, and that is all.
                }
            }
            site = new Site();
            site.reportedAt = now;
            SITES.put(key, site);
        }
        site.since++;
        if (site.reported && now - site.reportedAt < REPORT_EVERY_NANOS) {
            return;
        }
        var leak = new MetricsLeak(tracker.child, creationSite(tracker.child, frames), site.since, total);
        if (report(leak, tracker.sink.get())) {
            site.reported = true;
            site.reportedAt = now;
            site.since = 0;
        }
    }

    /** @return false if it cannot be reported now; then the next leak from the same place is */
    private static boolean report(MetricsLeak leak, MetricsSink sink) {
        if (!REPORTS.tryAcquire()) {
            return false;
        }
        try {
            starter.accept(() -> {
                try {
                    tell(leak, sink);
                } finally {
                    REPORTS.release();
                }
            });
            return true;
        } catch (Throwable t) {
            REPORTS.release();
            return false;
        }
    }

    static void startReport(Runnable report) {
        Thread.ofVirtual().name("smithy-java-metrics-leak").start(report);
    }

    private static void tell(MetricsLeak leak, MetricsSink sink) {
        boolean told = false;
        try {
            told = sink != null && sink.leaked(leak);
        } catch (Throwable t) {
            // Then it is said here.
        }
        if (!told) {
            log(leak.toString(), leak.site());
        }
    }

    private static void log(String message, Throwable thrown) {
        System.getLogger("software.amazon.smithy.java.metrics").log(System.Logger.Level.WARNING, message, thrown);
    }

    // ---- settings and counts

    private static final int INVALID = -2;

    static int parse(String value) {
        int parsed = value == null ? DEFAULT_RATE : parseOrInvalid(value.trim());
        return parsed == INVALID ? DEFAULT_RATE : parsed;
    }

    private static int parseOrInvalid(String text) {
        if (text.equalsIgnoreCase("all")) {
            return ALL;
        }
        try {
            int number = Integer.parseInt(text);
            return number >= 0 ? number : INVALID;
        } catch (NumberFormatException e) {
            return INVALID;
        }
    }

    /**
     * Says that a setting is not valid. Not when it is read, which is when this class is made: a logger is
     * application code, which may fail or make a record.
     */
    static void warnOfSetting(String value) {
        try {
            if (value == null || parseOrInvalid(value.trim()) != INVALID) {
                return;
            }
            starter.accept(() -> log("-D" + PROPERTY + " must be a number of handles a second, 0 or more, or \"all\","
                    + " and not \"" + value + "\". Using " + DEFAULT_RATE + ".", null));
        } catch (Throwable t) {
            // Then it is not said.
        }
    }

    static long found() {
        return FOUND.get();
    }

    // ---- for tests

    /** Watches this many handles a second from now on, or all. */
    static synchronized void rate(int rate) {
        LeakDetector.rate = rate;
        refill();
    }

    static int permits() {
        return PERMITS.get();
    }

    static boolean isStarted() {
        return worker != null;
    }

    static List<Tracker> live() {
        return List.copyOf(LIVE);
    }

    static synchronized void forgetSites() {
        SITES.clear();
    }
}
