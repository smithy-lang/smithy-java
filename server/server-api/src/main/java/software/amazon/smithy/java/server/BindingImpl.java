/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import software.amazon.smithy.java.server.plugins.Band;
import software.amazon.smithy.java.server.plugins.InterceptorBinding;
import software.amazon.smithy.java.server.plugins.OperationScope;
import software.amazon.smithy.java.server.plugins.Point;

/** What a placement said. Written while the placement runs, and only read afterwards. */
final class BindingImpl implements InterceptorBinding {

    OperationScope scope = OperationScope.ALL;
    boolean alsoBeforeRouting;
    boolean alsoUnrouted;
    Band band = Band.NORMAL;
    final Map<Point, Band> bandAt = new EnumMap<>(Point.class);

    @Override
    public InterceptorBinding scope(OperationScope scope) {
        this.scope = this.scope.and(Objects.requireNonNull(scope, "scope"));
        return this;
    }

    @Override
    public InterceptorBinding alsoBeforeRouting() {
        this.alsoBeforeRouting = true;
        return this;
    }

    @Override
    public InterceptorBinding alsoUnrouted() {
        this.alsoUnrouted = true;
        return this;
    }

    @Override
    public InterceptorBinding band(Band band) {
        this.band = Objects.requireNonNull(band, "band");
        return this;
    }

    @Override
    public InterceptorBinding at(Point point, Band band) {
        bandAt.put(Objects.requireNonNull(point, "point"), Objects.requireNonNull(band, "band"));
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
