/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.Objects;

/**
 * What a {@link Rule} orders an interceptor against: every contribution of a plugin, or one contribution.
 *
 * <p>A target stands for the contributions that take part in some request. The interceptor that declares the
 * rule is never part of its own target, so an interceptor may name its own plugin to order itself against its
 * siblings. Interceptors registered on the builder by hand are contributions of the plugin {@code app}.
 */
public final class Target {

    private final boolean contribution;
    private final String id;
    /** The feature whose provider is meant, or null. */
    private final String feature;

    private Target(boolean contribution, String id) {
        this(contribution, id, null);
    }

    private Target(boolean contribution, String id, String feature) {
        this.contribution = contribution;
        this.id = Objects.requireNonNull(id, "id");
        this.feature = feature;
    }

    /**
     * Every contribution of the plugin that provides a feature, if the feature is declared for some instance,
     * and nothing if it is not. Naming a feature this way never chooses or activates a provider.
     */
    public static Target providerOf(Feature<?> feature) {
        return new Target(false, "providerOf(" + feature.id() + ")", feature.id());
    }

    /** The id of the feature whose provider is meant, or null for a target that names a plugin or a contribution. */
    public String feature() {
        return feature;
    }

    /** Every contribution of the plugin with this id, such as {@code example.audit}. */
    public static Target plugin(String pluginId) {
        if (pluginId.indexOf('/') >= 0) {
            throw new IllegalArgumentException("A plugin id has no '/': '" + pluginId
                    + "'. Use Target.contribution for one contribution.");
        }
        return new Target(false, pluginId);
    }

    /** Exactly one contribution, by its full id, such as {@code example.audit/capture} or {@code app/report}. */
    public static Target contribution(String fullId) {
        if (fullId.indexOf('/') < 0) {
            throw new IllegalArgumentException("A contribution's full id is '<plugin id>/<local id>': '" + fullId
                    + "'. Use Target.plugin for every contribution of a plugin.");
        }
        return new Target(true, fullId);
    }

    /** Whether this names one contribution, and not a plugin. */
    public boolean isContribution() {
        return contribution;
    }

    /** The plugin id, the contribution's full id, or {@code providerOf(<feature id>)}, as it was written. */
    public String id() {
        return id;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Target target && contribution == target.contribution && id.equals(target.id);
    }

    @Override
    public int hashCode() {
        return id.hashCode() * 31 + Boolean.hashCode(contribution);
    }

    @Override
    public String toString() {
        return id;
    }
}
