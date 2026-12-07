/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.metrics.LevelKey;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsGroup;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsTimer;
import software.amazon.smithy.java.metrics.MetricsWriter;
import software.amazon.smithy.java.metrics.MetricsWriterFactory;
import software.amazon.smithy.java.metrics.PropertyKey;
import software.amazon.smithy.java.metrics.TimeKey;
import software.amazon.smithy.java.server.ServerMetrics;

/**
 * What the application holds in place of a unit of work that a {@link MetricsWriterFactory} opened. It stands
 * between the application and the factory's writer so that the server can promise each side something, whatever
 * the other does.
 *
 * <p>To the application, what {@link MetricsWriter} says: any thread may write; a write after the unit of work
 * has ended is dropped without a look at its arguments; the request's writer is on loan and its {@code close()}
 * does nothing; and nothing the factory's writer throws reaches the caller (it is logged: the first failure of
 * a unit's calls, and separately a close or a mark that fails). What the application's own code throws while an
 * argument is prepared, a property value's {@code toString()}, is the caller's.
 *
 * <p>To the factory's writer, {@link #unit}: no two calls on it overlap or nest; nothing is called on it after
 * its {@code close()}; {@code close()} is called once, and not from inside another call; a property value is a
 * {@code String} or a boxed primitive. A child it returns is given a guard of its own.
 *
 * <h2>How</h2>
 * One monitor, this object's. A call is <em>admitted</em> under it if the unit has not ended and is not
 * {@link #busy}; it marks the unit busy, calls it and unmarks it without letting go of the monitor. So calls on
 * the unit never overlap, from whatever threads they come.
 *
 * <p>{@code busy} can be seen true only by the thread that set it, since every other thread is waiting for the
 * monitor: that is the unit, or something it called, calling this guard again. Such a call is not passed on.
 *
 * <p>The end marks {@link #ended} under the monitor. If the unit is not busy, no call is under way and none can
 * start, and the unit is closed once the monitor has been let go. If it is busy, the end came from inside one of
 * its calls: that call closes the unit on its way out. Either way {@code close()} is called once, after the last
 * call has returned. (A request's unit that has children open is closed later still: see Children.)
 *
 * <p>The unit is called with the monitor held; that is what keeps its calls apart. Nothing else of the
 * application's runs under it: a property value is turned into text before it is taken, as
 * {@link MetricsRecord} does. The logger is not called with it held either.
 *
 * <p>The monitor is the guard's own, as a record's is, so application code may hold it around several calls. The
 * pipeline does for its own batch, which it admits with {@link #begin} and {@link #finish} and writes to
 * {@link #unit} directly.
 *
 * <h2>Children</h2>
 * A child the unit returns is behind a guard of its own, and belongs to the <em>family</em> of the request's
 * guard, its root. The other library decides what a child is; with one in which a report waits for every
 * contributor, a child that is never closed would hold the request's report for good. So the family keeps the
 * promise a record keeps for itself: when the request has ended and a child is still open, the root's unit is
 * left open too, and a deadline is set. When the last child closes, the root's unit is closed, on that thread.
 * If the deadline comes first, the server writes {@link ServerMetrics#INCOMPLETE} to the root's unit, ends the
 * children that are still open and closes the root's unit. Every unit is closed once either way.
 *
 * <p>A family's state has a monitor of its own, which is private and a leaf: whoever holds it calls nothing but
 * JDK code and takes no other monitor. A guard's monitor may be held when it is taken, never the reverse. So
 * the family adds no way for two guards' monitors to be waited for in a circle.
 *
 * <p>This covers children made through this writer. What the application makes on an object it got from
 * {@link #unwrap} never passes the guard and is used on the other library's terms.
 *
 * <p>This and {@link MetricsRecord} are the only classes of {@link MetricsWriter} the server hands to
 * application code, whatever a factory returns.
 */
final class GuardedWriter implements MetricsWriter {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(GuardedWriter.class);

    /** From {@link #finish}: the unit is to be closed by whoever is told. */
    private static final int CLOSE = 1;
    /** From {@link #finish}: the unit called back into its guard, and that is to be logged. */
    private static final int NESTED = 2;

