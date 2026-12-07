/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.time.Duration;

/**
 * Where the metrics of one unit of work, such as one request, are written: counts, times, levels and properties,
 * by whoever takes part in the work.
 *
 * <pre>{@code
 * var metrics = context.metrics();
 * metrics.addCount(ITEMS, items.size());
 * try (var timer = metrics.startTimer(INVENTORY)) {
 *     inventory.reserve(items);
 * }
 * }</pre>
 *
 * <p>A writer cannot be read. What is written goes wherever the implementation sends it. The implementation of
 * this library is {@link MetricsRecord}, which keeps the entries and hands itself to a {@link MetricsSink} when
 * the work ends; another, made by a {@link MetricsWriterFactory}, may write each entry straight through to a
 * metrics library of its own. {@link #unwrap} reaches what is underneath.
 *
 * <h2>Entries</h2>
 * A kind and a name identify an entry, within a group. Every write takes a name or a {@link MetricKey}, a constant that carries
 * the name, the kind and the unit; the two reach the same entry. What becomes of two writes to one entry is the
 * rule of where they go. In a {@link MetricsRecord}, adding a count, a time or a level to an entry that exists
 * adds to its sum and to its number of samples, and adding a property replaces its value; a writer that goes
 * somewhere else passes each write on, and the other metrics library does with it what it does.
 *
 * <h2>Using a writer</h2>
 * <ul>
 * <li>Every method may be called from any thread.
 * <li>A write after the unit of work has ended is dropped. It does not fail, so a thread that outlives the work
 *     may keep its reference.
 * <li>A writer you made with {@link #newChild()} or {@link #newUnitOfWork()}, or opened, is yours to close. One
 *     you were given is whoever's opened it. The writer a server gives a request is on loan: its
 *     {@link #close()} does nothing. Other writers are protected from a borrower's close only if their owner saw
 *     to it, as {@link MetricsRecord#open(MetricsSink, Object)} does.
 * <li>A child is part of the unit of work it was made from: what it writes is reported with that unit, and the
 *     unit is reported when it and every child have been closed. Work with an end of its own is not a child:
 *     start it with {@link #newUnitOfWork()}.
 * <li>{@link #disabled()} is the writer to use when nobody listens. Every method of it returns at once.
 * <li>Every addition is passed on with its number of samples. A writer that goes to another metrics library can
 *     fail to: what that library refuses or cannot take is lost, and the caller is not told.
 * </ul>
 * A server makes these true for the writer it gives a request, whatever is underneath: any thread may write,
 * late writes are dropped, the request's writer is on loan, and what the writer underneath throws does not reach
 * the caller.
 *
 * <h2>Implementing a writer</h2>
 * An implementation writes the three additions that take a number of samples, {@link #addProperty(String, Object)},
 * {@link #newChild()}, {@link #newChild(MetricsGroup)}, {@link #newUnitOfWork()} and {@link #close()}; every
 * other method that writes has a default that calls one of those, a key being its name and its unit. An
 * implementation that can do better with a key overrides the methods that take one. The default
 * {@link #isEnabled()} is true, and the default {@link #unwrap} gives the writer itself if it is of the type.
 *
 * <p>A writer made by a {@link MetricsWriterFactory} for a server needs nothing more: the server never calls it
 * from two threads at once and never after its {@code close()}, which it calls once. See
 * {@link MetricsWriterFactory}.
 *
 * <p>An implementation that is used directly has to keep the promises of the list above itself. Note what the
 * defaults do: one that takes a key reads the key, and {@link #addTime(String, Duration)} reads the duration,
 * before the implementation is asked, and {@link #startTimer} starts a timer unless {@link #isEnabled()} is
 * false. An implementation that must look at nothing once it has ended overrides them, as {@link MetricsRecord}
 * does.
 */
public interface MetricsWriter extends AutoCloseable {

    /**
     * The writer that records nothing: {@link MetricsRecord#disabled()}. There is one.
     */
    static MetricsWriter disabled() {
        return MetricsRecord.disabled();
    }

    /**
     * Whether anything written here can reach anybody. Use it to skip computing a value that nobody will read.
     */
    default boolean isEnabled() {
        return true;
    }

    // ---- counts

    /** Adds to a count of things that happened. */
    default void addCount(String name, double value) {
        addCount(name, value, MetricUnit.ONE, 1);
    }

    default void addCount(String name, double value, MetricUnit unit) {
        addCount(name, value, unit, 1);
    }

    /**
     * Adds several values at once, for an adapter that already holds a sum.
     *
     * @param sum the sum of the values
     * @param samples how many values the sum is of; at least 1
     */
    void addCount(String name, double sum, MetricUnit unit, int samples);

    /** Adds to a count of things that happened, in the unit of the key. */
    default void addCount(CountKey key, double value) {
        addCount(key, value, 1);
    }

    /**
     * Adds several values at once, for an adapter that already holds a sum.
     *
     * @param samples how many values the sum is of; at least 1
     */
    default void addCount(CountKey key, double sum, int samples) {
        addCount(key.name, sum, key.unit, samples);
    }

    // ---- times

    /** Adds how long something took. */
    default void addTime(String name, Duration time) {
        addTimeNanos(name, time.toNanos(), 1);
    }

    default void addTimeNanos(String name, long nanos) {
        addTimeNanos(name, nanos, 1);
    }

