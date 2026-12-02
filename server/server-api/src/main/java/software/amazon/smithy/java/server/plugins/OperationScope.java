/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.Objects;
import java.util.Set;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.traits.Trait;

/**
 * Chooses the operations an interceptor runs for. Evaluated once for each operation of each service when the
 * server is built, never for a request; it must depend on nothing but its arguments.
 *
 * <p>An interceptor bound with a scope is <em>scoped</em>, whatever the scope selects, unless the scope is the
 * object {@link #ALL}. A scoped interceptor runs for requests routed to the operations its scope selects and for
 * nothing else: its {@code readBeforeExecution} and {@code modifyBeforeRouting} hooks, which run before the
 * operation is known, and its response and completion hooks for a request that was never routed, run only if its
 * binding says so ({@link InterceptorBinding#alsoBeforeRouting()}, {@link InterceptorBinding#alsoUnrouted()}).
 */
@FunctionalInterface
public interface OperationScope {

    /**
     * @param service the service that hosts the operation; the same operation shape in two services is asked twice
     * @param operation the operation's model
     */
    boolean test(Service service, ApiOperation<?, ?> operation);

    /** No scope: everything, including the points before routing and requests that were never routed. */
    OperationScope ALL = (service, operation) -> true;

    /** Every operation of the service with this id. */
    static OperationScope service(ShapeId service) {
        Objects.requireNonNull(service, "service");
        return (hosted, operation) -> hosted.schema() != null && service.equals(hosted.schema().id());
    }

    /** The operations with these ids. Full ids, so that two services' operations of one name are not confused. */
    static OperationScope operations(ShapeId... operations) {
        var ids = Set.of(operations);
        return (service, operation) -> ids.contains(operation.schema().id());
    }

    /** Operations that carry the given trait. */
    static <T extends Trait> OperationScope whereTrait(Class<T> trait) {
        var key = TraitKey.get(trait);
        return (service, operation) -> operation.schema().hasTrait(key);
    }

    /** Operations of a service that carries the given trait. */
    static <T extends Trait> OperationScope whereServiceTrait(Class<T> trait) {
        var key = TraitKey.get(trait);
        return (service, operation) -> service.schema() != null && service.schema().hasTrait(key);
    }

    /** The operations both scopes select. {@link #ALL} narrows nothing: combined with it, a scope stays itself. */
    default OperationScope and(OperationScope other) {
        Objects.requireNonNull(other, "other");
        if (this == ALL) {
            return other;
        }
        if (other == ALL) {
            return this;
        }
        return (service, operation) -> test(service, operation) && other.test(service, operation);
    }
}
