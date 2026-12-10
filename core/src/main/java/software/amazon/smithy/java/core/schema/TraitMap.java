/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.core.schema;

import java.util.Arrays;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.traits.DynamicTrait;
import software.amazon.smithy.model.traits.Trait;

/**
 * Provides {@link TraitKey}-based access to traits.
 *
 * <p>Each trait is stored in an array slot indexed by the id of its {@link TraitKey}. Typed traits are stored under
 * the key for their class. Untyped traits ({@link DynamicTrait}) are stored under the key for their shape ID, and
 * the last one is also stored under the key for the {@code DynamicTrait} class.
 *
 * <p>A lookup with a shape ID key that misses its slot falls back to scanning for a typed trait with that shape ID,
 * and returns it as a new {@code DynamicTrait}. This keeps shape ID lookups working whether or not a trait has a
 * Java class.
 */
final class TraitMap {

    private static final TraitKey<DynamicTrait> DYNAMIC_TRAIT_KEY = TraitKey.get(DynamicTrait.class);
    private static final TraitMap EMPTY = new TraitMap(new Trait[0]);
    private final Trait[] values;

    private TraitMap(Trait[] values) {
        this.values = values;
    }

    static TraitMap create(Trait... traits) {
        if (traits.length == 0) {
            return EMPTY;
        }

        // The `traits` array is just an array of Traits. We need to ensure an ID is assigned to each trait.
        // Since we're already doing a pass over the traits, we can also allocate exact-sized storage.
        var values = new Trait[getLargestTraitId(traits) + 1];
        for (Trait trait : traits) {
            values[TraitKey.get(trait.getClass()).id] = trait;
            // Every untyped trait shares the DynamicTrait class key, so also store each one under the key for its
            // own shape ID. The class key keeps its existing behavior of returning the last untyped trait.
            if (trait instanceof DynamicTrait) {
                values[TraitKey.get(trait.toShapeId()).id] = trait;
            }
        }

        return new TraitMap(values);
    }

    private static int getLargestTraitId(Trait[] traits) {
        int largestId = 0;
        for (Trait trait : traits) {
            largestId = Math.max(largestId, TraitKey.get(trait.getClass()).id);
            if (trait instanceof DynamicTrait) {
                largestId = Math.max(largestId, TraitKey.get(trait.toShapeId()).id);
            }
        }
        return largestId;
    }

    @SuppressWarnings("unchecked")
    <T extends Trait> T get(TraitKey<T> key) {
        var idx = key.id;
        var result = idx < values.length ? (T) values[idx] : null;
        if (result == null && key.traitId != null) {
            // Shape ID keys are only created with the DynamicTrait type, so T is DynamicTrait here.
            result = (T) getTypedTraitAsDynamic(key.traitId);
        }
        return result;
    }

    private DynamicTrait getTypedTraitAsDynamic(ShapeId traitId) {
        var trait = findTypedTrait(traitId);
        return trait == null ? null : new DynamicTrait(traitId, trait.toNode());
    }

    // Finds a typed trait by shape ID. Untyped traits are skipped: one with this ID would have been found in its
    // shape ID slot, and the only untyped traits outside of their slot are target traits overridden by a member.
    private Trait findTypedTrait(ShapeId traitId) {
        for (Trait trait : values) {
            if (trait != null && !(trait instanceof DynamicTrait) && trait.toShapeId().equals(traitId)) {
                return trait;
            }
        }
        return null;
    }

    boolean isEmpty() {
        return values.length == 0;
    }

    boolean contains(TraitKey<? extends Trait> key) {
        var idx = key.id;
        if (idx < values.length && values[idx] != null) {
            return true;
        }
        return key.traitId != null && findTypedTrait(key.traitId) != null;
    }

    TraitMap withMemberTraits(TraitMap memberTraits) {
        if (memberTraits == this || memberTraits.isEmpty()) {
            return this;
        } else if (isEmpty()) {
            return memberTraits;
        } else {
            int newSize = Math.max(this.values.length, memberTraits.values.length);
            var newValues = Arrays.copyOf(this.values, newSize);
            // Every untyped trait is also stored under the DynamicTrait class key, so this is only true when the
            // target has untyped traits that a typed member trait might override.
            var targetHasUntyped = contains(DYNAMIC_TRAIT_KEY);
            for (var i = 0; i < memberTraits.values.length; i++) {
                var v = memberTraits.values[i];
                if (v != null) {
                    newValues[i] = memberTraits.values[i];
                    if (targetHasUntyped && !(v instanceof DynamicTrait)) {
                        clearOverriddenUntypedTrait(newValues, memberTraits, v);
                    }
                }
            }
            return new TraitMap(newValues);
        }
    }

    // A typed member trait overrides an untyped target trait with the same shape ID (for example, when the target
    // was built without the trait's Java class). Remove the target trait from its shape ID slot so shape ID lookups
    // fall back to the member's typed trait.
    private static void clearOverriddenUntypedTrait(Trait[] newValues, TraitMap memberTraits, Trait memberTrait) {
        var key = TraitKey.getIfPresent(memberTrait.toShapeId());
        if (key != null) {
            var idx = key.id;
            if (idx < newValues.length
                    && newValues[idx] instanceof DynamicTrait
                    && (idx >= memberTraits.values.length || memberTraits.values[idx] == null)) {
                newValues[idx] = null;
            }
        }
    }
}
