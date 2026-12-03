/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import software.amazon.smithy.java.server.plugins.Band;
import software.amazon.smithy.java.server.plugins.InterceptorBinding;
import software.amazon.smithy.java.server.plugins.OperationScope;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.Rule;
import software.amazon.smithy.java.server.plugins.Target;

/**
 * What a placement said. Written while the placement or the plugin's assemble runs, then closed, so that what a
 * resolution read cannot change under it.
 */
final class BindingImpl implements InterceptorBinding {

    /**
     * A rule as it was declared.
     *
     * @param point the point it was declared for, or null for a form that holds at every point
     */
    record PlacedRule(Point point, Rule rule) {}

    /** A requiresWherever. */
    record Coverage(Target target, Point point) {}

    OperationScope scope = OperationScope.ALL;
    boolean alsoBeforeRouting;
    boolean alsoUnrouted;
    Band band = Band.NORMAL;
    final Map<Point, Band> bandAt = new EnumMap<>(Point.class);
    final List<PlacedRule> rules = new ArrayList<>();
    final List<Coverage> coverage = new ArrayList<>();
    private boolean closed;

    @Override
    public InterceptorBinding scope(OperationScope scope) {
        open();
        this.scope = this.scope.and(Objects.requireNonNull(scope, "scope"));
        return this;
    }

    @Override
    public InterceptorBinding alsoBeforeRouting() {
        open();
        this.alsoBeforeRouting = true;
        return this;
    }

    @Override
    public InterceptorBinding alsoUnrouted() {
        open();
        this.alsoUnrouted = true;
        return this;
    }

    @Override
    public InterceptorBinding band(Band band) {
        open();
        this.band = Objects.requireNonNull(band, "band");
        return this;
    }

    @Override
    public InterceptorBinding at(Point point, Band band) {
        open();
        bandAt.put(Objects.requireNonNull(point, "point"), Objects.requireNonNull(band, "band"));
        return this;
    }

    @Override
    public InterceptorBinding at(Point point, Rule... rules) {
        open();
        Objects.requireNonNull(point, "point");
        for (var rule : rules) {
            this.rules.add(new PlacedRule(point, Objects.requireNonNull(rule, "rule")));
        }
        return this;
    }

    @Override
    public InterceptorBinding before(Target target) {
        return everywhere(Rule.before(target));
    }

    @Override
    public InterceptorBinding after(Target target) {
        return everywhere(Rule.after(target));
    }

    @Override
    public InterceptorBinding beforeIfPresent(Target target) {
        return everywhere(Rule.beforeIfPresent(target));
    }

    @Override
    public InterceptorBinding afterIfPresent(Target target) {
        return everywhere(Rule.afterIfPresent(target));
    }

    @Override
    public InterceptorBinding requiresWherever(Target target, Point point) {
        open();
        coverage.add(new Coverage(Objects.requireNonNull(target, "target"), Objects.requireNonNull(point, "point")));
        return this;
    }

    private InterceptorBinding everywhere(Rule rule) {
        open();
        rules.add(new PlacedRule(null, rule));
        return this;
    }

    private void open() {
        if (closed) {
            throw new IllegalStateException("A binding is written while its placement or its plugin's assemble "
                    + "runs, and not afterwards");
        }
    }

    BindingImpl close() {
        closed = true;
        return this;
    }

    /** A binding is scoped by having a scope that is not the object ALL, whatever the scope selects. */
    boolean scoped() {
        return scope != OperationScope.ALL;
    }

    Band bandAt(Point point) {
        return bandAt.getOrDefault(point, band);
    }
}
