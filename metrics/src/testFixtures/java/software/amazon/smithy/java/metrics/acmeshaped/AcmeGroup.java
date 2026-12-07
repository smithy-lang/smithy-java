/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.acmeshaped;

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import software.amazon.smithy.java.metrics.MetricsGroup;

/**
 * Stands for {@code com.example.acme.metrics.Group}: a named part of a metrics record, with attributes. Two
 * groups are the same group if the name and the attributes are equal.
 *
 * <p>Acme's own builder lets an attribute name be given twice and keeps both values. A map cannot, and neither
 * can a {@link MetricsGroup}; a real bridge refuses such a group instead of picking one of the values.
 *
 * @param attributes sorted by name
 */
public record AcmeGroup(String name, Map<String, String> attributes) {
    /** {@code GroupBuilder.DEFAULT_GROUP}. */
    public static final AcmeGroup DEFAULT_GROUP = new AcmeGroup("");

    public AcmeGroup {
        attributes = Collections.unmodifiableMap(new TreeMap<>(attributes));
    }

    public AcmeGroup(String name) {
        this(name, Map.of());
    }

    /** The Acme group that a group of this library is. */
    public static AcmeGroup of(MetricsGroup group) {
        return group.isDefault() ? DEFAULT_GROUP : new AcmeGroup(group.name(), group.attributes());
    }

    /** The group of this library that this Acme group is. */
    public MetricsGroup toMetricsGroup() {
        return MetricsGroup.of(name, attributes);
    }
}
