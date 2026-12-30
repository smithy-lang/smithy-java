/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The key of a level: a sampled value that goes up and down, such as a queue depth. See {@link MetricKey}.
 *
 * <pre>{@code
 * static final LevelKey QUEUE = LevelKey.of("QueueDepth");
 * static final LevelKey HEAP = LevelKey.of("HeapUsed", MetricUnit.MEGABYTES);
 * }</pre>
 */
public final class LevelKey extends MetricKey {

    private static final ConcurrentHashMap<String, LevelKey> KEYS = new ConcurrentHashMap<>();

    private LevelKey(String name, MetricUnit unit) {
        super(LEVEL, name, unit);
    }

    /** The key of the level with this name, in {@link MetricUnit#ONE}. */
    public static LevelKey of(String name) {
        return of(name, MetricUnit.ONE);
    }

    /**
     * The key of the level with this name.
     *
     * @throws IllegalArgumentException if a key for a level with this name exists with another unit, or the unit is
     *         {@link MetricUnit#RATIO}
     */
    public static LevelKey of(String name, MetricUnit unit) {
        LevelKey key = KEYS.get(checkName(name));
        if (key == null) {
            checkUnit(name, unit);
            key = intern(KEYS, new LevelKey(name, Objects.requireNonNull(unit, "unit")));
        }
        key.requireUnit(unit);
        return key;
    }

    /** The unit every value added with this key is in. */
    public MetricUnit unit() {
        return unit;
    }
}
