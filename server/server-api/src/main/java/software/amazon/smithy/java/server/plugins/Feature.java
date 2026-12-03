/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.model.shapes.ShapeId;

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
    private final ShapeId modelTrait;
    private final Function<Document, S> fromTrait;
    private final boolean modelServerWide;

    private Feature(
            String id,
            Class<S> settingsType,
            S defaults,
            ShapeId modelTrait,
            Function<Document, S> fromTrait,
            boolean modelServerWide
    ) {
        if (!ID.matcher(Objects.requireNonNull(id, "id")).matches()) {
            throw new IllegalArgumentException("A feature id is '<namespace>#<name>', such as "
                    + "example.features#accessLog: '" + id + "'");
        }
        this.id = id;
        this.settingsType = Objects.requireNonNull(settingsType, "settingsType");
        this.defaults = settingsType.cast(Objects.requireNonNull(defaults, "defaults"));
        this.modelTrait = modelTrait;
        this.fromTrait = fromTrait;
        this.modelServerWide = modelServerWide;
    }

    /**
     * @param id the feature's id, {@code <namespace>#<name>}
     * @param settingsType the type of its settings
     * @param defaults the settings of a declaration that gives none
     */
    public static <S> Feature<S> of(String id, Class<S> settingsType, S defaults) {
        return new Feature<>(id, settingsType, defaults, null, null, false);
    }

    /** As {@link #of}, for a feature that a model can declare with a trait. */
    public static <S> Builder<S> builder(String id, Class<S> settingsType, S defaults) {
        return new Builder<>(id, settingsType, defaults);
    }

    /** Builds a feature. */
    public static final class Builder<S> {
        private final String id;
        private final Class<S> settingsType;
        private final S defaults;
        private ShapeId modelTrait;
        private Function<Document, S> fromTrait;
        private boolean modelServerWide;

        private Builder(String id, Class<S> settingsType, S defaults) {
            this.id = id;
            this.settingsType = settingsType;
            this.defaults = defaults;
        }

        /**
         * The trait that declares this feature in a model, and how the trait's value becomes settings. The
         * function gets the value as a document and throws {@link IllegalArgumentException} for a value it
         * refuses; the settings type's constructor checks the rest.
         */
        public Builder<S> modelTrait(ShapeId traitId, Function<Document, S> fromTrait) {
            this.modelTrait = Objects.requireNonNull(traitId, "traitId");
            this.fromTrait = Objects.requireNonNull(fromTrait, "fromTrait");
            return this;
        }

        /**
         * The feature is for the whole server: its trait belongs on services only, every hosted service must
         * carry it with equal settings, and it is declared for the provider's instance for the whole server. For
         * a feature whose plugin contributes what a server has one of, or must run before routing.
         */
        public Builder<S> modelServerWide() {
            this.modelServerWide = true;
            return this;
        }

        public Feature<S> build() {
            if (modelServerWide && modelTrait == null) {
                throw new IllegalStateException("A feature that is for the whole server when a model declares it "
                        + "needs the trait that declares it: call modelTrait");
            }
            return new Feature<>(id, settingsType, defaults, modelTrait, fromTrait, modelServerWide);
        }
    }

    /** The trait that declares this feature in a model, or null if a model cannot declare it. */
    public ShapeId modelTrait() {
        return modelTrait;
    }

    /** Whether a model's declaration of this feature is for the whole server. */
    public boolean isModelServerWide() {
        return modelServerWide;
    }

    /**
     * The settings a trait's value stands for.
     *
     * @throws IllegalArgumentException if the value is refused
     * @throws IllegalStateException if a model cannot declare this feature
     */
    public S settingsFromTrait(Document value) {
        if (fromTrait == null) {
            throw new IllegalStateException("Feature " + id + " cannot be declared by a model");
        }
        return settingsType.cast(Objects.requireNonNull(fromTrait.apply(value), "settings"));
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
