/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.core.interceptors;

import java.util.List;
import software.amazon.smithy.java.client.core.ClientConfig;
import software.amazon.smithy.java.client.core.ClientContext;
import software.amazon.smithy.java.client.core.RequestOverrideConfig;
import software.amazon.smithy.java.core.schema.SerializableStruct;

/**
 * An interceptor allows injecting code into the client's request execution pipeline.
 *
 * <p>Terminology:
 *
 * <ul>
 *     <li>Input: The modeled input of an operation.</li>
 *     <li>Output: The modeled output of an operation.</li>
 *     <li>Request: A protocol specific request to send.</li>
 *     <li>Response: A protocol specific response from a service.</li>
 *     <li>Error: An error encountered while sending or receiving data.</li>
 *     <li>Result: Either a successful output or error.</li>
 *     <li>Execution: is one end-to-end invocation against a client.</li>
 *     <li>Attempt: attempt at performing an execution. By default, executions are retried multiple times based on the
 *     client's retry strategy.</li>
 *     <li>Hook: a single method on the interceptor, allowing injection of code into a specific part of the client's
 *     request execution pipeline. Hooks are either "read" hooks, which make it possible to read in-flight request or
 *     response messages, or "read/write" hooks, which make it possible to modify in-flight request, response, input,
 *     output, or errors.</li>
 * </ul>
 *
 * <p>Interceptors in a read hook chain run in registration order with the same hook input. If a read
 * hook throws a runtime exception, the chain invokes the remaining interceptors before propagating the
 * last exception thrown. Earlier exceptions from the same chain are suppressed or logged if the last
 * exception disables suppression.
 */
public interface ClientInterceptor {

    /**
     * An interceptor that does nothing.
     */
    ClientInterceptor NOOP = new ClientInterceptor() {};

    /**
     * Combines multiple interceptors into a single interceptor.
     *
     * @param interceptors Interceptors to combine.
     * @return the combined interceptors.
     */
    static ClientInterceptor chain(List<ClientInterceptor> interceptors) {
        return switch (interceptors.size()) {
            case 0 -> NOOP;
            case 1 -> interceptors.get(0);
            default -> new ClientInterceptorChain(interceptors);
        };
    }

    /**
     * The first hook called before executing a call, allowing modification of the {@link ClientConfig} used
     * with the call.
     *
     * <p>Use {@link ClientConfig#withRequestOverride(RequestOverrideConfig)} to modify the given config.
     *
     * @param hook Hook data.
     * @return the updated ClientConfig, or the ClientConfig given to the hook.
     */
    default ClientConfig modifyBeforeCall(CallHook<?, ?> hook) {
        return hook.config();
    }

    /**
     * Returns true if this interceptor wraps the call via {@link #interceptCall(InputHook, NextCall)}.
     *
     * <p>The chain only folds interceptors where this returns true; non-wrapping interceptors pay no
     * per-call cost for the wrap path. Override and return true to opt in.
     *
     * @return whether this interceptor wraps calls.
     */
    default boolean interceptCalls() {
        return false;
    }

