/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import software.amazon.smithy.java.server.Operation;
import software.amazon.smithy.java.server.Service;

/**
 * The operations a server hosts, each as one of its services hosts it, numbered in the order of the services and
 * of their operations. Services and operations are told apart by identity: the same operation shape hosted by two
 * services is two entries. Immutable; one is made for a resolution and shared by everything that says which
 * operations it applies to, so that each of those is a set of numbers and not a list of its own.
 */
public final class HostedOperations {

    private final List<Service> services;
    private final List<Participation.RoutedOperation> operations;
    private final Map<Service, Map<Operation<?, ?>, Integer>> indexes = new IdentityHashMap<>();

    private HostedOperations(List<Service> hosted) {
        var distinct = new ArrayList<Service>();
        var all = new ArrayList<Participation.RoutedOperation>();
        for (var service : hosted) {
            if (indexes.containsKey(service)) {
                continue;
            }
            Map<Operation<?, ?>, Integer> ofService = new IdentityHashMap<>();
            indexes.put(service, ofService);
            distinct.add(service);
            for (var operation : service.getAllOperations()) {
                if (ofService.putIfAbsent(operation, all.size()) == null) {
                    all.add(new Participation.RoutedOperation(service, operation));
                }
            }
        }
        this.services = List.copyOf(distinct);
        this.operations = List.copyOf(all);
    }

    /** The operations of the given services, as each returns them from {@code getAllOperations()} now. */
    public static HostedOperations of(List<Service> services) {
        return new HostedOperations(services);
    }

    /** The services, each once, in the order they were given. */
    public List<Service> services() {
        return services;
    }

    /** How many operations there are. */
    public int size() {
        return operations.size();
    }

    /** The operation with the given number, from 0. */
    public Participation.RoutedOperation get(int index) {
        return operations.get(index);
    }

    /** The number of an operation of a service, or -1 if that service does not host it here. */
    public int indexOf(Service service, Operation<?, ?> operation) {
        var ofService = indexes.get(service);
        if (ofService == null) {
            return -1;
        }
        var index = ofService.get(operation);
        return index == null ? -1 : index;
    }
}