    /**
     * Adds several times at once, for an adapter that already holds a sum.
     *
     * @param samples how many times the total is of; at least 1
     */
    void addTimeNanos(String name, long totalNanos, int samples);

    /** Adds how long something took. */
    default void addTime(TimeKey key, Duration time) {
        addTimeNanos(key, time.toNanos(), 1);
    }

    default void addTimeNanos(TimeKey key, long nanos) {
        addTimeNanos(key, nanos, 1);
    }

    /**
     * Adds several times at once, for an adapter that already holds a sum.
     *
     * @param samples how many times the total is of; at least 1
     */
    default void addTimeNanos(TimeKey key, long totalNanos, int samples) {
        addTimeNanos(key.name, totalNanos, samples);
    }

    /**
     * Starts timing. Closing the timer adds the elapsed time under {@code name}.
     *
     * <pre>{@code
     * try (var timer = metrics.startTimer("InventoryTime")) {
     *     inventory.reserve(items);
     * }
     * }</pre>
     */
    default MetricsTimer startTimer(String name) {
        return isEnabled() ? MetricsTimer.start(this, name) : MetricsTimer.none();
    }

    /** Starts timing. Closing the timer adds the elapsed time to the entry of {@code key}. */
    default MetricsTimer startTimer(TimeKey key) {
        return isEnabled() ? MetricsTimer.start(this, key) : MetricsTimer.none();
    }

    // ---- levels

    /** Adds a sample of a value that goes up and down, such as a queue depth. */
    default void addLevel(String name, double value) {
        addLevel(name, value, MetricUnit.ONE, 1);
    }

    default void addLevel(String name, double value, MetricUnit unit) {
        addLevel(name, value, unit, 1);
    }

    /**
     * Adds several samples at once, for an adapter that already holds a sum.
     *
     * @param samples how many samples the sum is of; at least 1
     */
    void addLevel(String name, double sum, MetricUnit unit, int samples);

    /** Adds a sample of a value that goes up and down, in the unit of the key. */
    default void addLevel(LevelKey key, double value) {
        addLevel(key, value, 1);
    }

    /**
     * Adds several samples at once, for an adapter that already holds a sum.
     *
     * @param samples how many samples the sum is of; at least 1
     */
    default void addLevel(LevelKey key, double sum, int samples) {
        addLevel(key.name, sum, key.unit, samples);
    }

    // ---- properties

    /**
     * Sets a property: text about the unit of work. The last value set for a name wins. A null value is ignored.
     * A value that is not text is turned into text with its {@code toString}, now or when it is first read.
     */
    void addProperty(String name, Object value);

    /** Sets a property, as {@link #addProperty(String, Object)} does. */
    default void addProperty(PropertyKey key, Object value) {
        addProperty(key.name, value);
    }

    // ---- lifetime

    /**
     * Another writer for the same unit of work, with a close of its own: for a part of the work that is done
     * somewhere else or ends at another time. What a child writes is part of this unit of work: in a
     * {@link MetricsRecord}, a count added through a child is the record's count. The unit of work is reported
     * when it and every child have been closed, so whoever makes a child closes it.
     *
     * <p>The child is in the default group, also when this writer is a child with a group. A child that is
     * open may make another child after the owner of the unit of work has closed it, for as long as the unit
     * of work has not been reported; the unit of work waits for that one too, until the same deadline.
     *
     * @return the child, never null; {@link #disabled()} if this writer is disabled or has ended
     */
    MetricsWriter newChild();

    /**
     * A child whose entries are kept under {@code group}, apart from the rest of the unit of work. Every child
     * of an equal group writes to the same entries. {@code newChild(MetricsGroup.DEFAULT)} is {@link #newChild()}.
     *
     * @return the child, never null; {@link #disabled()} if this writer is disabled or has ended
     */
    MetricsWriter newChild(MetricsGroup group);

    /**
     * Starts a unit of work of its own, for work with an end of its own, or that is to be reported separately.
     * It is not part of this unit of work: this one does not wait for it. It follows the same rules as this
     * one: it is reported when it and its own children have been closed. It may be started at any time, also
     * from a writer that has ended. Whoever starts it closes it.
     *
     * @return the writer of the new unit of work, never null; {@link #disabled()} if this writer is disabled
     */
    MetricsWriter newUnitOfWork();

    /**
     * Ends what the caller made: a child, a unit of work started with {@link #newUnitOfWork()}, or one the
     * caller opened. On a writer that is on loan, such as the one a server gives a request, this does nothing.
     * Only the first call does anything.
     */
    @Override
    void close();

    /**
     * What is underneath this writer, as {@code type}: the writer itself, or what it writes to. A handler uses
     * this to give a library the object the library wants, or to read what a {@link MetricsRecord} holds so far:
     *
     * <pre>{@code
     * MetricsRecord record = context.metrics().unwrap(MetricsRecord.class);
     * }</pre>
     *
     * <p>What is done with the object is done on its own terms, past this writer and past whoever stands in
     * front of it. In particular a server does not know of a child that is made on another library's object,
     * cannot close it, and cannot report the unit of work for it if it is left open.
     *
     * @return the object, or null if there is nothing of that type underneath, or, for the writer of a
     *         server's metrics factory, once the unit of work has ended
     */
    default <T> T unwrap(Class<T> type) {
        return type.isInstance(this) ? type.cast(this) : null;
    }
}
