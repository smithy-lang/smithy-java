/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import software.amazon.smithy.java.server.Operation;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;

/**
 * The resolved order of a server's interceptors: for each {@link Point}, the interceptors bound there in the
 * order they run, each with the requests it {@linkplain Participation takes part in}. Immutable plain data, made
 * when the server is resolved and read once more when its pipeline is created; no request reads it.
 *
 * <p>There is one order per point for the whole server. What runs for one operation is the subsequence of the
 * interceptors that take part in it, so two interceptors never run in different orders in two operations.
 */
public final class InterceptorOrder {

    /**
     * One interceptor at one point.
     *
     * @param id the id of the contribution, such as {@code app/interceptor-2}
     * @param interceptor the interceptor
     * @param participation the requests it takes part in
     */
    public record Entry(String id, ServerInterceptor interceptor, Participation participation) {
        public Entry {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(interceptor, "interceptor");
            Objects.requireNonNull(participation, "participation");
        }
    }

    private static final Point[] POINTS = Point.values();
    private static final List<List<ServerInterceptor>> NO_INTERCEPTORS =
            Collections.nCopies(POINTS.length, List.of());
    private static final InterceptorOrder EMPTY = new InterceptorOrder(List.of(), Map.of());

    /** Indexed by the ordinal of the point. */
    private final List<List<Entry>> byPoint;
    /** The operations this order was resolved for, by identity, for each service by identity. */
    private final Map<Service, Set<Operation<?, ?>>> resolvedFor;
    private final boolean empty;

    private InterceptorOrder(List<Service> services, Map<Point, List<Entry>> entries) {
        var lists = new ArrayList<List<Entry>>(POINTS.length);
        boolean none = true;
        for (var point : POINTS) {
            var atPoint = List.copyOf(entries.getOrDefault(point, List.of()));
            for (var entry : atPoint) {
                if (!Point.of(entry.interceptor()).contains(point)) {
                    throw new IllegalArgumentException(entry.id() + " is listed at " + point + " but "
                            + entry.interceptor().getClass().getName() + " does not take part there: it "
                            + (point == Point.INTERCEPT_CALL
                                    ? "does not wrap calls"
                                    : "does not override " + point.hookName()));
                }
            }
            none &= atPoint.isEmpty();
            lists.add(atPoint);
        }
        this.byPoint = List.copyOf(lists);
        this.empty = none;
        Map<Service, Set<Operation<?, ?>>> operations = new IdentityHashMap<>();
        for (var service : services) {
            Set<Operation<?, ?>> ofService = operations.computeIfAbsent(service,
                    s -> Collections.newSetFromMap(new IdentityHashMap<>()));
            ofService.addAll(service.getAllOperations());
        }
        this.resolvedFor = operations;
    }

    /** The order of a server without interceptors. */
    public static InterceptorOrder empty() {
        return EMPTY;
    }

    /**
     * An order from lists that are already in order.
     *
     * @param services the services the order was resolved for
     * @param entries for each point that has interceptors, its entries in the order they run
     * @throws IllegalArgumentException if an interceptor is listed at a point it does not take part in
     */
    public static InterceptorOrder of(List<Service> services, Map<Point, List<Entry>> entries) {
        return new InterceptorOrder(services, entries);
    }

    /** The interceptors bound at a point, in the order they run. */
    public List<Entry> at(Point point) {
        return byPoint.get(point.ordinal());
    }

    /** Whether no interceptor is bound anywhere. */
    public boolean isEmpty() {
        return empty;
    }

    /**
     * What runs for requests routed to one operation of one service: a list with one element per {@link Point},
     * in the order of the points, each the interceptors that run there in order. The two points before routing
     * are empty: no routed request reads them from here. The lists are immutable and compare by content, so two
     * operations with equal results run the same interceptors in the same order everywhere.
     *
     * @throws IllegalArgumentException if the order was not resolved for this operation of this service
     */
    public List<List<ServerInterceptor>> routed(Service service, Operation<?, ?> operation) {
        var ofService = resolvedFor.get(service);
        if (ofService == null || !ofService.contains(operation)) {
            throw new IllegalArgumentException("The interceptor order was not resolved for " + operation
                    + " of service " + service.schema().id() + ": a configuration's order and its services "
                    + "must come from the same resolution");
        }
        if (empty) {
            return NO_INTERCEPTORS;
        }
        var result = new ArrayList<List<ServerInterceptor>>(POINTS.length);
        for (var point : POINTS) {
            if (!point.routed()) {
                result.add(List.of());
                continue;
            }
            var selected = new ArrayList<ServerInterceptor>();
            for (var entry : byPoint.get(point.ordinal())) {
                if (entry.participation().routed(service, operation)) {
                    selected.add(entry.interceptor());
                }
            }
            result.add(List.copyOf(selected));
        }
        return Collections.unmodifiableList(result);
    }

    /**
     * What runs without an operation, in the same form as {@link #routed}: at the two points before routing, the
     * interceptors that take part before routing; at the five points of a response and its completion, those that
     * take part in requests that were never routed; nothing at the other points.
     */
    public List<List<ServerInterceptor>> withoutOperation() {
        if (empty) {
            return NO_INTERCEPTORS;
        }
        var result = new ArrayList<List<ServerInterceptor>>(POINTS.length);
        for (var point : POINTS) {
            var selected = new ArrayList<ServerInterceptor>();
            for (var entry : byPoint.get(point.ordinal())) {
                var participation = entry.participation();
                if (point.beforeRouting() ? participation.beforeRouting()
                        : point.unrouted() && participation.unrouted()) {
                    selected.add(entry.interceptor());
                }
            }
            result.add(List.copyOf(selected));
        }
        return Collections.unmodifiableList(result);
    }
}
