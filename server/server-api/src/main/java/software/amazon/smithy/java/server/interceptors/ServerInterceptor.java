/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.interceptors;

import software.amazon.smithy.java.core.schema.SerializableStruct;

/**
 * Observes and modifies requests as the server handles them.
 *
 * <p>{@code read*} hooks observe. {@code modify*} hooks return a replacement. {@link #interceptCall} wraps the
 * handler. Hooks run in the order they are declared here; within one hook, interceptors run in registration order.
 * A hook that an interceptor does not override costs nothing at request time.
 *
 * <p>Hooks run on the request's virtual thread and may block.
 *
 * <h2>Errors</h2>
 * <ul>
 *     <li>A failure in a hook or step after routing and up to the handler skips ahead to
 *     {@link #modifyBeforeSerialization} with the error as the outcome. {@link #readAfterInvocation} runs only if
 *     the handler was reached.</li>
 *     <li>A failure before or during routing has no operation. The hooks from {@link #readAfterRouting} to
 *     {@link #readBeforeSerialization} are skipped and the remaining hooks run with the operation absent.</li>
 *     <li>A {@code read*} hook that throws never replaces an error the request already has.</li>
 *     <li>{@link #readAfterExecution} always runs, exactly once.</li>
 * </ul>
 *
 * <h2>Streaming</h2>
 * Hooks see streaming members and bodies unconsumed. An interceptor that consumes a stream must replace it.
 */
public interface ServerInterceptor {

    /**
     * Always called once, first, before anything is known about the request beyond its transport form.
     */
    default void readBeforeExecution(RequestHook<?> hook) {}

    /**
     * May replace the transport request before the protocol is chosen and the operation routed.
     *
     * <p>This is the only hook that may rewrite the request: rewrites after authentication would invalidate what
     * was authenticated.
     */
    default <RequestT> RequestT modifyBeforeRouting(RequestHook<RequestT> hook) {
        return hook.request();
    }

    /** The operation and protocol are known. */
    default void readAfterRouting(OperationRequestHook<?, ?, ?> hook) {}

    default void readBeforeAuthentication(OperationRequestHook<?, ?, ?> hook) {}

    /** The caller's identity, if any, is in the context. */
    default void readAfterAuthentication(OperationRequestHook<?, ?, ?> hook) {}

    default void readBeforeDeserialization(OperationRequestHook<?, ?, ?> hook) {}

    default void readAfterDeserialization(InputHook<?, ?, ?> hook) {}

    /** Returns the input to validate and pass to the handler. */
    default <I extends SerializableStruct> I modifyBeforeValidation(InputHook<I, ?, ?> hook) {
        return hook.input();
    }

    default void readAfterValidation(InputHook<?, ?, ?> hook) {}

    default void readBeforeAuthorization(InputHook<?, ?, ?> hook) {}

    default void readAfterAuthorization(InputHook<?, ?, ?> hook) {}

    /**
     * Whether this interceptor wraps the handler with {@link #interceptCall}. Checked once when the server is built.
     */
    default boolean interceptCalls() {
        return false;
    }

    /**
     * Wraps the handler. Called only if {@link #interceptCalls} returns true. The first registered interceptor is
     * outermost.
     *
     * @param hook the validated, authorized input
     * @param next the rest of the call; may be called at most once
     * @return the output
     */
    default <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
            InputHook<I, O, ?> hook,
            NextCall<I, O> next
    ) {
        return next.proceed(hook.input());
    }

    /** The handler returned or threw. Not called if the handler was never reached. */
    default void readAfterInvocation(OutputHook<?, ?, ?> hook) {}

    /**
     * May replace the outcome: return a success to recover from an error, or a failure to replace the output or
     * the error.
     */
    default <O extends SerializableStruct> Outcome<O> modifyBeforeSerialization(OutputHook<?, O, ?> hook) {
        return hook.outcome();
    }

    default void readBeforeSerialization(OutputHook<?, ?, ?> hook) {}

    /** The response is serialized but not yet committed to the transport. */
    default void readAfterSerialization(ResponseHook<?, ?, ?, ?> hook) {}

    /** May replace the transport response before it is committed. */
    default <ResponseT> ResponseT modifyBeforeTransmit(ResponseHook<?, ?, ?, ResponseT> hook) {
        return hook.response();
    }

    default void readBeforeTransmit(ResponseHook<?, ?, ?, ?> hook) {}

    /** The response has been handed to the transport. */
    default void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {}

    /** Always called once, last, after the exchange has ended and its buffers have been released. */
    default void readAfterExecution(CompletionHook hook) {}
}
