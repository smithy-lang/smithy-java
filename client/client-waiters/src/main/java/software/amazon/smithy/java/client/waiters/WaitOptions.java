/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.waiters;

import java.time.Duration;
import java.util.Objects;
import software.amazon.smithy.java.client.core.RequestOverrideConfig;
import software.amazon.smithy.java.client.waiters.backoff.BackoffStrategy;

/**
 * Options for a single {@link Waiter#waitFor wait}.
 *
 * <p>Settings left unset fall back to those configured on the waiter.
 *
 * <p>Example usage<pre>{@code
 * var options = WaitOptions.builder()
 *         .maxWaitTime(Duration.ofMinutes(5))
 *         .backoffStrategy(BackoffStrategy.getDefault(1000L, 10_000L))
 *         .build();
 * var result = waiter.waitFor(input, options);
 * }</pre>
 */
public final class WaitOptions {
    private final Duration maxWaitTime;
    private final BackoffStrategy backoffStrategy;
    private final RequestOverrideConfig overrideConfig;

    private WaitOptions(Builder builder) {
        this.maxWaitTime = Objects.requireNonNull(builder.maxWaitTime, "maxWaitTime cannot be null");
        this.backoffStrategy = builder.backoffStrategy;
        this.overrideConfig = builder.overrideConfig;
    }

    /**
     * Create a new {@link Builder}.
     *
     * @return the builder.
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Get the maximum amount of time to wait.
     *
     * @return the maximum wait time.
     */
    public Duration maxWaitTime() {
        return maxWaitTime;
    }

    /**
     * Get the backoff strategy used to compute the delay between polls.
     *
     * @return the backoff strategy, or {@code null} to use the waiter's strategy.
     */
    public BackoffStrategy backoffStrategy() {
        return backoffStrategy;
    }

    /**
     * Get the override config to use for polling requests.
     *
     * @return the override config, or {@code null} to use the waiter's override config.
     */
    public RequestOverrideConfig overrideConfig() {
        return overrideConfig;
    }

    /**
     * Builder used to create {@link WaitOptions}.
     */
    public static final class Builder {
        private Duration maxWaitTime;
        private BackoffStrategy backoffStrategy;
        private RequestOverrideConfig overrideConfig;

        private Builder() {}

        /**
         * Set the maximum amount of time to wait. Required.
         *
         * @param maxWaitTime maximum amount of time to wait.
         * @return this builder.
         */
        public Builder maxWaitTime(Duration maxWaitTime) {
            this.maxWaitTime = Objects.requireNonNull(maxWaitTime, "maxWaitTime cannot be null");
            return this;
        }

        /**
         * Set the backoff strategy used to compute the delay between polls.
         *
         * @param backoffStrategy backoff strategy to use, or {@code null} to use the waiter's strategy.
         * @return this builder.
         */
        public Builder backoffStrategy(BackoffStrategy backoffStrategy) {
            this.backoffStrategy = backoffStrategy;
            return this;
        }

        /**
         * Set the override config to use for polling requests.
         *
         * @param overrideConfig override config to use, or {@code null} to use the waiter's override config.
         * @return this builder.
         */
        public Builder overrideConfig(RequestOverrideConfig overrideConfig) {
            this.overrideConfig = overrideConfig;
            return this;
        }

        /**
         * Create the {@link WaitOptions}.
         *
         * @return the options.
         * @throws NullPointerException if {@link #maxWaitTime(Duration)} was not set.
         */
        public WaitOptions build() {
            return new WaitOptions(this);
        }
    }
}