    // Bits of {@link #flags}.
    /** The guard belongs to the family of another: its close is counted there. */
    private static final int CHILD = 2;
    /** The end came while the unit was busy: the call under way sees to the close when it has returned. */
    private static final int CLOSE_PENDING = 4;
    /** The unit called back into this guard, which has not been logged yet. */
    private static final int NESTED_PENDING = 8;
    /** A failure of this unit has been logged, or is about to be: a writer that is broken fails every write. */
    private static final int COMPLAINED = 16;

    /** What every guard of a pipeline is made with. */
    static final class Settings {
        /** With no factory and the default grace period, for a guard that is made by hand. */
        static final Settings NONE = new Settings(null, TimeUnit.SECONDS.toNanos(5));

        /** Opens a unit of work of its own; null if there is none. */
        final MetricsWriterFactory factory;
        /** How long a request's unit waits for its children once the request has ended; 0 for not at all. */
        final long graceNanos;

        Settings(MetricsWriterFactory factory, long graceNanos) {
            this.factory = factory;
            this.graceNanos = graceNanos;
        }
    }

    /**
     * The factory's writer, or a child of one. Called only between {@link #begin} and {@link #finish}, except
     * for its {@code close()}, and for what the one that ends a family does once the unit is quiet.
     */
    final MetricsWriter unit;
    /**
     * For a guard with no children, the {@link Settings}; for a root with children and for a child, the
     * {@link Family}. A root's is replaced once, under the monitor; a child's never changes.
     */
    private Object link;
    /**
     * Written once, under the monitor. Volatile so that a write to a unit that has ended is dropped before
     * anything about it is looked at, without taking the monitor.
     */
    private volatile boolean ended;
    /**
     * Whether {@link #close()} ends the unit: true for a child and for a unit of work of its own, false for a
     * request's, which is on loan. Final, so that the close of a writer on loan looks at nothing else.
     */
    private final boolean owned;

    // Guarded by the monitor.
    /** The unit is inside a call. */
    private boolean busy;
    /** {@link #CHILD} and the rest. */
    private byte flags;

    private GuardedWriter(MetricsWriter unit, boolean owned, int flags, Object link) {
        this.unit = unit;
        this.owned = owned;
        this.flags = (byte) flags;
        this.link = link;
    }

    /**
     * Takes charge of a unit of work that a factory or a unit has just handed over: from here it is closed
     * exactly once, whatever happens. Nothing is thrown.
     *
     * @param owned whether the guard's own {@code close()} is to end the unit
     * @return the guard, or null if the unit cannot be used or records nothing, in which case it has been closed
     */
    static GuardedWriter adopt(MetricsWriter unit, boolean owned) {
        return adopt(unit, owned, 0, Settings.NONE);
    }

    static GuardedWriter adopt(MetricsWriter unit, boolean owned, Settings settings) {
        return adopt(unit, owned, 0, settings);
    }

    private static GuardedWriter adopt(MetricsWriter unit, boolean owned, int flags, Object link) {
        try {
            if (unit.isEnabled()) {
                return new GuardedWriter(unit, owned, flags, link);
            }
        } catch (Throwable t) {
            // isEnabled() threw, or the guard could not be allocated: the unit is closed below either way.
            warn("Could not start using {}; it is closed and nothing is recorded", unit, t);
        }
        closeUnit(unit);
        return null;
    }

    // ---- admission; the first three are called with the monitor held

    /**
     * Admits a call on the unit, which is then made at once and followed by {@link #finish}.
     *
     * @return false if the call is not to be made: the unit has ended, or is inside another call
     */
    boolean begin() {
        if (ended) {
            return false;
        }
        if (busy) {
            if ((flags & COMPLAINED) == 0) {
                flags |= COMPLAINED | NESTED_PENDING;
            }
            return false;
        }
        busy = true;
        return true;
    }

    /** @return what {@link #after} is to do once the monitor has been let go; 0 for nothing */
    int finish() {
        busy = false;
        int flags = this.flags;
        if ((flags & (CLOSE_PENDING | NESTED_PENDING)) == 0) {
            return 0;
        }
        this.flags = (byte) (flags & ~(CLOSE_PENDING | NESTED_PENDING));
        return ((flags & CLOSE_PENDING) != 0 ? CLOSE : 0) | ((flags & NESTED_PENDING) != 0 ? NESTED : 0);
    }

