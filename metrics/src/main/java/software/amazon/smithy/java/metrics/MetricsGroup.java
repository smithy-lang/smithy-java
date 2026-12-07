/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * A named part of a unit of work whose entries are kept apart from the rest: a count written to a group does not
 * add to the count of the same name outside it. A child made with {@link MetricsWriter#newChild(MetricsGroup)}
 * writes to its group.
 *
 * <pre>{@code
 * static final MetricsGroup PAYMENTS = MetricsGroup.of("Dependency", Map.of("Name", "Payments"));
 *
 * try (MetricsWriter call = metrics.newChild(PAYMENTS)) {
 *     call.addCount(CALLS, 1);
 * }
 * }</pre>
 *
 * <p>A group is a name and attributes. Two groups are the same group if both are equal, so every child that is
 * given an equal group writes to the same entries. Make a group once and keep it in a static field.
 */
public final class MetricsGroup {

    /** The group of everything that is written without a group: the name is empty and there are no attributes. */
    public static final MetricsGroup DEFAULT = new MetricsGroup("", Collections.emptyMap());

    private final String name;
    private final Map<String, String> attributes;
    private final int hash;

    private MetricsGroup(String name, Map<String, String> attributes) {
        this.name = name;
        this.attributes = attributes;
        this.hash = name.hashCode() * 31 + attributes.hashCode();
    }

    /** The group with this name and no attributes. */
    public static MetricsGroup of(String name) {
        Objects.requireNonNull(name, "name");
        return name.isEmpty() ? DEFAULT : new MetricsGroup(name, Collections.emptyMap());
    }

    /**
     * The group with this name and these attributes.
     *
     * @throws IllegalArgumentException if the name of an attribute is empty
     */
    public static MetricsGroup of(String name, Map<String, String> attributes) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(attributes, "attributes");
        if (attributes.isEmpty()) {
            return of(name);
        }
        var sorted = new TreeMap<String, String>();
        for (var attribute : attributes.entrySet()) {
            String key = Objects.requireNonNull(attribute.getKey(), "attribute name");
            if (key.isEmpty()) {
                throw new IllegalArgumentException("The name of an attribute must not be empty");
            }
            sorted.put(key, Objects.requireNonNull(attribute.getValue(), "attribute value"));
        }
        return new MetricsGroup(name, Collections.unmodifiableMap(sorted));
    }

    public String name() {
        return name;
    }

    /** The attributes, sorted by name. Cannot be changed. */
    public Map<String, String> attributes() {
        return attributes;
    }

    /** Whether this is {@link #DEFAULT}. */
    public boolean isDefault() {
        return this == DEFAULT;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || (other instanceof MetricsGroup group
                        && hash == group.hash
                        && name.equals(group.name)
                        && attributes.equals(group.attributes));
    }

    @Override
    public int hashCode() {
        return hash;
    }

    @Override
    public String toString() {
        return attributes.isEmpty() ? "MetricsGroup[" + name + "]" : "MetricsGroup[" + name + ", " + attributes + "]";
    }
}
