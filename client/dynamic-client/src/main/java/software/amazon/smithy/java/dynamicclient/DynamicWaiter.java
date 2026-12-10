/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.dynamicclient;

import java.time.Duration;
import java.util.Map;
import software.amazon.smithy.java.client.waiters.WaitOptions;
import software.amazon.smithy.java.client.waiters.Waiter;
import software.amazon.smithy.java.client.waiters.WaiterFailureException;
import software.amazon.smithy.java.client.waiters.WaiterResult;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.dynamicschemas.StructDocument;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * A waiter modeled with the {@code smithy.waiters#waitable} trait, used with a {@link DynamicClient}.
 *
 * <p>Get a waiter by name with {@link DynamicClient#waiter(String)}. Input is converted to the input structure of the
 * operation that defines the waiter. Waiters are thread-safe and can be reused.
 *
 * <p>A {@code DynamicWaiter} is a {@link Waiter} of {@link StructDocument}s, so it can be used anywhere a
 * {@code Waiter<StructDocument, StructDocument>} is expected. In addition to the inherited methods that take a
 * {@code StructDocument}, it accepts input as a {@link Map} or {@link Document}.
 *
 * <p>Example usage<pre>{@code
 * var result = client.waiter("SprocketExists")
 *         .waitFor(Map.of("id", "my-id"), Duration.ofMinutes(5));
 * var sprocket = result.expectOutput();
 * }</pre>
 */
public final class DynamicWaiter extends Waiter<StructDocument, StructDocument> {
    private final ApiOperation<StructDocument, StructDocument> operation;
    private final ShapeId serviceId;

    DynamicWaiter(
            Waiter<StructDocument, StructDocument> waiter,
            ApiOperation<StructDocument, StructDocument> operation,
            ShapeId serviceId
    ) {
        super(waiter);
        this.operation = operation;
        this.serviceId = serviceId;
    }

    /**
     * Wait for the resource to reach a terminal state, using {@link Document#ofObject(Object)} to create the input.
     *
     * @param input Input of the polled operation.
     * @param maxWaitTime Maximum amount of time to wait.
     * @return the result of the wait.
     * @throws WaiterFailureException if the waiter reaches a FAILURE state, times out, or fails while polling.
     */
    public WaiterResult<StructDocument> waitFor(Map<String, Object> input, Duration maxWaitTime) {
        return waitFor(Document.ofObject(input), maxWaitTime);
    }

    /**
     * Wait for the resource to reach a terminal state.
     *
     * @param input Input of the polled operation.
     * @param maxWaitTime Maximum amount of time to wait.
     * @return the result of the wait.
     * @throws WaiterFailureException if the waiter reaches a FAILURE state, times out, or fails while polling.
     */
    public WaiterResult<StructDocument> waitFor(Document input, Duration maxWaitTime) {
        return waitFor(toInput(input), maxWaitTime);
    }

    /**
     * Wait for the resource to reach a terminal state using the given options.
     *
     * <p>Settings that {@code options} leaves unset use the waiter's modeled defaults.
     *
     * @param input Input of the polled operation.
     * @param options Options that configure this wait.
     * @return the result of the wait.
     * @throws WaiterFailureException if the waiter reaches a FAILURE state, times out, or fails while polling.
     */
    public WaiterResult<StructDocument> waitFor(Document input, WaitOptions options) {
        return waitFor(toInput(input), options);
    }

    private StructDocument toInput(Document input) {
        return StructDocument.of(operation.inputSchema(), input, serviceId);
    }

    @Override
    public String toString() {
        return "DynamicWaiter{name=" + name() + ", operation=" + operation.schema().id() + '}';
    }
}
