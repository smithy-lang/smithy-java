/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.waiters;

import java.time.Duration;
import software.amazon.smithy.java.core.schema.SerializableStruct;

/**
 * The result of a {@link Waiter} that reached a {@code SUCCESS} state.
 *
 * <p>A waiter can succeed because an acceptor matched the output of a poll, or because an acceptor matched an error
 * returned by a poll, such as a {@code NotFound} error for a waiter that waits for a resource to be deleted. In the
 * latter case there is no output, and {@link #output()} returns {@code null}.
 *
 * @param <O> Output type of the polling function.
 */
public final class WaiterResult<O extends SerializableStruct> {
    private final String waiterName;
    private final O output;
    private final String matchedErrorType;
    private final int attempts;
    private final Duration elapsed;

    WaiterResult(String waiterName, O output, String matchedErrorType, int attempts, Duration elapsed) {
        this.waiterName = waiterName;
        this.output = output;
        this.matchedErrorType = matchedErrorType;
        this.attempts = attempts;
        this.elapsed = elapsed;
    }

    /**
     * Get the output of the final poll.
     *
     * @return the output, or {@code null} if the wait ended because an acceptor matched an error.
     */
    public O output() {
        return output;
    }

    /**
     * Get the output of the final poll, failing if there is none.
     *
     * @return the output.
     * @throws IllegalStateException if the wait ended because an acceptor matched an error and there is no output.
     */
    public O expectOutput() {
        if (output == null) {
            var message = new StringBuilder("Waiter ");
            if (waiterName != null) {
                message.append(waiterName).append(' ');
            }
            if (matchedErrorType != null) {
                message.append("ended on matched error ").append(matchedErrorType).append(" and has no output");
            } else {
                message.append("has no output");
            }
            throw new IllegalStateException(message.toString());
        }
        return output;
    }

    /**
     * Get the number of times the resource was polled.
     *
     * @return the number of attempts, at least 1.
     */
    public int attempts() {
        return attempts;
    }

    /**
     * Get how long the waiter waited.
     *
     * @return the elapsed time.
     */
    public Duration elapsed() {
        return elapsed;
    }

    @Override
    public String toString() {
        return "WaiterResult{"
                + "waiter=" + waiterName
                + ", output=" + output
                + ", matchedErrorType=" + matchedErrorType
                + ", attempts=" + attempts
                + ", elapsed=" + elapsed
                + '}';
    }
}
