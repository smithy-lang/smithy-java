/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * The metrics of one unit of work, such as one request: counts, times, levels and properties, written by whoever
 * takes part in the work and handed to a {@link MetricsSink} when the work ends. It can also be read: by a sink
 * once it is closed, and before that by whoever holds it.
 *
 * <pre>{@code
 * var metrics = context.metrics();
 * metrics.addCount("ItemsOrdered", items.size());
 * try (var timer = metrics.startTimer("InventoryTime")) {
 *     inventory.reserve(items);
 * }
 * }</pre>
 *
 * <h2>Entries</h2>
 * A kind and a name identify an entry, within a group (see Children below; everything is in the default group
 * unless a child was made with another). Adding a count, a time or a level to an entry that exists adds to its
 * sum and to its number of samples. Adding a property replaces its value.
 *
 * <p>An entry is reported in the unit of its first write. A later value in another unit is converted, so kilobytes
 * can be added to bytes. The sum is kept in that unit too, or, if the record's layout has a key for the entry, in
 * the unit of the key. Sums of counts and levels are doubles. Totals of times are kept in nanoseconds, exactly unless
 * a time was given as a {@code double}. An addition that an entry cannot hold is refused with an exception and
 * leaves the entry as it was: a unit that cannot be converted to the entry's or to that of its key in the record's
 * layout ({@code IllegalArgumentException}), more than {@code Integer.MAX_VALUE} samples, or a total time beyond
 * the range of a {@code long} ({@code ArithmeticException}).
 *
 * <p>If the sink asks for it ({@link MetricsSink#wantsCalls()}), an entry also keeps the individual calls that made
 * its sum. Their order is kept within one entry, not between two.
 *
 * <p>An observation ({@link #addObservation}) is an entry by itself: it carries dimensions, it is never added to
 * another, and there may be many of one name.
 *
 * <h2>Disabled and closed records</h2>
 * {@link #disabled()} is the record to use when nobody listens. Every method of it that writes returns at once:
 * nothing is stored, allocated or timed, and arguments are not looked at; its children and units of work are
 * itself. A record that has been closed ignores writes in the same way, so a thread that outlives the unit of work may keep its reference and is not failed for using it. A write
 * that is under way when a handle is closed is dropped or still lands, up to the delivery: from then on nothing
 * changes.
 *
 * <h2>Names and keys</h2>
 * Every write and read takes a name or a {@link MetricKey}, a constant that carries the name. The two reach the
 * same entry, so code that uses keys and code that uses names can share a record.
 *
 * <h2>Threads</h2>
 * Every method may be called from any thread. Writes lock the record's monitor, and so do reads of a record that
 * is still open; a caller making many additions at once may hold the monitor around them
 * ({@code synchronized (record)}) to acquire it once; the monitor of a child is not the record's, and holding it
 * does nothing. Neither the sink nor a visitor is called with the monitor
 * held, and neither a record nor a child of it may be closed while holding it. A record that has been delivered
 * no longer changes and is read without locking.
 *
 * <h2>Children</h2>
 * {@link #newChild()} gives another handle on this record, with a close of its own, for a part of the work that
 * is done somewhere else or ends at another time. It is a {@code MetricsRecord} too, so code that takes one can be
 * given either. What a child writes adds to the record's entries: a count added through a child is the record's
 * count. A child made with {@link #newChild(MetricsGroup)} writes to the entries of its group, which the record
 * keeps apart and a sink reads with {@link #groups()}. A child reads what it writes to: the entries of its group.
 * Everything else that can be asked of it, such as when the work started, is the record's.
 *
 * <p>The record goes to its sink when it and every child have been closed, on the thread that makes the last of
 * those closes. A child that is never closed does not keep the record for good: when the record itself is closed
 * with a child open, a deadline is set, a grace period away ({@link MetricsLayout#childGrace}, five seconds
 * unless set). If the deadline comes before the last child's close, the record is delivered as it is, and says
 * so with {@link #isComplete()}; if the close comes first, the record is delivered whole.
 *
 * <p>A child that was dropped without a close is also looked for by itself, and so is a record that was opened
 * with {@link #open} or {@link #newUnitOfWork()}: when the garbage collector finds one, {@link MetricsSink#leaked}
 * says where it was made, also while the record is still open. A sample of them is watched, 10 a second unless
 * {@code -Dsmithy.java.metrics.leakSampling} says otherwise. This changes nothing about the delivery.
 *
 * <p>Work that goes on after the record has ended is not a child. {@link #newUnitOfWork()} starts a record of
 * its own for it.
 */
public abstract sealed class MetricsRecord implements AutoCloseable permits UnitRecord, ChildRecord {

    // Every method that writes is abstract, the short forms too. If one of them called another from here, the call
    // in it would be one call site for the whole JVM, which a single child would make slower for every record.

    MetricsRecord() {}

    /**
     * Opens a record. It is handed to {@code sink} when it has been closed and has no child open.
     */
    public static MetricsRecord open(MetricsSink sink) {
        return UnitRecord.openWatched(Objects.requireNonNull(sink, "sink"), null);
    }

    /**
     * Opens a record that only the holder of {@code key} can close, with {@link #close(Object)}. Its
     * {@link #close()} does nothing, so the record can be lent to code that must not end it: a server lends each
     * request's record to the handler this way.
     *
     * @param key any object; compared by identity
     */
    public static MetricsRecord open(MetricsSink sink, Object key) {
        Objects.requireNonNull(sink, "sink");
        return UnitRecord.openWatched(sink, Objects.requireNonNull(key, "key"));
    }

    /**
     * The record that records nothing. There is one; it has no sink and is never open.
     */
    public static MetricsRecord disabled() {
        return UnitRecord.DISABLED;
    }

    /**
     * Whether anything written to this record can reach a sink. False only for {@link #disabled()}. Use it to skip
     * computing a value that nobody will read.
     */
    public abstract boolean isEnabled();

    /**
     * Whether the record's own writer still accepts writes: true from {@link #open} until its owner closes it.
     * A record that has been closed while a child is open is not open, and not delivered yet.
     */
    public abstract boolean isOpen();

    /**
     * Whether the individual calls of a kind are kept, because the sink asked for them
     * ({@link MetricsSink#wantsCalls()}). If not, {@link #findAll} and a visitor see one sum for each entry of that
     * kind.
     */
    public abstract boolean keepsCalls(MetricKind kind);

    // ---- counts

    /** Adds to a count of things that happened. */
    public abstract void addCount(String name, double value);

    /**
     * Adds to a count, in a unit.
     *
     * @throws IllegalArgumentException if the unit cannot be converted to the entry's, or to that of its key in the
     *         record's layout, or is {@link MetricUnit#RATIO}
     */
    public abstract void addCount(String name, double value, MetricUnit unit);

    /**
     * Adds several values at once, for an adapter that already holds a sum.
     *
     * @param sum the sum of the values
     * @param samples how many values the sum is of; at least 1
     */
    public abstract void addCount(String name, double sum, MetricUnit unit, int samples);

    /** Adds to a count of things that happened, in the unit of the key. */
    public abstract void addCount(CountKey key, double value);

    /**
     * Adds several values at once, for an adapter that already holds a sum.
     *
     * @param samples how many values the sum is of; at least 1
     */
    public abstract void addCount(CountKey key, double sum, int samples);

    // ---- times

    /** Adds how long something took. */
    public abstract void addTime(String name, Duration time);

    public abstract void addTimeNanos(String name, long nanos);

    /**
     * Adds several times at once, for an adapter that already holds a sum.
     *
     * @param samples how many times the total is of; at least 1
     */
    public abstract void addTimeNanos(String name, long totalNanos, int samples);

    /** Adds how long something took. */
    public abstract void addTime(TimeKey key, Duration time);

    public abstract void addTimeNanos(TimeKey key, long nanos);

    /**
     * Adds several times at once, for an adapter that already holds a sum.
     *
     * @param samples how many times the total is of; at least 1
     */
    public abstract void addTimeNanos(TimeKey key, long totalNanos, int samples);

    /**
     * Adds how long something took, given in a unit. It is added in nanoseconds, rounded to the nearest. If this is
     * the entry's first write, a sink can see the unit ({@link Metric.Time#firstUnit()}).
     *
     * @throws IllegalArgumentException if {@code unit} is not a unit of time or the value is not a number
     * @throws ArithmeticException if the nanoseconds do not fit a {@code long}
     */
    public abstract void addTime(String name, double value, MetricUnit unit);

    /**
     * Adds several times at once, given in a unit.
     *
     * @param samples how many times the total is of; at least 1
     */
    public abstract void addTime(String name, double total, MetricUnit unit, int samples);

    /** Adds how long something took, given in a unit, as {@link #addTime(String, double, MetricUnit)} does. */
    public abstract void addTime(TimeKey key, double value, MetricUnit unit);

    /**
     * Adds several times at once, given in a unit.
     *
     * @param samples how many times the total is of; at least 1
     */
    public abstract void addTime(TimeKey key, double total, MetricUnit unit, int samples);

    /**
     * Starts timing. Closing the timer adds the elapsed time under {@code name}.
     *
     * <pre>{@code
     * try (var timer = metrics.startTimer("InventoryTime")) {
     *     inventory.reserve(items);
     * }
     * }</pre>
     */
    public abstract MetricsTimer startTimer(String name);

    /** Starts timing. Closing the timer adds the elapsed time to the entry of {@code key}. */
    public abstract MetricsTimer startTimer(TimeKey key);

    // ---- levels

    /** Adds a sample of a value that goes up and down, such as a queue depth. */
    public abstract void addLevel(String name, double value);

    public abstract void addLevel(String name, double value, MetricUnit unit);

    /**
     * Adds several samples at once, for an adapter that already holds a sum.
     *
     * @param samples how many samples the sum is of; at least 1
     */
    public abstract void addLevel(String name, double sum, MetricUnit unit, int samples);

    /** Adds a sample of a value that goes up and down, in the unit of the key. */
    public abstract void addLevel(LevelKey key, double value);

    /**
     * Adds several samples at once, for an adapter that already holds a sum.
     *
     * @param samples how many samples the sum is of; at least 1
     */
    public abstract void addLevel(LevelKey key, double sum, int samples);

    // ---- observations

    /**
     * Records a value by itself, with what it is about. Values of the same name are not added up: each is kept, in
     * the order recorded, and costs an object. For most measurements a count, a time or a level is what you want.
     *
     * <pre>{@code
     * metrics.addObservation("CacheHitRate", 0.93, MetricUnit.RATIO, new MetricsDimension("Cache", "Prices"));
     * }</pre>
     *
     * @param dimensions kept in this order; a name may repeat
     */
    public abstract void addObservation(String name, double value, MetricUnit unit, MetricsDimension... dimensions);

    /**
     * Records a value of several samples by itself.
     *
     * @param value for {@link MetricUnit#RATIO} the ratio over all the samples, otherwise their sum
     * @param samples how many samples the value is of; at least 1
     */
    public abstract void addObservation(
            String name,
            double value,
            MetricUnit unit,
            int samples,
            MetricsDimension... dimensions
    );

    // ---- properties

    /**
     * Sets a property: text about the unit of work. The last value set for a name wins. A null value is ignored.
     *
     * <p>A value whose class is exactly {@code String} or a boxed primitive is kept as given and turned into text
     * the first time it is read, so recording a number does not allocate its text unless a sink wants it. Any
     * other value is turned into text here, with its {@code toString}, on the calling thread.
     *
     * @throws IllegalStateException if the value has to be turned into text here and the calling thread holds the
     *         record's monitor
     */
    public abstract void addProperty(String name, Object value);

    /**
     * Sets a property, as {@link #addProperty(String, Object)} does.
     *
     * @throws IllegalStateException if the value has to be turned into text here and the calling thread holds the
     *         record's monitor
     */
    public abstract void addProperty(PropertyKey key, Object value);

    // ---- lifetime

    /**
     * Another handle on this record, with a close of its own. What it writes adds to this record's entries,
     * and the record goes to its sink when it and every child have been closed. Whoever makes a child closes it.
     *
     * <p>The child is in the default group, also when it is made from a child with a group. A child that is open
     * may make another after the record's owner has closed it, until the record is delivered; the record waits for
     * that one too, until the same deadline.
     *
     * @return the child, or {@link #disabled()} if this is the disabled record or this handle has been closed
     */
    public abstract MetricsRecord newChild();

    /**
     * A child that writes to the entries of {@code group} in this record. Every child of an equal group writes
     * to the same entries. A sink reads them with {@link #groups()}.
     *
     * @return the child, or {@link #disabled()} if this is the disabled record or this handle has been closed
     */
    public abstract MetricsRecord newChild(MetricsGroup group);

    /**
     * Starts a unit of work of its own, for work with an end of its own: a new record with the same sink and
     * the same grace period, which has this record as its {@link #parent()}. It starts empty. This record does
     * not wait for it and it does not keep this record open. It follows the same rules as any record: it goes
     * to the sink when it and its own children have been closed. It may be started at any time, also after
     * this record has been closed. Whoever starts it closes it.
     *
     * @return the record, or {@link #disabled()} if this is the disabled record
     */
    public abstract MetricsRecord newUnitOfWork();

    /**
     * Ends the unit of work for its owner. The record goes to its sink, on the calling thread, unless a child
     * is still open: then it goes when the last child is closed, on that thread, or when the grace period runs
     * out. Only the first call does anything. What the sink throws is thrown from here.
     *
     * <p>Does nothing on a record opened with a key ({@link #open(MetricsSink, Object)}): such a record is on loan
     * and is closed by its owner.
     *
     * @throws IllegalStateException if the calling thread holds the record's monitor, since the sink would then be
     *         called with it held
     */
    public abstract void close();

    /**
     * Ends a unit of work opened with {@link #open(MetricsSink, Object)}. Does nothing if {@code key} is not the
     * key the record was opened with.
     *
     * @throws IllegalStateException if the calling thread holds the record's monitor
     */
    public abstract void close(Object key);

    // ---- reading

    /** The record this one was started from with {@link #newUnitOfWork()}, or null. It may be open or closed. */
    public abstract MetricsRecord parent();

    /** The outermost ancestor: the record this one descends from that has no parent, or this record. */
    public abstract MetricsRecord root();

    /**
     * The groups that children of this record were made with, other than {@link MetricsGroup#DEFAULT}, in the
     * order they were first used. The list cannot be changed and allocates nothing. The entries of a group are
     * read with {@link #forEach(MetricsGroup, MetricsVisitor)} or {@link #metrics(MetricsGroup)}; every other
     * method that reads this record reads the default group.
     */
    public abstract List<MetricsGroup> groups();

    /**
     * Visits every entry of a group, in the order they were first written; with {@link MetricsGroup#DEFAULT},
     * as {@link #forEach(MetricsVisitor)} does. Nothing is visited for a group this record does not have.
     *
     * @throws IllegalStateException if the record has not been delivered and the calling thread holds its
     *         monitor
     */
    public abstract void forEach(MetricsGroup group, MetricsVisitor visitor);

    /** A copy of the entries of a group, in the order {@link #forEach(MetricsGroup, MetricsVisitor)} visits them. */
    public abstract List<Metric> metrics(MetricsGroup group);

    /**
     * Whether every child had been closed when the record was delivered. False if the record's owner closed it,
     * a child stayed open, and the record was delivered without it: when the grace period was over, or at once
     * if there is no grace period or no deadline could be set. The record then holds what had been written
     * until then.
     *
     * <p>This says how the record was when it was delivered, not how many children are open now. Until the
     * record has been delivered, whatever is open, this is true, {@link #unclosedChildren()} is zero and
     * {@link #unclosedChildSites()} is empty. Afterwards they say how it was then, and do not change when a
     * child is closed.
     */
    public abstract boolean isComplete();

    /** How many children were still open when the record was delivered. */
    public abstract int unclosedChildren();

    /**
     * Where children that were still open when the record was delivered were made: one {@code Throwable} for each
     * child that was watched and whose place is still known. By default a sample is watched, so the list is mostly
     * empty. Run the JVM with
     * {@code -Dsmithy.java.metrics.leakSampling=all} to have every child; that costs each a stack trace, so it is
     * for finding the place, not for production. A child that was garbage collected before the record was
     * delivered may be missing: that is a leak of its own ({@link MetricsSink#leaked}).
     */
    public abstract List<Throwable> unclosedChildSites();

    /** The wall-clock time at which the record was opened. */
    public abstract Instant startTime();

    /** {@link System#nanoTime()} as read when the record was opened, for timing against the same start. */
    public abstract long startNanos();

    /**
     * From open until the record was delivered, or to now if it has not been. Zero for the disabled record.
     */
    public abstract Duration duration();

    /** The value of a property as text, or null if it was not set. */
    public abstract String property(String name);

    /** The value of a property as text, or null if it was not set. */
    public abstract String property(PropertyKey key);

    /** The total of a time, or null if it was not recorded. */
    public abstract Duration time(String name);

    /** The total of a time, or null if it was not recorded. */
    public abstract Duration time(TimeKey key);

    /** The total of a time in nanoseconds, or 0 if it was not recorded. Unlike {@link #time}, allocates nothing. */
    public abstract long timeNanos(String name);

    /** The total of a time in nanoseconds, or 0 if it was not recorded. Unlike {@link #time}, allocates nothing. */
    public abstract long timeNanos(TimeKey key);

    /** The sum of a count in the unit of its first write, or 0 if it was not recorded. {@link #find} says the unit. */
    public abstract double count(String name);

    /**
     * The sum of a count in the unit of the key, or 0 if it was not recorded.
     *
     * @throws IllegalArgumentException if it was recorded by name in a unit that cannot be converted to the key's,
     *         in a record without a layout that has the key
     */
    public abstract double count(CountKey key);

    /**
     * One entry, with its number of samples and its unit.
     *
     * @param kind {@code Metric.Count.class}, {@code Metric.Time.class}, {@code Metric.Level.class} or
     *        {@code Metric.Property.class}
     * @return the entry, or null if there is none of that kind and name
     * @throws IllegalArgumentException for {@code Metric.Observation.class}, of which there may be many: use
     *         {@link #findAll}
     */
    public abstract <M extends Metric> M find(Class<M> kind, String name);

    /**
     * Everything recorded under a kind and a name, in the order it was. For a count, a time or a level whose calls are
     * kept ({@link #keepsCalls}) one element for each call, otherwise one with the sum. For
     * {@code Metric.Observation.class} one for each observation, for a property its value.
     *
     * @return a list that cannot be changed; empty if there is nothing of that kind and name
     */
    public abstract <M extends Metric> List<M> findAll(Class<M> kind, String name);

    /** The whole entry of a count, or null if it was not recorded. */
    public abstract Metric.Count find(CountKey key);

    /** The whole entry of a time, or null if it was not recorded. */
    public abstract Metric.Time find(TimeKey key);

    /** The whole entry of a level, or null if it was not recorded. */
    public abstract Metric.Level find(LevelKey key);

    /** The whole entry of a property, or null if it was not set. */
    public abstract Metric.Property find(PropertyKey key);

    /**
     * Visits every entry of the default group: first those of the record's {@link MetricsLayout}, if it was
     * opened by one, in the order of the layout, then the others in the order they were first written. The
     * entries of another group are visited with {@link #forEach(MetricsGroup, MetricsVisitor)}. Observations come
     * last. On a child, the entries are those of its group. A record that
     * has been delivered is walked as it is: the walk allocates nothing, except the text of a number recorded
     * as a property, the first time it is read. A record that has not been delivered, its owner having closed
     * it or not, is copied first, and the visitor sees the entries as they were at that moment.
     *
     * <p>The visitor is not called with the record's monitor held, so the caller must not hold it either. That
     * is checked until the record has been delivered; afterwards, where a sink does its walk, it is the
     * caller's to observe.
     *
     * @throws IllegalStateException if the record has not been delivered and the calling thread holds its
     *         monitor
     */
    public abstract void forEach(MetricsVisitor visitor);

    /** A copy of the entries, in the order {@link #forEach} visits them: the sum of each, and every observation. */
    public abstract List<Metric> metrics();
}
