/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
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

    private static final Participation EVERYWHERE = new Participation(true, true, null, null);

    private final boolean beforeRouting;
    private final boolean unrouted;
    /** The operations a scope could select; null without a scope. */
    private final HostedOperations hosted;
    /** Those it selected, by their numbers in {@link #hosted}; null without a scope. */
    private final BitSet selected;

    private Participation(boolean beforeRouting, boolean unrouted, HostedOperations hosted, BitSet selected) {
        this.beforeRouting = beforeRouting;
        this.unrouted = unrouted;
        this.hosted = hosted;
        this.selected = selected;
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
     * @param hosted the operations the server hosts
     * @param selected the numbers, in {@code hosted}, of the operations its scope selects
     */
    public static Participation of(boolean beforeRouting, boolean unrouted, HostedOperations hosted, BitSet selected) {
        Objects.requireNonNull(hosted, "hosted");
        if (selected.length() > hosted.size()) {
            throw new IllegalArgumentException("Operation " + (selected.length() - 1) + " is selected, of "
                    + hosted.size());
        }
        return new Participation(beforeRouting, unrouted, hosted, (BitSet) selected.clone());
    }

    /** What a scoped interceptor has, from a list of the operations its scope selects. */
    public static Participation of(boolean beforeRouting, boolean unrouted, List<RoutedOperation> operations) {
        var services = new ArrayList<Service>();
        for (var routed : operations) {
            services.add(routed.service());
        }
        var hosted = HostedOperations.of(services);
        var selected = new BitSet(hosted.size());
        for (var routed : operations) {
            int index = hosted.indexOf(routed.service(), routed.operation());
            if (index < 0) {
                throw new IllegalArgumentException(routed.operation() + " is not an operation of service "
                        + routed.service().schema().id());
            }
            selected.set(index);
        }
        return new Participation(beforeRouting, unrouted, hosted, selected);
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
        return selected == null;
    }

    /**
     * The operations a scope selected, in the order the server hosts them. Empty when {@link #everyOperation()}.
     */
    public List<RoutedOperation> operations() {
        if (selected == null) {
            return List.of();
        }
        var operations = new ArrayList<RoutedOperation>(selected.cardinality());
        for (int index = selected.nextSetBit(0); index >= 0; index = selected.nextSetBit(index + 1)) {
            operations.add(hosted.get(index));
        }
        return List.copyOf(operations);
    }

    /** Whether it takes part in requests routed to this operation of this service. */
    public boolean routed(Service service, Operation<?, ?> operation) {
        if (selected == null) {
            return true;
        }
        int index = hosted.indexOf(service, operation);
        return index >= 0 && selected.get(index);
    }

    /** Whether some request that reaches the point is one it takes part in. */
    public boolean reaches(Point point) {
        return (point.beforeRouting() && beforeRouting)
                || (point.unrouted() && unrouted)
                || (point.routed() && (selected == null || !selected.isEmpty()));
    }
}
