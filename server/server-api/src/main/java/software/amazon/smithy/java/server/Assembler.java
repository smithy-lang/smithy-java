/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.InterceptorOrder;
import software.amazon.smithy.java.server.plugins.Participation;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;

/**
 * Turns what was registered into what a configuration carries: the {@link InterceptorOrder}, and the one value of
 * each thing a server has one of. Runs when a server is built, never for a request.
 */
final class Assembler {

    private Assembler() {}

    /**
     * An interceptor registered by hand.
     *
     * @param position where its registration is among the builder's declarations, from 1
     * @param name the name it was given, or null
     * @param origin the call that registered it, for messages
     */
    record Hand(int position, String name, String origin, ServerInterceptor interceptor, BindingImpl binding) {
        String id() {
            return "app/" + (name != null ? name : "interceptor-" + position);
        }

        String describe() {
            return id() + "   " + origin + ", " + interceptor.getClass().getName();
        }
    }

    /**
     * A value given for something a server has one of.
     *
     * @param value what was given; null only where the builder accepts null to mean none
     */
    record Offer<T>(int position, String method, T value) {
        String describe(String kind) {
            return value == null
                    ? "ServerBuilder." + method + "(null) (declaration " + position + ")"
                    : "app/" + kind + "-" + position + "   ServerBuilder." + method + " (declaration " + position
                            + "), " + value.getClass().getName();
        }
    }

    /** The order of interceptors given to a configuration as a plain list: the order of the list. */
    static InterceptorOrder inListOrder(List<Service> services, List<ServerConfig.ScopedInterceptor> interceptors) {
        var hands = new ArrayList<Hand>();
        for (var scoped : interceptors) {
            var binding = new BindingImpl();
            binding.scope(scoped.scope().toOperationScope());
            int position = hands.size() + 1;
            hands.add(new Hand(position,
                    null,
                    "ServerConfig (interceptor " + position + " of its list)",
                    scoped.interceptor(),
                    binding));
        }
        return order(services, hands);
    }

    /**
     * The order of the interceptors registered by hand: at each point, the ones that take part there, by band and
     * within a band in the order they were registered.
     */
    static InterceptorOrder order(List<Service> services, List<Hand> hands) {
        if (hands.isEmpty()) {
            return InterceptorOrder.of(services, Map.of());
        }
        Map<String, Hand> byId = new LinkedHashMap<>();
        for (var hand : hands) {
            var first = byId.putIfAbsent(hand.id(), hand);
            if (first != null) {
                throw new ServerAssemblyException("Cannot build server: 2 contributions have the id " + hand.id()
                        + "\n  " + first.origin() + ", " + first.interceptor().getClass().getName()
                        + "\n  " + hand.origin() + ", " + hand.interceptor().getClass().getName()
                        + "\n  A contribution id names exactly one contribution. Give one of them another name.");
            }
        }
        Map<Point, List<Node>> byPoint = new EnumMap<>(Point.class);
        for (var hand : hands) {
            var points = Point.of(hand.interceptor());
            checkNamedPoints(hand, points);
            var entry =
                    new InterceptorOrder.Entry(hand.id(), hand.interceptor(), participation(services, hand, points));
            for (var point : points) {
                if (entry.participation().reaches(point)) {
                    byPoint.computeIfAbsent(point, p -> new ArrayList<>()).add(new Node(hand, entry));
                }
            }
        }
        Map<Point, List<InterceptorOrder.Entry>> ordered = new EnumMap<>(Point.class);
        for (var atPoint : byPoint.entrySet()) {
            var point = atPoint.getKey();
            var nodes = atPoint.getValue();
            // The sort is stable, and the nodes are in the order of registration.
            nodes.sort(Comparator.comparing(node -> node.hand().binding().bandAt(point)));
            var entries = new ArrayList<InterceptorOrder.Entry>(nodes.size());
            for (var node : nodes) {
                entries.add(node.entry());
            }
            ordered.put(point, entries);
        }
        return InterceptorOrder.of(services, ordered);
    }

    private record Node(Hand hand, InterceptorOrder.Entry entry) {}

    private static void checkNamedPoints(Hand hand, Set<Point> points) {
        for (var named : hand.binding().bandAt.entrySet()) {
            var point = named.getKey();
            if (!points.contains(point)) {
                throw new ServerAssemblyException("Cannot build server: " + hand.id()
                        + " names a point it does not take part in\n  " + hand.describe()
                        + "\n  at(" + point + ", " + named.getValue() + "): the interceptor "
                        + (point == Point.INTERCEPT_CALL
                                ? "does not wrap calls (interceptCalls() is false)"
                                : "does not override " + point.hookName())
                        + "\n  It takes part in: " + (points.isEmpty() ? "no point" : points) + ".");
            }
        }
    }

    /** The scope rule: which requests a binding takes part in. Each scope is asked once per hosted operation. */
    private static Participation participation(List<Service> services, Hand hand, Set<Point> points) {
        var binding = hand.binding();
        if (!binding.scoped()) {
            return Participation.everywhere();
        }
        if (!binding.alsoBeforeRouting) {
            for (var point : points) {
                if (point.beforeRouting()) {
                    throw new ServerAssemblyException("Cannot build server: " + hand.id() + " is scoped and overrides "
                            + point.hookName() + "\n  " + hand.describe()
                            + "\n  readBeforeExecution and modifyBeforeRouting run for every request, before its "
                            + "operation is known, so a scope\n  cannot choose the requests they run for. Say "
                            + "alsoBeforeRouting() in the interceptor's placement to run them for\n  every request, "
                            + "or register the interceptor without a scope.");
                }
            }
        }
        var selected = new ArrayList<Participation.RoutedOperation>();
        for (var service : services) {
            for (var operation : service.getAllOperations()) {
                if (binding.scope.test(service, operation.getApiOperation())) {
                    selected.add(new Participation.RoutedOperation(service, operation));
                }
            }
        }
        return Participation.of(binding.alsoBeforeRouting, binding.alsoUnrouted, selected);
    }

    /**
     * The one value among the offers for something a server has one of, or null if none was given. The same value
     * given twice is one; a second, different value is an error, and so is clearing a value that was given.
     *
     * @param kind what it is in a contribution id, such as {@code authorizer}
     * @param noun what it is in a sentence, and its plural
     * @param qualifier what narrows it, such as {@code " for scheme smithy.api#httpBearerAuth"}, or empty
     * @param owner what has one of it, such as {@code A server} or {@code A scheme}
     */
    static <T> T single(
            String kind,
            String noun,
            String plural,
            String qualifier,
            String owner,
            List<Offer<T>> offers
    ) {
        Offer<T> chosen = null;
        for (var offer : offers) {
            if (offer.value() == null) {
                if (chosen != null) {
                    throw new ServerAssemblyException("Cannot build server: the " + noun + qualifier
                            + " was given and then cleared\n  " + chosen.describe(kind) + "\n  " + offer.describe(kind)
                            + "\n  A second call does not replace the first, and null does not take a value back. "
                            + "Remove one of the calls.");
                }
            } else if (chosen == null) {
                chosen = offer;
            } else if (chosen.value() != offer.value() && !chosen.value().equals(offer.value())) {
                throw new ServerAssemblyException("Cannot build server: 2 different " + plural + qualifier
                        + " were given\n  " + chosen.describe(kind) + "\n  " + offer.describe(kind) + "\n  " + owner
                        + " has one " + noun
                        + ", and a second call does not replace the first. Remove one of the calls.");
            }
        }
        return chosen == null ? null : chosen.value();
    }
}
