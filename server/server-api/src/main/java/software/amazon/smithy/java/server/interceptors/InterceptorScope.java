/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.interceptors;

import java.util.Set;
import java.util.function.Predicate;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.java.server.plugins.OperationScope;
import software.amazon.smithy.model.traits.Trait;

/**
 * Chooses the operations an interceptor applies to by the operation alone. Evaluated once per operation when the
 * server is built. {@link OperationScope} is the same with the hosting service in view.
 *
 * <p>An interceptor registered with a scope other than {@link #ALL} runs for requests routed to the operations
 * the scope selects, and for nothing else. Its {@code readBeforeExecution} and {@code modifyBeforeRouting} hooks
 * run before the operation is known, and a scoped interceptor that overrides one of them is refused when the
 * server is built unless its placement says {@code alsoBeforeRouting()}; its response and completion hooks do
 * not run for a request that was never routed unless its placement says {@code alsoUnrouted()}. See
 * {@link software.amazon.smithy.java.server.ServerBuilder#addInterceptor(String, ServerInterceptor,
 * java.util.function.Consumer)}.
 */
@FunctionalInterface
public interface InterceptorScope extends Predicate<ApiOperation<?, ?>> {

    InterceptorScope ALL = operation -> true;

    /** The same choice as an {@link OperationScope}. {@link #ALL} is {@link OperationScope#ALL}: no scope. */
    default OperationScope toOperationScope() {
        return this == ALL ? OperationScope.ALL : (service, operation) -> test(operation);
    }

    /** Operations with one of the given unqualified names. */
    static InterceptorScope forOperations(String... names) {
        var set = Set.of(names);
        return operation -> set.contains(operation.schema().id().getName());
    }

    /** Operations that carry the given trait. */
    static <T extends Trait> InterceptorScope whereTrait(Class<T> trait) {
        var key = TraitKey.get(trait);
        return operation -> operation.schema().hasTrait(key);
    }
}
