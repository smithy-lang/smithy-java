/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The name of a metric as a constant that also says what kind of metric it is: a {@link CountKey}, a
 * {@link TimeKey}, a {@link LevelKey} or a {@link PropertyKey}.
 *
 * <pre>{@code
 * static final CountKey ITEMS = CountKey.of("ItemsOrdered");
 * static final TimeKey INVENTORY = TimeKey.of("InventoryTime");
 *
 * metrics.addCount(ITEMS, items.size());
 * try (var timer = metrics.startTimer(INVENTORY)) {
 *     inventory.reserve(items);
 * }
 * }</pre>
 *
 * <p>Writing with a key is the same as writing with its name, to the same entry, so code that uses keys and code
 * that uses names can share a record, and a sink may read either way. What a key adds: the name is spelled in one
 * place, the kind and the unit of the metric are fixed where it is declared, and the record finds the entry
 * without hashing or comparing a string.
 *
 * <p>Make each key once and keep it in a static field. There is one key for each kind and name: making it again
 * returns the same object. Keys are never freed, so do not make them from data that has no bound, such as a key
 * per customer; write such metrics by name.
 */
public abstract sealed class MetricKey permits CountKey, TimeKey, LevelKey, PropertyKey {

    static final int COUNT = 0;
    static final int TIME = 1;
    static final int LEVEL = 2;
    static final int PROPERTY = 3;

    private static final AtomicInteger IDS = new AtomicInteger();

    /** A number of its own, given in the order keys are made: the index of the key in a layout's table. */
    final int id;
    final int kind;
    final String name;
    final int hash;
    /** The unit of a count or a level; nanoseconds for a time; unused for a property. */
    final MetricUnit unit;
    /** The key as {@link UnitRecord} keeps an entry: the name's hash, the kind and the unit, with no samples. */
    final long entry;

    MetricKey(int kind, String name, MetricUnit unit) {
        this.id = IDS.getAndIncrement();
        this.kind = kind;
        this.name = name;
        this.hash = name.hashCode();
        this.unit = unit;
        this.entry = UnitRecord.key(hash, kind) | unit.ordinal();
    }

    /** The name of the metric. */
    public final String name() {
        return name;
    }

    /** The key for a name among the keys of its kind: the one that exists, or {@code made}. */
    static <K extends MetricKey> K intern(ConcurrentHashMap<String, K> keys, K made) {
        K existing = keys.putIfAbsent(made.name, made);
        return existing == null ? made : existing;
    }

    /** Checks that a key that was asked for in {@code unit} has it. */
    final void requireUnit(MetricUnit unit) {
        if (this.unit != unit) {
            throw new IllegalArgumentException(name + " is declared in " + this.unit
                    + " and cannot also be declared in " + unit);
        }
    }

    /** Checks the unit of a count or a level before there is a key that has it for good. */
    static void checkUnit(String name, MetricUnit unit) {
        if (unit == MetricUnit.RATIO) {
            throw new IllegalArgumentException(name + " cannot be declared in RATIO: ratios are not added up. "
                    + "Use MetricsRecord.addObservation");
        }
    }

    static String checkName(String name) {
        return Objects.requireNonNull(name, "name");
    }

    @Override
    public final boolean equals(Object other) {
        return this == other;
    }

    @Override
    public final int hashCode() {
        return System.identityHashCode(this);
    }

    @Override
    public final String toString() {
        return getClass().getSimpleName() + "[" + name + "]";
    }
}
