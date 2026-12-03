/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Something an application asks a server for by name: a stable id and the type of its settings. A feature is a
 * contract, not an implementation: the application and every plugin that provides it share this object, and the
 * server finds the one plugin that provides a feature the application declared.
 *
 * <p>Settings are whole values, compared with {@code equals}: nothing is merged member by member. They are
 * validated where they are made, by the settings type's constructor. An incompatible change to a feature's
 * meaning or settings is a new id. Two features are the same if their ids and settings types are.
 *
 * @param <S> the type of the feature's settings
 */
public final class Feature<S> {

    private static final Pattern ID = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]*#[A-Za-z_][A-Za-z0-9_.-]*");

    private final String id;
    private final Class<S> settingsType;
    private final S defaults;

    private Feature(String id, Class<S> settingsType, S defaults) {
        if (!ID.matcher(Objects.requireNonNull(id, "id")).matches()) {
            throw new IllegalArgumentException("A feature id is '<namespace>#<name>', such as "
                    + "example.features#accessLog: '" + id + "'");
        }
        this.id = id;
        this.settingsType = Objects.requireNonNull(settingsType, "settingsType");
        this.defaults = settingsType.cast(Objects.requireNonNull(defaults, "defaults"));
    }

    /**
     * @param id the feature's id, {@code <namespace>#<name>}
     * @param settingsType the type of its settings
     * @param defaults the settings of a declaration that gives none
     */
    public static <S> Feature<S> of(String id, Class<S> settingsType, S defaults) {
        return new Feature<>(id, settingsType, defaults);
    }

    public String id() {
        return id;
    }

    public Class<S> settingsType() {
        return settingsType;
    }

    /** The settings of a declaration that gives none. */
    public S defaults() {
        return defaults;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Feature<?> feature && id.equals(feature.id)
                && settingsType.equals(feature.settingsType);
    }

    @Override
    public int hashCode() {
        return id.hashCode();
    }

    @Override
    public String toString() {
        return id;
    }
}
