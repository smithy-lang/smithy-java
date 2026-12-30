/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The key of a count: things that happened. See {@link MetricKey}.
 *
 * <pre>{@code
 * static final CountKey ITEMS = CountKey.of("ItemsOrdered");
 * static final CountKey PAYLOAD = CountKey.of("PayloadSize", MetricUnit.BYTES);
 * }</pre>
 */
public final class CountKey extends MetricKey {

    private static final ConcurrentHashMap<String, CountKey> KEYS = new ConcurrentHashMap<>();

    private CountKey(String name, MetricUnit unit) {
        super(COUNT, name, unit);
    }

    /** The key of the count with this name, in {@link MetricUnit#ONE}. */
    public static CountKey of(String name) {
        return of(name, MetricUnit.ONE);
    }

    /**
     * The key of the count with this name.
     *
     * @throws IllegalArgumentException if a key for a count with this name exists with another unit, or the unit is
     *         {@link MetricUnit#RATIO}
     */
    public static CountKey of(String name, MetricUnit unit) {
        CountKey key = KEYS.get(checkName(name));
        if (key == null) {
            checkUnit(name, unit);
            key = intern(KEYS, new CountKey(name, Objects.requireNonNull(unit, "unit")));
        }
        key.requireUnit(unit);
        return key;
    }

    /** The unit every value added with this key is in. */
    public MetricUnit unit() {
        return unit;
    }
}
