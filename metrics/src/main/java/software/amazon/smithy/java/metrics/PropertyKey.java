/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.util.concurrent.ConcurrentHashMap;

/**
 * The key of a property: text about the unit of work. See {@link MetricKey}.
 *
 * <pre>{@code
 * static final PropertyKey TIER = PropertyKey.of("CustomerTier");
 * }</pre>
 */
public final class PropertyKey extends MetricKey {

    private static final ConcurrentHashMap<String, PropertyKey> KEYS = new ConcurrentHashMap<>();

    private PropertyKey(String name) {
        super(PROPERTY, name, MetricUnit.ONE);
    }

    /** The key of the property with this name. */
    public static PropertyKey of(String name) {
        PropertyKey key = KEYS.get(checkName(name));
        return key != null ? key : intern(KEYS, new PropertyKey(name));
    }
}
