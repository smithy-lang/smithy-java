/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import software.amazon.smithy.java.server.Operation;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InterceptorSet.Hook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.InterceptorOrder;
import software.amazon.smithy.java.server.plugins.Point;

/**
 * Turns a configuration's resolved {@link InterceptorOrder} into the {@link InterceptorSet}s the pipeline runs,
 * while the pipeline is being created. This is the only class of the core that reads the order: what a request
 * reads afterwards is the sets, which hold interceptors and nothing else.
 *
 * <p>Operations that run the same interceptors in the same order at every point share one set. The key is what
 * {@link InterceptorOrder#routed} returns, a list of lists that compares by content.
 */
final class InterceptorSets {

    private static final Point[] POINTS = Point.values();
    /** The hook of each point by the point's ordinal; null for the call wrapper, which is not a hook. */
    private static final Hook[] HOOKS = new Hook[POINTS.length];

    static {
        for (var point : POINTS) {
            if (point != Point.INTERCEPT_CALL) {
                HOOKS[point.ordinal()] = Hook.valueOf(point.name());
            }
        }
    }

    private final InterceptorOrder order;
    private final Map<List<List<ServerInterceptor>>, InterceptorSet> shared = new HashMap<>();

    InterceptorSets(ServerConfig config) {
        this.order = config.interceptorOrder();
    }

    /** The set for the hooks that run without an operation: before routing, and for an unrouted request. */
    InterceptorSet withoutOperation() {
        return shared.computeIfAbsent(order.withoutOperation(), InterceptorSets::create);
    }

    /** The set for requests routed to one operation of one hosted service. */
    InterceptorSet of(Service service, Operation<?, ?> operation) {
        return shared.computeIfAbsent(order.routed(service, operation), InterceptorSets::create);
    }

    /** @param byPoint one list per point, in the order of the points */
    static InterceptorSet create(List<List<ServerInterceptor>> byPoint) {
        var byHook = InterceptorSet.noHooks();
        var wrappers = InterceptorSet.none();
        boolean any = false;
        for (var point : POINTS) {
            var interceptors = byPoint.get(point.ordinal());
            if (interceptors.isEmpty()) {
                continue;
            }
            any = true;
            var array = interceptors.toArray(ServerInterceptor[]::new);
            if (point == Point.INTERCEPT_CALL) {
                wrappers = array;
            } else {
                byHook[HOOKS[point.ordinal()].ordinal()] = array;
            }
        }
        return any ? new InterceptorSet(byHook, wrappers) : InterceptorSet.EMPTY;
    }
}
