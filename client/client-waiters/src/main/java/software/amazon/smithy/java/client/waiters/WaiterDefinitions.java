/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.waiters;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import software.amazon.smithy.java.client.waiters.backoff.BackoffStrategy;
import software.amazon.smithy.java.client.waiters.jmespath.Comparator;
import software.amazon.smithy.java.client.waiters.jmespath.JMESPathBiPredicate;
import software.amazon.smithy.java.client.waiters.jmespath.JMESPathPredicate;
import software.amazon.smithy.java.client.waiters.matching.Matcher;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.waiters.Matcher.ErrorTypeMember;
import software.amazon.smithy.waiters.Matcher.InputOutputMember;
import software.amazon.smithy.waiters.Matcher.OutputMember;
import software.amazon.smithy.waiters.Matcher.SuccessMember;
import software.amazon.smithy.waiters.PathMatcher;
import software.amazon.smithy.waiters.WaitableTrait;

/**
 * Converts modeled Smithy waiter definitions into runtime {@link Waiter}s.
 */
final class WaiterDefinitions {

    private static final String RESOURCE_SUFFIX = ".waiters.json";
    private static final TraitKey<WaitableTrait> WAITABLE_TRAIT = TraitKey.get(WaitableTrait.class);

    // Definitions bundled next to a class, loaded the first time one of its waiters is requested.
    private static final ClassValue<Map<String, software.amazon.smithy.waiters.Waiter>> BUNDLED = new ClassValue<>() {
        @Override
        protected Map<String, software.amazon.smithy.waiters.Waiter> computeValue(Class<?> owner) {
            return loadBundled(owner);
        }
    };

    private WaiterDefinitions() {}

    static <I extends SerializableStruct, O extends SerializableStruct> Waiter<I, O> fromDefinition(
            Waiter.Waitable<I, O> pollingFunction,
            software.amazon.smithy.waiters.Waiter definition
    ) {
        return fromDefinition(pollingFunction, definition, null);
    }

    private static <I extends SerializableStruct, O extends SerializableStruct> Waiter<I, O> fromDefinition(
            Waiter.Waitable<I, O> pollingFunction,
            software.amazon.smithy.waiters.Waiter definition,
            String waiterName
    ) {
        // Min and max delay are always modeled in seconds.
        var builder = Waiter.builder(pollingFunction)
                .name(waiterName)
                .backoffStrategy(BackoffStrategy.getDefault(
                        definition.getMinDelay() * 1000L,
                        definition.getMaxDelay() * 1000L));
        // Acceptors are evaluated in modeled order.
        for (var acceptor : definition.getAcceptors()) {
            Matcher<I, O> matcher = convertMatcher(acceptor.getMatcher());
            switch (acceptor.getState()) {
                case SUCCESS -> builder.success(matcher);
                case FAILURE -> builder.failure(matcher);
                case RETRY -> builder.retry(matcher);
            }
        }
        return builder.build();
    }

    static <I extends SerializableStruct, O extends SerializableStruct> Waiter<I, O> fromModel(
            ApiOperation<I, O> operation,
            String waiterName,
            Waiter.Waitable<I, O> pollingFunction
    ) {
        var operationId = operation.schema().id();
        var trait = operation.schema().getTrait(WAITABLE_TRAIT);
        if (trait == null) {
            throw new IllegalArgumentException("Operation " + operationId
                    + " has no waiters. Its schema must have the " + WaitableTrait.ID + " trait.");
        }
        var definition = trait.getWaiters().get(waiterName);
        if (definition == null) {
            throw new IllegalArgumentException("Operation " + operationId + " has no waiter named '"
                    + waiterName + "'. Available waiters: " + trait.getWaiters().keySet());
        }
        return fromDefinition(pollingFunction, definition, waiterName);
    }

    static <I extends SerializableStruct, O extends SerializableStruct> Waiter<I, O> fromResource(
            Waiter.Waitable<I, O> pollingFunction,
            Class<?> owner,
            String waiterName
    ) {
        var definitions = BUNDLED.get(owner);
        var definition = definitions.get(waiterName);
        if (definition == null) {
            throw new IllegalArgumentException("No waiter named '" + waiterName + "' is bundled with "
                    + owner.getName() + ". Available waiters: " + definitions.keySet());
        }
        return fromDefinition(pollingFunction, definition, waiterName);
    }

    private static Map<String, software.amazon.smithy.waiters.Waiter> loadBundled(Class<?> owner) {
        var resource = owner.getSimpleName() + RESOURCE_SUFFIX;
        try (var stream = owner.getResourceAsStream(resource)) {
            if (stream == null) {
                throw new IllegalStateException("Missing waiter definitions resource " + resource
                        + " for " + owner.getName());
            }
            var node = Node.parse(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            Map<String, software.amazon.smithy.waiters.Waiter> result = new HashMap<>();
            for (var entry : node.expectObjectNode().getStringMap().entrySet()) {
                result.put(entry.getKey(), software.amazon.smithy.waiters.Waiter.fromNode(entry.getValue()));
            }
            return Collections.unmodifiableMap(result);
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to read waiter definitions resource " + resource, e);
        }
    }

    private static <I extends SerializableStruct, O extends SerializableStruct> Matcher<I, O> convertMatcher(
            software.amazon.smithy.waiters.Matcher<?> matcher
    ) {
        return switch (matcher) {
            case OutputMember m -> Matcher.output(new JMESPathPredicate<>(
                    m.getValue().getPath(),
                    m.getValue().getExpected(),
                    comparator(m.getValue())));
            case InputOutputMember m -> Matcher.inputOutput(new JMESPathBiPredicate<>(
                    m.getValue().getPath(),
                    m.getValue().getExpected(),
                    comparator(m.getValue())));
            case SuccessMember m -> Matcher.success(m.getValue());
            case ErrorTypeMember m -> Matcher.errorType(m.getValue());
            default -> throw new IllegalArgumentException("Unsupported waiter matcher: " + matcher.getMemberName());
        };
    }

    private static Comparator comparator(PathMatcher pathMatcher) {
        // The runtime comparator constants share names with the modeled comparators.
        return Comparator.valueOf(pathMatcher.getComparator().name());
    }
}
