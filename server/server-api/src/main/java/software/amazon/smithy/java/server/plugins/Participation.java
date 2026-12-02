/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import software.amazon.smithy.java.server.Operation;
import software.amazon.smithy.java.server.Service;

/**
 * The requests one bound interceptor runs for, decided when the server is resolved: whether it takes part before
 * routing, which operations of which services it takes part in once a request is routed, and whether it takes part
 * in the response and completion of a request that was never routed. Immutable.
 *
 * <p>This says where the interceptor may run. It runs at a point only if it also overrides that point's hook.
 */
public final class Participation {

    /** An operation as one service hosts it. The same operation shape hosted by two services is two of these. */
    public record RoutedOperation(Service service, Operation<?, ?> operation) {
        public RoutedOperation {
            Objects.requireNonNull(service, "service");
            Objects.requireNonNull(operation, "operation");
        }
    }

    private static final Participation EVERYWHERE = new Participation(true, true, true, List.of());

    private final boolean beforeRouting;
    private final boolean unrouted;
    private final boolean everyOperation;
    private final List<RoutedOperation> operations;
    /** The operations by identity, for each service by identity. Empty when every operation is selected. */
    private final Map<Service, Set<Operation<?, ?>>> selected;

    private Participation(
            boolean beforeRouting,
            boolean unrouted,
            boolean everyOperation,
            List<RoutedOperation> operations
    ) {
        this.beforeRouting = beforeRouting;
        this.unrouted = unrouted;
        this.everyOperation = everyOperation;
        this.operations = List.copyOf(operations);
        Map<Service, Set<Operation<?, ?>>> byService = new IdentityHashMap<>();
        for (var routed : this.operations) {
            byService.computeIfAbsent(routed.service(), s -> Collections.newSetFromMap(new IdentityHashMap<>()))
                    .add(routed.operation());
        }
        this.selected = byService;
    }

    /** What an interceptor without a scope has: every request, in every domain. */
    public static Participation everywhere() {
        return EVERYWHERE;
    }

    /**
     * What a scoped interceptor has.
     *
     * @param beforeRouting whether it takes part in the two points before routing, which every request reaches
     * @param unrouted whether it takes part in the response and completion of requests that were never routed
     * @param operations the operations its scope selects
     */
    public static Participation of(boolean beforeRouting, boolean unrouted, List<RoutedOperation> operations) {
        return new Participation(beforeRouting, unrouted, false, operations);
    }

    /** Whether it takes part before routing, that is in every request. */
    public boolean beforeRouting() {
        return beforeRouting;
    }

    /** Whether it takes part in requests that were never routed. */
    public boolean unrouted() {
        return unrouted;
    }

    /** Whether it takes part in every operation of every service, because it has no scope. */
    public boolean everyOperation() {
        return everyOperation;
    }

    /** The operations a scope selected, in the order they were given. Empty when {@link #everyOperation()}. */
    public List<RoutedOperation> operations() {
        return operations;
    }

    /** Whether it takes part in requests routed to this operation of this service. */
    public boolean routed(Service service, Operation<?, ?> operation) {
        if (everyOperation) {
            return true;
        }
        var ofService = selected.get(service);
        return ofService != null && ofService.contains(operation);
    }

    /** Whether some request that reaches the point is one it takes part in. */
    public boolean reaches(Point point) {
        return (point.beforeRouting() && beforeRouting)
                || (point.unrouted() && unrouted)
                || (point.routed() && (everyOperation || !operations.isEmpty()));
    }
}