    /** @return the failure if it is the one to log for this unit, otherwise null */
    Throwable fail(Throwable failure) {
        if ((flags & COMPLAINED) != 0) {
            return null;
        }
        flags |= COMPLAINED;
        return failure;
    }

    /** After a call on the unit, without the monitor of this method's own taking: logs, and closes if due. */
    void after(Throwable failure, int after) {
        if (failure != null) {
            warn("{} failed; what it was given is lost, and further failures of this unit of work are not logged",
                    unit,
                    failure);
        }
        if ((after & NESTED) != 0) {
            warn("{} called back into the writer it is behind while it was being called; the call was dropped, "
                    + "and further failures of this unit of work are not logged", unit, null);
        }
        if ((after & CLOSE) != 0) {
            Object link;
            boolean child;
            synchronized (this) {
                link = this.link;
                child = (flags & CHILD) != 0;
            }
            quiet(link, child);
        }
    }

    /**
     * Reports something that went wrong outside a call on the unit. If this thread is inside a call on the unit
     * all the same, the unit having called back, it holds the monitor through that call and nothing may be
     * said here: the call under way says, once it has let go, that the unit called back.
     */
    private void report(Throwable failure) {
        Throwable first;
        synchronized (this) {
            if (busy) {
                if ((flags & COMPLAINED) == 0) {
                    flags |= COMPLAINED | NESTED_PENDING;
                }
                return;
            }
            first = fail(failure);
        }
        after(first, 0);
    }

    /** Where the guard says what went wrong. Replaced in tests. */
    interface Reporter {
        /**
         * @param message has one {@code {}} for the unit's class
         * @param failure what was thrown, or null
         */
        void warn(String message, String unit, Throwable failure);
    }

    static final Reporter LOGGING = (message, unit, failure) -> LOGGER.warn(message, unit, failure);
    /** Read only where something has already gone wrong. */
    static volatile Reporter reporter = LOGGING;

    /** Best effort: saying what went wrong must not itself go wrong, least of all before a close that is owed. */
    static void warn(String message, MetricsWriter unit, Throwable failure) {
        try {
            reporter.warn(message, unit.getClass().getName(), failure);
        } catch (Throwable ignored) {
            // A reporter that fails must not do what the writer was kept from doing.
        }
    }

    private static void closeUnit(MetricsWriter unit) {
        try {
            unit.close();
        } catch (Throwable t) {
            warn("{}.close() failed", unit, t);
        }
    }

    /** Whether no more calls from the application are admitted. */
    boolean isEnded() {
        return ended;
    }

    /**
     * The owner's close: ends the unit of work, once. From here nothing the application writes is passed on.
     * The unit's {@code close()} is called here, unless this thread is inside a call on the unit, in which case
     * that call sees to it when it has returned; or unless this is a request's unit with children open, which
     * is closed when the last of them is, or at the deadline.
     */
    void end() {
        Object link;
        boolean child;
        synchronized (this) {
            if (ended) {
                return;
            }
            // Nothing more is admitted.
            ended = true;
            if (busy) {
                flags |= CLOSE_PENDING;
                return;
            }
            link = this.link;
            child = (flags & CHILD) != 0;
        }
        quiet(link, child);
    }

    /**
     * This guard has ended and its unit is quiet: no call on it is under way and none can start. Called once,
     * with no monitor held.
     */
    private void quiet(Object link, boolean child) {
        if (!(link instanceof Family family)) {
            closeUnit(unit);
        } else if (child) {
            closeUnit(unit);
            family.release(this);
        } else {
            family.ownerQuiet();
        }
    }

    // ---- the family

    /** Where deadlines are scheduled, if not on the {@link Deadlines#TIMER}. Set in tests. */
    static volatile ScheduledExecutorService timer;

    /** Starts the thread that ends a family whose deadline has come. Replaced in tests. */
    static volatile Consumer<Runnable> starter = GuardedWriter::startExpiry;

    static void startExpiry(Runnable expiry) {
        Thread.ofVirtual().name("smithy-java-server-metrics").start(expiry);
    }

