/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.Objects;

/**
 * A required order between an interceptor and a {@link Target} at a point: the interceptor runs somewhere before,
 * or somewhere after, every contribution of the target that takes part at that point. It is not adjacency.
 *
 * <p>{@link #before} and {@link #after} are strict: if the target has no contribution at the point (the plugin
 * was not added, or contributes nothing there), the build fails, so that a misspelled id is not ignored in
 * silence. {@link #beforeIfPresent} and {@link #afterIfPresent} give the same order when the target is there and
 * no rule when it is not, and the report lists every rule dropped that way.
 *
 * <p>Every rule is required. A rule that the bands already imply is noted; a rule against the bands, or rules
 * that form a cycle, fail the build. A rule says nothing about which operations the target runs for.
 */
public final class Rule {

    private final boolean before;
    private final boolean tolerant;
    private final Target target;

    private Rule(boolean before, boolean tolerant, Target target) {
        this.before = before;
        this.tolerant = tolerant;
        this.target = Objects.requireNonNull(target, "target");
    }

    public static Rule before(Target target) {
        return new Rule(true, false, target);
    }

    public static Rule after(Target target) {
        return new Rule(false, false, target);
    }

    public static Rule beforeIfPresent(Target target) {
        return new Rule(true, true, target);
    }

    public static Rule afterIfPresent(Target target) {
        return new Rule(false, true, target);
    }

    /** Whether the interceptor runs before the target; otherwise after it. */
    public boolean isBefore() {
        return before;
    }

    /** Whether the rule is dropped, and not an error, when the target has nothing at the point. */
    public boolean isTolerant() {
        return tolerant;
    }

    public Target target() {
        return target;
    }

    /** The relation as a rule id spells it: {@code before}, {@code after}, {@code before?}, {@code after?}. */
    public String relation() {
        return (before ? "before" : "after") + (tolerant ? "?" : "");
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Rule rule && before == rule.before
                && tolerant == rule.tolerant
                && target.equals(rule.target);
    }

    @Override
    public int hashCode() {
        return Objects.hash(before, tolerant, target);
    }

    @Override
    public String toString() {
        return relation() + ":" + target;
    }
}