    /**
     * Wraps the entire call. Runs after {@code modifyBeforeCall} and outside the retry loop. Override
     * (and return {@code true} from {@link #interceptCalls()}) to short-circuit, hedge, time, fall back,
     * or otherwise control how the call executes.
     *
     * <p>Composes by nesting: the first interceptor registered is the outermost wrapper, unlike the
     * read/modify hooks on this interface which iterate.
     *
     * <p>To re-enter the client from within {@code interceptCall} (for example, to retry under
     * different credentials), read {@link ClientContext#CLIENT} from {@code hook.context()} and cast
     * to the concrete client type.
     *
     * @param hook the input hook for the call.
     * @param next invoker to delegate to.
     * @param <I> the input type.
     * @param <O> the output type.
     * @return the operation output.
     */
    default <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
            InputHook<I, O> hook,
            NextCall<I, O> next
    ) {
        return next.invoke(hook);
    }

    /**
     * Invokes the next step in the {@link #interceptCall(InputHook, NextCall)} chain.
     *
     * @param <I> the input type.
     * @param <O> the output type.
     */
    @FunctionalInterface
    interface NextCall<I extends SerializableStruct, O extends SerializableStruct> {
        /**
         * Invokes the next interceptor or the call itself.
         *
         * @param hook the (possibly substituted) input hook to invoke with.
         * @return the operation output.
         */
        O invoke(InputHook<I, O> hook);
    }

    /**
     * A hook called at the start of an execution, before the client does anything else.
     *
     * <p>When: This will ALWAYS be called once per execution. The duration between invocation of this hook and
     * {@link #readAfterExecution} is very close to the full duration of the execution.
     *
     * <p>Errors raised by this hook will be stored until all interceptors have had their {@code readBeforeExecution}
     * invoked. Other hooks will then be skipped, and execution will jump to {@link #modifyBeforeCompletion}
     * with the raised error as the result value. If multiple {@code readBeforeExecution} methods raise errors,
     * the latest will be used.
     *
     * @param hook Hook data.
     */
    default void readBeforeExecution(InputHook<?, ?> hook) {}

    /**
     * A hook called before the input message is serialized into a transport message.
     *
     * <p>This method can modify and return a new request message.
     *
     * <p>When: This will ALWAYS be called once per execution, except when a failure occurs earlier in the request
     * pipeline.
     *
     * <p>Available Information: Input is ALWAYS available. This input may have been modified by earlier
     * {@code modifyBeforeSerialization} hooks, and may be modified further by later hooks. Other information is not
     * available.
     *
     * <p>Error Behavior: If a hook raises an error, execution will jump to {@link #modifyBeforeCompletion} with the
     * raised error as the {@code result}.
     *
     * <p>If attempting to modify a specific kind of input, use {@code instanceof} pattern matching with
     * {@link InputHook#asInputType}.
     *
     * @param hook Hook data.
     * @return the updated input.
     * @param <I> Input type.
     */
    default <I extends SerializableStruct> I modifyBeforeSerialization(InputHook<I, ?> hook) {
        return hook.input();
    }

    /**
     * A hook called before the input is serialized into a transport request.
     *
     * <p>When: This will ALWAYS be called once per execution, except when a failure occurs earlier in the request
     * pipeline. The duration between invocation of this hook and afterSerialization is very close to the amount of
     * time spent deserializing the request.
     *
     * <p>Available Information: input is ALWAYS available. Other information is not available.
     *
     * <p>Error Behavior: If a hook raises an error, execution will jump to {@link #modifyBeforeCompletion} with the
     * raised error as the {@code result}.
     *
     * @param hook Hook data.
     */
    default void readBeforeSerialization(InputHook<?, ?> hook) {}

    /**
     * A hook called after the input message is marshalled into a protocol-specific request.
     *
     * <p>When: This will ALWAYS be called once per execution, except when a failure occurs earlier in the request
     * pipeline. The duration between invocation of this hook and {@link #readBeforeSerialization} is very close to the
     * amount of time spent serializing the request.
     *
     * <p>Available Information: The input and protocol-specific request are ALWAYS available. Other information is not
     * available.
     *
     * <p>Error Behavior: If a hook raises an error, execution will jump to {@link #modifyBeforeCompletion} with the
     * raised error as the {@code result}.
     *
     * @param hook Hook data.
     */
    default void readAfterSerialization(RequestHook<?, ?, ?> hook) {}

    /**
     * A hook called before the retry loop is entered that can be used to modify and return a new request.
     *
     * <p>When: This will ALWAYS be called once per execution, except when a failure occurs earlier in the request
     * pipeline.
     *
     * <p>Available Information: The input and request are ALWAYS available. Other information is not available.
     *
     * <p>Error Behavior: If this hook raises an error, execution will jump to {@link #modifyBeforeCompletion} with
     * the raised error as the {@code result}.
     *
     * <p>If attempting to modify a specific kind of request, use {@code instanceof} pattern matching with
     * {@link RequestHook#asRequestType}.
     *
     * @param hook Hook data.
     * @return the updated protocol-specific request entry to send.
     * @param <RequestT> Protocol-specific request type.
     */
    default <RequestT> RequestT modifyBeforeRetryLoop(RequestHook<?, ?, RequestT> hook) {
        return hook.request();
    }

    /**
     * A hook called before each attempt at sending the transmission * request message to the service.
     *
     * <p>When: This will ALWAYS be called once per attempt, except when a
     * failure occurs earlier in the request pipeline. This method will be
     * called multiple times when retries occur.
     *
     * <p>Available Information: The input and request are ALWAYS available. Other information is not available.
     *
     * <p>Error Behavior: Errors raised by this hook will be stored until all interceptors have had their
     * {@code #readBeforeAttempt} invoked. Other hooks will then be skipped, and execution will jump to
     * {@link #modifyBeforeAttemptCompletion} with the raised error as the result. If multiple {@code beforeAttempt}
     * methods raise errors, the latest is used.
     *
     * @param hook Hook data.
     */
    default void readBeforeAttempt(RequestHook<?, ?, ?> hook) {}

    /**
     * A hook called before the request is signed; this method can modify and return a new request.
     *
     * <p>When: This is ALWAYS called once per attempt, except when a failure occurs earlier in the request pipeline.
     * This method may be called multiple times if retries occur.
     *
     * <p>Available Information: The input and request are ALWAYS available. The request may have been modified by
     * earlier {@code modifyBeforeSigning} hooks, and may be modified further by later hooks. Other information is not
     * available.
     *
     * <p>Error Behavior: If this hook raises an error, execution will jump to {@link #modifyBeforeAttemptCompletion}
     * with the raised error as the {@code result}.
     *
     * <p>If attempting to modify a specific kind of request, use {@code instanceof} pattern matching with
     * {@link RequestHook#asRequestType}.
     *
     * @param hook Hook data.
     * @return the protocol-specific request.
     * @param <RequestT> Protocol-specific request type.
     */
    default <RequestT> RequestT modifyBeforeSigning(RequestHook<?, ?, RequestT> hook) {
        return hook.request();
    }

    /**
     * A hook called before the transport request message is signed.
     *
     * <p>When: This is ALWAYS called once per attempt, except when a failure occurs earlier in the request pipeline.
     * This method may be called multiple times when retries occur. The duration between invocation of this hook and
     * {@link #readAfterSigning} is very close to the amount of time spent signing the request.
     *
     * <p>Available Information: The input and request are ALWAYS available.
     *
     * <p>Error Behavior: If this hook raises an error, execution will jump to {@link #modifyBeforeAttemptCompletion}
     * with the raised error as the {@code result}.
     *
     * @param hook Hook data.
     */
    default void readBeforeSigning(RequestHook<?, ?, ?> hook) {}

    /**
     * A hook called after the transport request message is signed.
     *
     * <p>When: This is ALWAYS called once per attempt, except when a failure occurs earlier in the request
     * pipeline. This method may be called multiple times when retries occur. The duration between invocation of this
     * hook and {@link #readBeforeSigning} is very close to the amount of time spent signing the request.
     *
     * <p>Available Information: The input and request are ALWAYS available. Other information is not available.
     *
     * <p>Error Behavior: If this hook raises an error, execution will jump to {@link #modifyBeforeAttemptCompletion}
     * with the raised error as the {@code result}.
     *
     * @param hook Hook data.
     */
    default void readAfterSigning(RequestHook<?, ?, ?> hook) {}

    /**
     * A hook called before the transport request message is sent to the service.
     *
     * <p>This method can modify and return a new protocol-specific request.
     *
     * <p>When: This is ALWAYS called at least once per attempt, except when a failure occurs earlier in the request
     * pipeline. This method may be called multiple times when retries occur.
     *
     * <p>Available Information: The input and request are always available. The request may have been modified by
     * earlier {@code modifyBeforeTransmit} hooks, and may be modified further by later hooks. Other information
     * is not available.
     *
     * <p>Error Behavior: If this hook raises an error, execution will jump to {@link #modifyBeforeAttemptCompletion}
     * with the raised error as the {@code result}.
     *
     * <p>If attempting to modify a specific kind of request, use {@code instanceof} pattern matching with
     * {@link RequestHook#asRequestType}.
     *
     * @param hook Hook data.
     * @return the protocol-specific request.
     * @param <RequestT> Protocol-specific request type.
     */
    default <RequestT> RequestT modifyBeforeTransmit(RequestHook<?, ?, RequestT> hook) {
        return hook.request();
    }

    /**
     * A hook called before the transport request message is sent to the * service.
     *
     * <p>When: This is ALWAYS called once per attempt, except when a failure occurs earlier in the request
     * pipeline. This method may be called multiple times when retries occur. The duration between invocation of this
     * hook and {@link #readAfterTransmit} is very close to the amount of time spent communicating with the service.
     * Depending on the protocol, the duration may not include the time spent reading the response data.
     *
     * <p>Available Information: The input and request are ALWAYS available. Other information is not available.
     *
     * <p>Error Behavior: If this hook raises an error, execution will jump to {@link #modifyBeforeAttemptCompletion}
     * with the raised error as the {@code result}.
     *
     * @param hook Hook data.
     */
    default void readBeforeTransmit(RequestHook<?, ?, ?> hook) {}

    /**
     * A hook called after the transport request message is sent to the service and a transport response message is
     * received.
     *
     * <p>When: This is ALWAYS called once per attempt, except when a failure occurs earlier in the request pipeline.
     * This method may be called multiple times when retries occur. The duration between invocation of this hook and
     * {@link #readBeforeTransmit} is very close to the amount of time spent communicating with the service.
     * Depending on the protocol, the duration may not include the time spent reading the response data.
     *
     * <p>Available Information: The input, request, and response are ALWAYS available. Other information is not
     * available.
     *
     * <p>Error Behavior: If this hook raises an error, execution will jump to {@link #modifyBeforeAttemptCompletion}
     * with the raised error as the {@code result}.
     *
     * @param hook Hook data.
     */
    default void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {}

    /**
     * A hook called before the response is deserialized.
     *
     * <p>This method can modify and return a new response.
     *
     * <p>When: This is ALWAYS called once per attempt, except when a failure occurs earlier in the request pipeline.
     * This method may be called multiple times when retries occur.
     *
     * <p>Available Information: The input, request, and response are ALWAYS available. The response may have been
     * modified by earlier {@code modifyBeforeDeserialization} hooks, and may be modified further by later hooks. Other
     * information is not available.
     *
     * <p>Error Behavior: If this hook raises an error, execution will jump to {@link #modifyBeforeAttemptCompletion}
     * with the raised error as the {@code result}.
     *
     * <p>If attempting to modify a specific kind of response, use {@code instanceof} pattern matching with
     * {@link ResponseHook#asResponseType}.
     *
     * @param hook Hook data.
     * @return the protocol-specific response.
     * @param <ResponseT> Protocol-specific response type.
     */
    default <ResponseT> ResponseT modifyBeforeDeserialization(ResponseHook<?, ?, ?, ResponseT> hook) {
        return hook.response();
    }

    /**
     * A hook called before the response is deserialized.
     *
     * <p>When: This is ALWAYS called once per attempt, except when a failure occurs earlier in the request pipeline.
     * This method may be called multiple times when retries occur. The duration between invocation of this hook and
     * {@link #readAfterDeserialization} is very close to the amount of time spent unmarshalling the service response.
     * Depending on the protocol and operation, the duration may include the time spent downloading the response data.
     *
     * <p>Available Information: The input, request, and response are ALWAYS available. Other information is not
     * available.
     *
     * <p>Error Behavior: If this hook raises an error, execution will jump to {@link #modifyBeforeAttemptCompletion}
     * with the raised error as the {@code result}.
     *
     * @param hook Hook data.
     */
    default void readBeforeDeserialization(ResponseHook<?, ?, ?, ?> hook) {}

    /**
     * A hook called after the transport response message is deserialized.
     *
     * <p>When: This hook is ALWAYS called once per attempt, except when a failure occurs earlier in the request
     * pipeline. The duration between invocation of this hook and {@link #readBeforeDeserialization} is very close to
     * the amount of time spent deserializing the service response. Depending on the protocol and operation, the
     * duration may include the time spent downloading the response data.
     *
     * <p>Available Information: The input, request, response, and result are always available.
     *
     * <p>Error Behavior: If this hook raises or returns an error, execution will jump to
     * {@link #modifyBeforeAttemptCompletion} with the raised error as the result.
     *
     * @param hook Hook data.
     * @param error Error to be thrown, present.
     */
    default void readAfterDeserialization(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {}

    /**
     * A hook called when an attempt is completed. This method can modify and return a new output or error matching
     * the currently executing operation.
     *
     * <p>When: This hook is ALWAYS called once per attempt, except when a failure occurs before
     * {@link #readBeforeAttempt}. This method may be called multiple times when retries occur.
     *
     * <p>Available Information: The input, request, response, and result are ALWAYS available.
     *
     * <p>Error Behavior: If this hook raises or returns an exception, execution will jump to {@link #readAfterAttempt}
     * with the error as the result.
     *
     * <p>If attempting to modify a specific kind of output, use {@code instanceof} pattern matching with
     * {@link OutputHook#asOutputType}.
     *
     * @param hook Hook data.
     * @param error Error to be thrown, present.
     * @return Updated or forwarded output.
     * @throws RuntimeException on error or to forward the given {@code error}.
     * @param <O> Output type.
     */
    default <O extends SerializableStruct> O modifyBeforeAttemptCompletion(
            OutputHook<?, O, ?, ?> hook,
            RuntimeException error
    ) {
        return hook.forward(error);
    }

    /**
     * A hook called when an attempt is completed.
     *
     * <p>When: This will ALWAYS be called once per attempt, as long as beforeAttempt has been executed.
     *
     * <p>Available Information: The input, request, and result are ALWAYS available. The response is available if a
     * response was received by the service for this attempt.
     *
     * <p>Error Behavior: Errors raised by or returned by this hook are stored until all interceptors have had their
     * {@code readAfterAttempt} invoked. If multiple {@code readAfterAttempt} methods raise errors, the latest
     * is used. If the retry strategy determines that the response is
     * retryable, execution will then jump to {@link #readBeforeAttempt}. Otherwise, execution will jump to
     * {@link #modifyBeforeCompletion}.
     *
     * @param hook Hook data.
     * @param error Error to be thrown, present.
     */
    default void readAfterAttempt(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {}

    /**
     * A hook called when an execution is completed.
     *
     * <p>This method can modify and return a new output or error matching the currently executing operation.
     *
     * <p>When: This will ALWAYS be called once per execution.
     *
     * <p>Available Information: The input and result are ALWAYS available. The request and response are available
     * if the execution proceeded far enough for them to be generated.
     *
     * <p>Error Behavior: If this hook raises or returns an error, execution will jump to {@link #readAfterExecution}
     * with the raised error as the result.
     *
     * <p>If attempting to modify a specific kind of output, use {@code instanceof} pattern matching with
     * {@link OutputHook#asOutputType}.
     *
     * @param hook Hook data.
     * @param error Error to be thrown, present.
     * @return Updated or forwarded output.
     * @throws RuntimeException on error or to forward the given {@code error}.
     * @param <O> Output type.
     */
    default <O extends SerializableStruct> O modifyBeforeCompletion(
            OutputHook<?, O, ?, ?> hook,
            RuntimeException error
    ) {
        return hook.forward(error);
    }

    /**
     * A hook called when an execution is completed.
     *
     * <p>When: This is ALWAYS called once per execution. The duration * between invocation of this hook and
     * beforeExecution is very close to the full duration of the execution.
     *
     * <p>Available Information: The input and result are ALWAYS available. The request and response are available if
     * the execution proceeded far enough for them to be generated.
     *
     * <p>Error Behavior: Errors raised by or returned by this hook will be stored until all interceptors have had
     * their {@code readAfterExecution} hook invoked. The error will then be treated as the result to the caller.
     * If multiple {@code readAfterExecution} methods raise an error, the latest is used.
     *
     * @param hook Hook data.
     * @param error Error to be thrown, present.
     */
    default void readAfterExecution(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {}
}