    /** The timer, made when a request's unit first has to wait for a child. */
    private static final class Deadlines {
        static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, task -> {
            var thread = new Thread(task, "smithy-java-server-metrics-timer");
            thread.setDaemon(true);
            return thread;
        });

        static {
            TIMER.setRemoveOnCancelPolicy(true);
        }
    }

    /** How many families are waiting for a child, for tests. */
    static int waiting() {
        return Deadlines.TIMER.getQueue().size();
    }

    /**
     * A request's guard and the guards of the children made from it, at any depth. Its monitor guards every
     * field and is a leaf: nothing but JDK code is called with it held.
     */
    private static final class Family implements Runnable {
        final GuardedWriter root;
        final Settings settings;
        /** Child guards whose unit has not been closed, and children that are being made. */
        private int pending;
        /** The child guards that have not ended. Null once the family has been ended by its deadline. */
        private ArrayList<GuardedWriter> open = new ArrayList<>(2);
        /** The root has ended and its unit is quiet. */
        private boolean ownerEnded;
        /** Somebody has taken it on to close the root's unit. Set once. */
        private boolean finished;
        private ScheduledFuture<?> deadline;

        Family(GuardedWriter root, Settings settings) {
            this.root = root;
            this.settings = settings;
        }

        /** Before a unit is asked for a child. False if the family has ended; nothing is then to be released. */
        synchronized boolean reserve() {
            if (finished) {
                return false;
            }
            // Room for the guard is made now, where a failure costs nothing: when the child exists, keeping it
            // must not need memory.
            open.ensureCapacity(pending + 1);
            pending++;
            return true;
        }

        /** A child that was reserved has a guard. False if the family ended meanwhile: the guard is to be ended. */
        synchronized boolean publish(GuardedWriter child) {
            if (finished) {
                return false;
            }
            open.add(child);
            return true;
        }

        /**
         * A child's unit has been closed, or a child that was reserved came to nothing. The last one, of a
         * request that has ended, closes the root's unit.
         *
         * @param child the guard, or null if there never was one
         */
        void release(GuardedWriter child) {
            ScheduledFuture<?> deadline;
            synchronized (this) {
                if (child != null && open != null) {
                    open.remove(child);
                }
                pending--;
                if (!ownerEnded || finished || pending != 0) {
                    return;
                }
                finished = true;
                deadline = this.deadline;
                this.deadline = null;
            }
            if (deadline != null) {
                deadline.cancel(false);
            }
            closeUnit(root.unit);
        }

        /** The request has ended and nothing is inside the root's unit. */
        void ownerQuiet() {
            List<GuardedWriter> left = null;
            synchronized (this) {
                ownerEnded = true;
                if (pending != 0) {
                    if (waits()) {
                        return;
                    }
                    left = open;
                    open = null;
                }
                finished = true;
            }
            if (left == null) {
                closeUnit(root.unit);
            } else {
                expire(left);
            }
        }

        /** Sets the deadline. False if there is to be none, or none can be set: the family ends now. */
        private boolean waits() {
            if (settings.graceNanos <= 0) {
                return false;
            }
            try {
                ScheduledExecutorService timer = GuardedWriter.timer;
                deadline = (timer != null ? timer : Deadlines.TIMER).schedule(this,
                        settings.graceNanos,
                        TimeUnit.NANOSECONDS);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        /** The deadline, on the timer's thread. */
        @Override
        public void run() {
            List<GuardedWriter> left;
            synchronized (this) {
                if (finished) {
                    return;
                }
                finished = true;
                deadline = null;
                left = open;
                open = null;
            }
            // From here this thread owns the end of the family. Ending it calls the other library, which may
            // block, so it is done on a thread of its own; if there cannot be one, here.
            Runnable expiry = () -> expire(left);
            try {
                starter.accept(expiry);
            } catch (Throwable t) {
                expiry.run();
            }
        }

        /**
         * Ends a family whose children were not all closed in time. The caller has set {@link #finished}, so it
         * is the only one that touches the root's unit, which is quiet. Nothing is thrown.
         */
        private void expire(List<GuardedWriter> left) {
            try {
                root.unit.addProperty(ServerMetrics.INCOMPLETE, "true");
            } catch (Throwable t) {
                warn("{} could not be marked incomplete", root.unit, t);
            }
            for (GuardedWriter child : left) {
                try {
                    // Once for each, whoever asks: a child the application is closing now has ended already.
                    child.end();
                } catch (Throwable t) {
                    warn("A child of {} could not be ended", root.unit, t);
                }
            }
            closeUnit(root.unit);
        }
    }

    /** The family of this guard, made if it is a root that has none. With the monitor held. */
    private Family family() {
        if (link instanceof Family family) {
            return family;
        }
        var family = new Family(this, (Settings) link);
        link = family;
        return family;
    }

    /**
     * A property value as the unit is given it: as it is if it is text or a boxed primitive, otherwise its text,
     * made now. Application code runs here, so never with the monitor held: not by this guard, which has not
     * taken it yet, and not by the caller, who is refused as a record refuses it. (Two callers each holding
     * their writer while a value of theirs writes to the other's would otherwise wait for each other for good.)
     * What the value's {@code toString} throws is the caller's.
     */
    private Object storable(Object value) {
        Class<?> type = value.getClass();
        if (type == String.class
                || type == Integer.class
                || type == Long.class
                || type == Boolean.class
                || type == Double.class
                || type == Float.class
                || type == Short.class
                || type == Byte.class
                || type == Character.class) {
            return value;
        }
        if (Thread.holdsLock(this)) {
            throw new IllegalStateException(
                    "The monitor of a MetricsWriter must not be held to add a property whose value must be "
                            + "converted to text");
        }
        return String.valueOf(value.toString());
    }

    /** True, and nothing is asked of the unit: it was asked once, when it was adopted. */
    @Override
    public boolean isEnabled() {
        return true;
    }

    // ---- counts

    @Override
    public void addCount(String name, double value) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                unit.addCount(name, value);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    @Override
    public void addCount(String name, double value, MetricUnit unit) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                this.unit.addCount(name, value, unit);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    @Override
    public void addCount(String name, double sum, MetricUnit unit, int samples) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                this.unit.addCount(name, sum, unit, samples);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    @Override
    public void addCount(CountKey key, double value) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                unit.addCount(key, value);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    @Override
    public void addCount(CountKey key, double sum, int samples) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                unit.addCount(key, sum, samples);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    // ---- times

    @Override
    public void addTime(String name, Duration time) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                unit.addTime(name, time);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    @Override
    public void addTimeNanos(String name, long nanos) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                unit.addTimeNanos(name, nanos);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    @Override
    public void addTimeNanos(String name, long totalNanos, int samples) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                unit.addTimeNanos(name, totalNanos, samples);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    @Override
    public void addTime(TimeKey key, Duration time) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                unit.addTime(key, time);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    @Override
    public void addTimeNanos(TimeKey key, long nanos) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                unit.addTimeNanos(key, nanos);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    @Override
    public void addTimeNanos(TimeKey key, long totalNanos, int samples) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                unit.addTimeNanos(key, totalNanos, samples);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    /**
     * The timer adds its time through this guard when it is closed, so a timer that outlives the unit of work
     * adds nothing. The unit is not asked for a timer of its own: that one would call the unit past the guard.
     */
    @Override
    public MetricsTimer startTimer(String name) {
        if (ended) {
            return MetricsTimer.none();
        }
        try {
            return MetricsTimer.start(this, name);
        } catch (Throwable t) {
            report(t);
            return MetricsTimer.none();
        }
    }

    @Override
    public MetricsTimer startTimer(TimeKey key) {
        if (ended) {
            return MetricsTimer.none();
        }
        try {
            return MetricsTimer.start(this, key);
        } catch (Throwable t) {
            report(t);
            return MetricsTimer.none();
        }
    }

    // ---- levels

    @Override
    public void addLevel(String name, double value) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                unit.addLevel(name, value);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    @Override
    public void addLevel(String name, double value, MetricUnit unit) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                this.unit.addLevel(name, value, unit);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    @Override
    public void addLevel(String name, double sum, MetricUnit unit, int samples) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                this.unit.addLevel(name, sum, unit, samples);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    @Override
    public void addLevel(LevelKey key, double value) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                unit.addLevel(key, value);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    @Override
    public void addLevel(LevelKey key, double sum, int samples) {
        if (ended) {
            return;
        }
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                unit.addLevel(key, sum, samples);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    // ---- properties

    @Override
    public void addProperty(String name, Object value) {
        if (ended || value == null) {
            return;
        }
        Object text = storable(value);
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                unit.addProperty(name, text);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    @Override
    public void addProperty(PropertyKey key, Object value) {
        if (ended || value == null) {
            return;
        }
        Object text = storable(value);
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return;
            }
            try {
                unit.addProperty(key, text);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
    }

    // ---- lifetime

    /**
     * A child of the unit, behind a guard of its own that its creator closes. If the unit has ended, or cannot
     * make a child, or makes one that records nothing, the child is the writer that records nothing.
     */
    @Override
    public MetricsWriter newChild() {
        return child(null);
    }

    @Override
    public MetricsWriter newChild(MetricsGroup group) {
        // A writer that has ended looks at none of its arguments.
        if (ended) {
            return MetricsRecord.disabled();
        }
        return child(Objects.requireNonNull(group, "group"));
    }

    /**
     * @param group the group of the child, or null for {@link MetricsWriter#newChild()}
     */
    private MetricsWriter child(MetricsGroup group) {
        if (ended) {
            return MetricsRecord.disabled();
        }
        MetricsWriter child = null;
        Family family = null;
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return MetricsRecord.disabled();
            }
            try {
                // The child is counted before it exists: from here the family waits for it, or for word
                // that it came to nothing.
                Family reserved = family();
                if (reserved.reserve()) {
                    family = reserved;
                    child = group == null ? unit.newChild() : unit.newChild(group);
                    if (child == null) {
                        failure = fail(new NullPointerException("newChild() returned null"));
                    }
                }
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
        if (family == null) {
            // The family has ended, or could not be made: nothing was counted.
            return MetricsRecord.disabled();
        }
        // The child is ours from here: closed now if it cannot be used, otherwise when its creator closes it.
        GuardedWriter guard = child == null ? null : adopt(child, true, CHILD, family);
        if (guard == null) {
            family.release(null);
            return MetricsRecord.disabled();
        }
        // From here the guard has the child's place in the family, and gives it back when its unit is closed.
        boolean published;
        try {
            published = family.publish(guard);
        } catch (Throwable t) {
            published = false;
            warn("A child of {} could not be kept; it is closed and records nothing", unit, t);
        }
        if (!published) {
            // The deadline came while the child was being made. Ending it closes its unit and releases it.
            guard.end();
            return MetricsRecord.disabled();
        }
        return guard;
    }

    /**
     * A unit of work of its own, from the factory, behind a guard of its own that its creator closes. The unit
     * of this guard is not asked: it may have been closed, and the factory can be called at any time. If the
     * factory fails, or opens a unit that records nothing, this is the writer that records nothing.
     */
    @Override
    public MetricsWriter newUnitOfWork() {
        Settings settings;
        synchronized (this) {
            settings = link instanceof Family family ? family.settings : (Settings) link;
        }
        MetricsWriterFactory factory = settings.factory;
        if (factory == null) {
            return MetricsRecord.disabled();
        }
        MetricsWriter opened;
        try {
            opened = factory.open();
        } catch (Throwable t) {
            warn("{} could not open a unit of work", unit, t);
            return MetricsRecord.disabled();
        }
        if (opened == null) {
            warn("The factory of {} returned null for a unit of work", unit, null);
            return MetricsRecord.disabled();
        }
        GuardedWriter guard = adopt(opened, true, 0, settings);
        return guard != null ? guard : MetricsRecord.disabled();
    }

    /** Ends a child or a unit of work of its own. On a request's unit, which is on loan, does nothing. */
    @Override
    public void close() {
        if (owned) {
            end();
        }
    }

    /**
     * What the factory's writer says is underneath it, or null once the unit of work has ended. What comes back
     * is used on its own terms: the guard no longer stands in front of it.
     */
    @Override
    public <T> T unwrap(Class<T> type) {
        if (ended) {
            return null;
        }
        T result = null;
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return null;
            }
            try {
                result = unit.unwrap(type);
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
        return result;
    }

    @Override
    public String toString() {
        return "GuardedWriter[" + (ended ? "ended, " : "") + unit.getClass().getName() + "]";
    }
}
