/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import software.amazon.smithy.java.server.interceptors.InterceptorScope;
import software.amazon.smithy.java.server.plugins.InterceptorOrder;
import software.amazon.smithy.java.server.plugins.Participation;
import software.amazon.smithy.java.server.plugins.Point;

/**
 * Turns what was registered into the {@link InterceptorOrder} a configuration carries. Runs when a server is
 * built, never for a request.
 */
final class Assembler {

    private Assembler() {}

    /**
     * The order of interceptors registered as a plain list: at every point, the interceptors that take part
     * there, in the order of the list.
     */
    static InterceptorOrder inListOrder(List<Service> services, List<ServerConfig.ScopedInterceptor> interceptors) {
        if (interceptors.isEmpty()) {
            return InterceptorOrder.of(services, Map.of());
        }
        Map<Point, List<InterceptorOrder.Entry>> byPoint = new EnumMap<>(Point.class);
        int position = 0;
        for (var scoped : interceptors) {
            position++;
            var entry = new InterceptorOrder.Entry(
                    "app/interceptor-" + position,
                    scoped.interceptor(),
                    participation(services, scoped.scope()));
            for (var point : Point.of(scoped.interceptor())) {
                byPoint.computeIfAbsent(point, p -> new ArrayList<>()).add(entry);
            }
        }
        return InterceptorOrder.of(services, byPoint);
    }

    private static Participation participation(List<Service> services, InterceptorScope scope) {
        if (scope == InterceptorScope.ALL) {
            return Participation.everywhere();
        }
        var selected = new ArrayList<Participation.RoutedOperation>();
        for (var service : services) {
            for (var operation : service.getAllOperations()) {
                if (scope.test(operation.getApiOperation())) {
                    selected.add(new Participation.RoutedOperation(service, operation));
                }
            }
        }
        // A scope narrows the operations only: before routing and for a request that was never routed there is
        // no operation to test, and the interceptor takes part.
        return Participation.of(true, true, selected);
    }
}
