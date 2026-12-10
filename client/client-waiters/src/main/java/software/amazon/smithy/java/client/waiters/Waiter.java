/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.waiters;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import software.amazon.smithy.java.client.core.RequestOverrideConfig;
import software.amazon.smithy.java.client.waiters.backoff.BackoffStrategy;
import software.amazon.smithy.java.client.waiters.matching.Matcher;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.utils.SmithyInternalApi;

/**
 * Waiters are used to poll a resource until a desired state is reached, or until it is determined that the resource
 * has reached an undesirable terminal state.
 *
 * <p>Waiters will repeatedly poll for the state of a resource using a provided polling function. The state of the
 * resource is then evaluated using a number of {@code Acceptor}s. These acceptors are evaluated in a fixed order and
 * can transition the state of the waiter if they determine the resource state matches some condition.
 *
 * <p>{@code SUCCESS} and {@code FAILURE} states are terminal states for Waiters and will cause the waiter to complete, returning the
 * terminal status. The default waiter state {@code RETRY} causes the waiter to retry polling the resource state. Retries are
 * performed using an exponential backoff approach with jitter.
 *
 * <p>Example usage<pre>{@code
 * var waiter = Waiter.builder(client::getFoo)
 *                 .success(Matcher.output(o -> o.status().equals("DONE")))
 *                 .failure(Matcher.output(o -> o.status().equals("STOPPED")))
 *                 .build();
 * waiter.wait(GetFooInput.builder().id("my-id").build(), 1000);
 * }</pre>
 *
 * <p>Waiters may be subclassed to add convenience overloads, such as methods that accept other input types and
 * delegate to {@link #waitFor(SerializableStruct, Duration)}. Subclasses are created from an existing waiter using
 * {@link #Waiter(Waiter)}. The waiting and configuration methods are final, so a subclass adds behavior but can't
 * change how waiting works.
 *
 * @param <I> Input type of resource polling function.
 * @param <O> Output type of resource polling function.
 * @see <a href="https://smithy.io/2.0/additional-specs/waiters.html">Waiter Specification</a>
 */
public class Waiter<I extends SerializableStruct, O extends SerializableStruct> implements WaiterSettings {
    private final Waitable<I, O> pollingFunction;
    private final List<Acceptor<I, O>> acceptors;
    private final String name;
    private BackoffStrategy backoffStrategy;
    private RequestOverrideConfig overrideConfig;

    private Waiter(Builder<I, O> builder) {
        this.pollingFunction = builder.pollingFunction;
        this.acceptors = Collections.unmodifiableList(builder.acceptors);
        this.backoffStrategy = Objects.requireNonNullElse(builder.backoffStrategy, BackoffStrategy.getDefault());
        this.name = builder.name;
    }

    /**
     * Create a waiter that uses the configuration of another waiter.
     *
     * <p>The new waiter uses the polling function, acceptors, and name of {@code other}, along with the backoff
     * strategy and override config {@code other} has when this constructor is called. Later changes to either waiter's
     * settings don't affect the other.
     *
     * @param other Waiter to copy the configuration of.
     */
    protected Waiter(Waiter<I, O> other) {
        Objects.requireNonNull(other, "other cannot be null");
        this.pollingFunction = other.pollingFunction;
        this.acceptors = other.acceptors;
        this.name = other.name;
        this.backoffStrategy = other.backoffStrategy;
        this.overrideConfig = other.overrideConfig;
    }

    /**
     * Wait for the resource to reach a terminal state.
     *
     * @param input Input to use for polling function.
     * @param maxWaitTime maximum amount of time for waiter to wait.
     * @throws WaiterFailureException if the waiter reaches a FAILURE state
     */
    public final void wait(I input, Duration maxWaitTime) {
        wait(input, maxWaitTime.toMillis());
    }

    /**
     * Wait for the resource to reach a terminal state.
     *
     * @param input Input to use for polling function.
     * @param maxWaitTimeMillis maximum wait time
     * @throws WaiterFailureException if the waiter reaches a FAILURE state
     */
    public final void wait(I input, long maxWaitTimeMillis) {
        poll(input, maxWaitTimeMillis, backoffStrategy, overrideConfig);
    }

