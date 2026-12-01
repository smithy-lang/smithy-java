/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.util.concurrent.ConcurrentHashMap;

/**
 * The key of a time: how long something took. See {@link MetricKey}.
 *
 * <pre>{@code
 * static final TimeKey INVENTORY = TimeKey.of("InventoryTime");
 * }</pre>
 */
public final class TimeKey extends MetricKey {

    private static final ConcurrentHashMap<String, TimeKey> KEYS = new ConcurrentHashMap<>();

    private TimeKey(String name) {
        super(TIME, name, MetricUnit.NANOSECONDS);
    }

    /** The key of the time with this name. */
    public static TimeKey of(String name) {
        TimeKey key = KEYS.get(checkName(name));
        return key != null ? key : intern(KEYS, new TimeKey(name));
    }
}
