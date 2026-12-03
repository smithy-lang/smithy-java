/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.Objects;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Something a server has at most one of, and that plugins and the application can offer: the authorizer, the
 * metrics factory, and the authenticator of each auth scheme.
 *
 * <p>The owner is chosen like this: the policy's choice; else the application's own value, or the offer it
 * selected with {@code ServerBuilder.select}; else the only offer. Several offers with nothing to choose between
 * them fail the build. An offer that loses is dropped if it was marked {@link SlotOffer#optional()}, and fails the
 * build if it was not. The order of plugins never chooses an owner.
 */
public final class Slot {

    public static final Slot AUTHORIZER = new Slot("AUTHORIZER", null);
    public static final Slot METRICS_FACTORY = new Slot("METRICS_FACTORY", null);

    private final String name;
    private final ShapeId scheme;

    private Slot(String name, ShapeId scheme) {
        this.name = name;
        this.scheme = scheme;
    }

    /** The authenticator of one auth scheme. Different schemes are different slots. */
    public static Slot authenticator(ShapeId schemeId) {
        return new Slot("AUTHENTICATOR", Objects.requireNonNull(schemeId, "schemeId"));
    }

    /** The auth scheme, for an authenticator's slot; null otherwise. */
    public ShapeId scheme() {
        return scheme;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Slot slot && name.equals(slot.name) && Objects.equals(scheme, slot.scheme);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, scheme);
    }

    /** As it is written in code: {@code Slot.AUTHORIZER}, {@code Slot.authenticator("smithy.api#httpBearerAuth")}. */
    @Override
    public String toString() {
        return scheme == null ? "Slot." + name : "Slot.authenticator(\"" + scheme + "\")";
    }
}