    /**
     * Wait for the resource to reach a terminal state and return the result of the wait.
     *
     * <p>Uses the backoff strategy and override config configured on this waiter.
     *
     * @param input Input to use for polling function.
     * @param maxWaitTime maximum amount of time for waiter to wait.
     * @return the result of the wait, including the output of the final poll, if any.
     * @throws WaiterFailureException if the waiter reaches a FAILURE state, times out, or fails while polling.
     */
    public final WaiterResult<O> waitFor(I input, Duration maxWaitTime) {
        return poll(input, maxWaitTime.toMillis(), backoffStrategy, overrideConfig);
    }

    /**
     * Wait for the resource to reach a terminal state using the given options, and return the result of the wait.
     *
     * <p>Settings that {@code options} leaves unset fall back to the backoff strategy and override config configured
     * on this waiter.
     *
     * @param input Input to use for polling function.
     * @param options Options that configure this wait.
     * @return the result of the wait, including the output of the final poll, if any.
     * @throws WaiterFailureException if the waiter reaches a FAILURE state, times out, or fails while polling.
     */
    public final WaiterResult<O> waitFor(I input, WaitOptions options) {
        Objects.requireNonNull(options, "options cannot be null");
        var backoff = Objects.requireNonNullElse(options.backoffStrategy(), backoffStrategy);
        var override = options.overrideConfig() != null ? options.overrideConfig() : overrideConfig;
        return poll(input, options.maxWaitTime().toMillis(), backoff, override);
    }

    private WaiterResult<O> poll(
            I input,
            long maxWaitTimeMillis,
            BackoffStrategy backoff,
            RequestOverrideConfig override
    ) {
        int attemptNumber = 0;
        long startNanos = System.nanoTime();

        while (true) {
            attemptNumber++;

            ModeledException exception = null;
            O output = null;
            // Execute call to get input and output types
            try {
                output = pollingFunction.poll(input, override);
            } catch (ModeledException modeledException) {
                exception = modeledException;
            } catch (Exception exc) {
                throw WaiterFailureException.builder()
                        .message("Waiter encountered unexpected, unmodeled exception while polling.")
                        .attemptNumber(attemptNumber)
                        .cause(exc)
                        .totalTimeMillis(elapsedMillis(startNanos))
                        .build();
            }

            WaiterState state;
            try {
                state = resolveState(input, output, exception);
            } catch (Exception exc) {
                throw WaiterFailureException.builder()
                        .message("Waiter encountered unexpected exception.")
                        .cause(exc)
                        .attemptNumber(attemptNumber)
                        .totalTimeMillis(elapsedMillis(startNanos))
                        .build();
            }

            switch (state) {
                case SUCCESS:
                    var errorType = exception == null ? null : exception.schema().id().getName();
                    var elapsed = Duration.ofNanos(System.nanoTime() - startNanos);
                    return new WaiterResult<>(name, output, errorType, attemptNumber, elapsed);
                case RETRY:
                    waitToRetry(attemptNumber, maxWaitTimeMillis, startNanos, backoff);
                    break;
                case FAILURE:
                    throw WaiterFailureException.builder()
                            .message("Waiter reached terminal, FAILURE state")
                            .attemptNumber(attemptNumber)
                            .totalTimeMillis(elapsedMillis(startNanos))
                            .build();
            }
        }
    }

