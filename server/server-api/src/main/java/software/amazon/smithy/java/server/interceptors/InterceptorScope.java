/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.interceptors;

import java.util.Set;
import java.util.function.Predicate;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.model.traits.Trait;

/**
 * Chooses the operations an interceptor applies to. Evaluated once per operation when the server is built.
 *
 * <p>Scoping does not apply to {@code readBeforeExecution}, {@code modifyBeforeRouting} or hooks of a request that
 * was never routed: those run for every interceptor.
 */
@FunctionalInterface
public interface InterceptorScope extends Predicate<ApiOperation<?, ?>> {

    InterceptorScope ALL = operation -> true;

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
