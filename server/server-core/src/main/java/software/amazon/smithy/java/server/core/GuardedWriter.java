/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.time.Duration;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.metrics.LevelKey;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsTimer;
import software.amazon.smithy.java.metrics.MetricsWriter;
import software.amazon.smithy.java.metrics.MetricsWriterFactory;
import software.amazon.smithy.java.metrics.PropertyKey;
import software.amazon.smithy.java.metrics.TimeKey;

/**
 * What the application holds in place of a unit of work that a {@link MetricsWriterFactory} opened. It stands
 * between the application and the factory's writer so that the server can promise each side something, whatever
 * the other does.
 *
 * <p>To the application, what {@link MetricsWriter} says: any thread may write; a write after the unit of work
 * has ended is dropped without a look at its arguments; the request's writer is on loan and its {@code close()}
 * does nothing; and nothing the factory's writer throws reaches the caller (it is logged, the first time for
 * each unit).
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
 * call has returned.
 *
 * <p>No code of the application runs with the monitor held: a property value is turned into text before it is
 * taken, as {@link MetricsRecord} does. The logger is not called with it held either.
 *
 * <p>The monitor is the guard's own, as a record's is, so application code may hold it around several calls. The
 * pipeline does for its own batch, which it admits with {@link #begin} and {@link #finish} and writes to
 * {@link #unit} directly.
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

    /**
     * The factory's writer, or a child of one. Called only between {@link #begin} and {@link #finish}, except
     * for its {@code close()}.
     */
    final MetricsWriter unit;
    /** Whether {@link #close()} ends the unit: true for a child, false for a request's, which is on loan. */
    private final boolean owned;
    /**
     * Written once, under the monitor. Volatile so that a write to a unit that has ended is dropped before
     * anything about it is looked at, without taking the monitor.
     */
    private volatile boolean ended;

    // Guarded by the monitor.
    /** The unit is inside a call. */
    private boolean busy;
    /** The end came while the unit was busy: the call under way closes it when it has returned. */
    private boolean closePending;
    /** The unit called back into this guard, which has not been logged yet. */
    private boolean nestedPending;
    /** A failure of this unit has been logged, or is about to be: a writer that is broken fails every write. */
    private boolean complained;

    private GuardedWriter(MetricsWriter unit, boolean owned) {
        this.unit = unit;
        this.owned = owned;
    }

    /**
     * Takes charge of a unit of work that a factory or a unit has just handed over: from here it is closed
     * exactly once, whatever happens. Nothing is thrown.
     *
     * @param owned whether the guard's own {@code close()} is to end the unit
     * @return the guard, or null if the unit cannot be used or records nothing, in which case it has been closed
     */
    static GuardedWriter adopt(MetricsWriter unit, boolean owned) {
        try {
            if (unit.isEnabled()) {
                return new GuardedWriter(unit, owned);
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
            if (!complained) {
                complained = true;
                nestedPending = true;
            }
            return false;
        }
        busy = true;
        return true;
    }

    /** @return what {@link #after} is to do once the monitor has been let go; 0 for nothing */
    int finish() {
        busy = false;
        int after = (closePending ? CLOSE : 0) | (nestedPending ? NESTED : 0);
        closePending = false;
        nestedPending = false;
        return after;
    }

    /** @return the failure if it is the one to log for this unit, otherwise null */
    Throwable fail(Throwable failure) {
        if (complained) {
            return null;
        }
        complained = true;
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
            closeUnit(unit);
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
                if (!complained) {
                    complained = true;
                    nestedPending = true;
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

    /** Whether the unit has been told to end, or is about to be. */
    boolean isEnded() {
        return ended;
    }

    /**
     * The owner's close: ends the unit of work, once. The unit's {@code close()} is called here unless this
     * thread is inside a call on the unit, in which case that call makes it when it has returned.
     */
    void end() {
        synchronized (this) {
            if (ended) {
                return;
            }
            // Nothing more is admitted.
            ended = true;
            if (busy) {
                closePending = true;
                return;
            }
        }
        closeUnit(unit);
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
        if (ended) {
            return MetricsRecord.disabled();
        }
        MetricsWriter child = null;
        Throwable failure = null;
        int after;
        synchronized (this) {
            if (!begin()) {
                return MetricsRecord.disabled();
            }
            try {
                child = unit.newChild();
                if (child == null) {
                    failure = fail(new NullPointerException("newChild() returned null"));
                }
            } catch (Throwable t) {
                failure = fail(t);
            }
            after = finish();
        }
        if (failure != null || after != 0) {
            after(failure, after);
        }
        if (child == null) {
            return MetricsRecord.disabled();
        }
        // The child is ours from here: closed now if it cannot be used, otherwise when its creator closes it.
        GuardedWriter guard = adopt(child, true);
        return guard != null ? guard : MetricsRecord.disabled();
    }

    /** Ends a child. On a request's unit, which is on loan, does nothing: the server ends that one. */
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