    private static long elapsedMillis(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    private WaiterState resolveState(I input, O output, ModeledException exception) {
        // Update state based on first matcher that matches
        for (Acceptor<I, O> acceptor : acceptors) {
            if (acceptor.matcher().matches(input, output, exception)) {
                return acceptor.state();
            }
        }

        // If there was an unmatched exception return failure
        if (exception != null) {
            throw exception;
        }

        // Otherwise retry
        return WaiterState.RETRY;
    }

    private static void waitToRetry(
            int attemptNumber,
            long maxWaitTimeMillis,
            long startNanos,
            BackoffStrategy backoff
    ) {
        long elapsedTimeMillis = elapsedMillis(startNanos);
        long remainingTime = maxWaitTimeMillis - elapsedTimeMillis;

        if (remainingTime < 0) {
            throw WaiterFailureException.builder()
                    .message("Waiter timed out after " + attemptNumber + " retry attempts.")
                    .attemptNumber(attemptNumber)
                    .totalTimeMillis(elapsedTimeMillis)
                    .build();
        }
        var delay = backoff.computeNextDelayInMills(attemptNumber, remainingTime);
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw WaiterFailureException.builder()
                    .message("Waiter interrupted while waiting to retry.")
                    .attemptNumber(attemptNumber)
                    .totalTimeMillis(elapsedMillis(startNanos))
                    .build();
        }
    }

    /**
     * Get the name of the waiter.
     *
     * <p>Waiters created from a modeled {@code waitable} trait with {@link #fromModel} or {@link #fromResource} use
     * the modeled waiter name. Other waiters have the name given to {@link Builder#name(String)}, if any.
     *
     * @return the waiter name, or null if the waiter has no name.
     */
    public final String name() {
        return name;
    }

    @Override
    public final void backoffStrategy(BackoffStrategy backoffStrategy) {
        this.backoffStrategy = Objects.requireNonNull(backoffStrategy, "backoffStrategy cannot be null.");
    }

    @Override
    public final void overrideConfig(RequestOverrideConfig overrideConfig) {
        this.overrideConfig = Objects.requireNonNull(overrideConfig, "overrideConfig cannot be null.");
    }

    /**
     * Create a new {@link Builder}.
     *
     * @param pollingFunction Client call that will be used to poll for the resource state.
     * @return new {@link Builder} instance.
     * @param <I> Input shape type
     * @param <O> Output shape type
     */
    public static <I extends SerializableStruct,
            O extends SerializableStruct> Builder<I, O> builder(Waitable<I, O> pollingFunction) {
        return new Builder<>(pollingFunction);
    }

    /**
     * Create a waiter from a waiter modeled with the {@code smithy.waiters#waitable} trait on an operation.
     *
     * <p>The operation's schema must carry the {@code waitable} trait. Schemas created from a model, such as those
     * used by dynamic clients, include it.
     *
     * <p>Example usage with a dynamic client<pre>{@code
     * ApiOperation<StructDocument, StructDocument> operation = client.getOperation("GetFoo");
     * Waiter<StructDocument, StructDocument> waiter = Waiter.fromModel(
     *         operation,
     *         "FooExists",
     *         (input, override) -> (StructDocument) client.call("GetFoo", input, override));
     * var input = (StructDocument) client.createStruct(
     *         operation.inputSchema().id(),
     *         Document.ofObject(Map.of("id", "my-id")));
     * WaiterResult<StructDocument> result = waiter.waitFor(input, Duration.ofMinutes(5));
     * }</pre>
     *
     * <p>{@code DynamicClient#waiter(String)} wraps this method and is the simpler way to use modeled waiters with a
     * dynamic client.
     *
     * @param operation Operation that defines the waiter.
     * @param waiterName Name of the waiter, as modeled in the {@code waitable} trait.
     * @param pollingFunction Client call that will be used to poll for the resource state.
     * @return the waiter.
     * @param <I> Input shape type
     * @param <O> Output shape type
     * @throws IllegalArgumentException if the operation does not define the waiter.
     */
    public static <I extends SerializableStruct, O extends SerializableStruct> Waiter<I, O> fromModel(
            ApiOperation<I, O> operation,
            String waiterName,
            Waitable<I, O> pollingFunction
    ) {
        return WaiterDefinitions.fromModel(operation, waiterName, pollingFunction);
    }

    /**
     * Create a waiter from a modeled Smithy waiter definition.
     *
     * <p>Acceptors are evaluated in their modeled order, and the modeled minimum and maximum delays configure the
     * default backoff strategy.
     *
     * @param pollingFunction Client call that will be used to poll for the resource state.
     * @param definition Modeled waiter definition.
     * @return the waiter.
     * @param <I> Input shape type
     * @param <O> Output shape type
     */
    public static <I extends SerializableStruct, O extends SerializableStruct> Waiter<I, O> fromDefinition(
            Waitable<I, O> pollingFunction,
            software.amazon.smithy.waiters.Waiter definition
    ) {
        return WaiterDefinitions.fromDefinition(pollingFunction, definition);
    }

    /**
     * Create a waiter from definitions bundled as a resource next to a class.
     *
     * <p>The resource is named {@code <SimpleName>.waiters.json}, lives in the same package as {@code owner}, and
     * contains a JSON object that maps waiter names to modeled waiter definitions. It is read once per class, the
     * first time one of its waiters is requested. Generated waiter containers use this method.
     *
     * @param pollingFunction Client call that will be used to poll for the resource state.
     * @param owner Class the definitions are bundled with.
     * @param waiterName Name of the waiter.
     * @return the waiter.
     * @param <I> Input shape type
     * @param <O> Output shape type
     * @throws IllegalArgumentException if no waiter with the given name is bundled with the class.
     * @throws IllegalStateException if the resource is missing.
     */
    @SmithyInternalApi
    public static <I extends SerializableStruct, O extends SerializableStruct> Waiter<I, O> fromResource(
            Waitable<I, O> pollingFunction,
            Class<?> owner,
            String waiterName
    ) {
        return WaiterDefinitions.fromResource(pollingFunction, owner, waiterName);
    }

    /**
     * Static builder for {@link Waiter}.
     *
     * @param <I> Polling function input shape type
     * @param <O> Polling function output shape type
     */
    public static final class Builder<I extends SerializableStruct, O extends SerializableStruct> {
        private final List<Acceptor<I, O>> acceptors = new ArrayList<>();
        private final Waitable<I, O> pollingFunction;
        private BackoffStrategy backoffStrategy;
        private String name;

        private Builder(Waitable<I, O> pollingFunction) {
            this.pollingFunction = pollingFunction;
        }

        /**
         * Add a matcher to the Waiter that will transition the waiter to a SUCCESS state if matched.
         *
         * @param matcher matcher to add
         * @return this builder
         */
        public Builder<I, O> success(Matcher<I, O> matcher) {
            this.acceptors.add(new Acceptor<>(WaiterState.SUCCESS, matcher));
            return this;
        }

        /**
         * Add a matcher to the Waiter that will transition the waiter to a FAILURE state if matched.
         *
         * @param matcher matcher to add
         * @return this builder
         */
        public Builder<I, O> failure(Matcher<I, O> matcher) {
            this.acceptors.add(new Acceptor<>(WaiterState.FAILURE, matcher));
            return this;
        }

        /**
         * Add a matcher to the Waiter that will transition the waiter to a FAILURE state if matched.
         *
         * @param matcher acceptor to add
         * @return this builder
         */
        public Builder<I, O> retry(Matcher<I, O> matcher) {
            this.acceptors.add(new Acceptor<>(WaiterState.RETRY, matcher));
            return this;
        }

        /**
         * Backoff strategy to use when polling for resource state.
         *
         * @param backoffStrategy backoff strategy to use
         * @return this builder
         */
        public Builder<I, O> backoffStrategy(BackoffStrategy backoffStrategy) {
            this.backoffStrategy = Objects.requireNonNull(backoffStrategy, "backoffStrategy cannot be null");
            return this;
        }

        /**
         * Set the name of the waiter, used to describe the waiter in results and errors.
         *
         * @param name Name of the waiter.
         * @return this builder
         */
        public Builder<I, O> name(String name) {
            this.name = name;
            return this;
        }

        /**
         * Create an immutable {@link Waiter} instance.
         *
         * @return the built {@code Waiter} object.
         */
        public Waiter<I, O> build() {
            return new Waiter<>(this);
        }
    }

    /**
     * Interface representing a function that can be polled for the state of a resource.
     */
    @FunctionalInterface
    public interface Waitable<I extends SerializableStruct, O extends SerializableStruct> {
        O poll(I input, RequestOverrideConfig requestContext);
    }
}
