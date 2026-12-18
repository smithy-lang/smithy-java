/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.core;

import java.time.Duration;
import java.util.HashSet;
import java.util.Objects;
import java.util.StringJoiner;
import software.amazon.smithy.java.auth.api.SignResult;
import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.java.auth.api.identity.IdentityResolver;
import software.amazon.smithy.java.auth.api.identity.IdentityResolvers;
import software.amazon.smithy.java.auth.api.identity.IdentityResult;
import software.amazon.smithy.java.client.core.auth.scheme.AuthScheme;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeOption;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeResolver;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeResolverParams;
import software.amazon.smithy.java.client.core.interceptors.ClientInterceptor;
import software.amazon.smithy.java.client.core.interceptors.InputHook;
import software.amazon.smithy.java.client.core.interceptors.OutputHook;
import software.amazon.smithy.java.client.core.interceptors.RequestHook;
import software.amazon.smithy.java.client.core.interceptors.ResponseHook;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.error.CallException;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.event.Frame;
import software.amazon.smithy.java.core.serde.event.FrameProcessor;
import software.amazon.smithy.java.endpoints.Endpoint;
import software.amazon.smithy.java.endpoints.EndpointAuthScheme;
import software.amazon.smithy.java.endpoints.EndpointResolverParams;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.datastream.PooledDataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.retries.api.AcquireInitialTokenRequest;
import software.amazon.smithy.java.retries.api.AcquireInitialTokenResponse;
import software.amazon.smithy.java.retries.api.RecordSuccessRequest;
import software.amazon.smithy.java.retries.api.RefreshRetryTokenRequest;
import software.amazon.smithy.java.retries.api.RefreshRetryTokenResponse;
import software.amazon.smithy.java.retries.api.RetryInfo;
import software.amazon.smithy.java.retries.api.RetryToken;
import software.amazon.smithy.java.retries.api.TokenAcquisitionFailedException;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Handles sending a {@link ClientCall} using a {@link ClientProtocol} and {@link ClientTransport}.
 *
 * <p>This class manages calling interceptors registered with the call.
 *
 * @param <RequestT>
 * @param <ResponseT>
 */
final class ClientPipeline<RequestT, ResponseT> {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(ClientPipeline.class);
    private static final SmithyUri UNRESOLVED = SmithyUri.of(null, null, -1, "/", null);

    private final ClientProtocol<RequestT, ResponseT> protocol;
    private final ClientTransport<RequestT, ResponseT> transport;
    private final MessageExchange<RequestT, ResponseT> exchange;

    /**
     * @param protocol  Protocol used to serialize requests and deserialize responses.
     * @param transport Transport used to send requests and return responses.
     */
    ClientPipeline(ClientProtocol<RequestT, ResponseT> protocol, ClientTransport<RequestT, ResponseT> transport) {
        this.protocol = Objects.requireNonNull(protocol);
        this.transport = Objects.requireNonNull(transport);
        this.exchange = protocol.messageExchange();
    }

    /**
     * Attempt to create a ClientTransport from the given protocol and transport.
     *
     * @param protocol  Protocol used to serialize requests and deserialize responses.
     * @param transport Transport used to send requests and return responses.
     * @throws IllegalStateException if the protocol and transport are incompatible.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    static <RequestT, ResponseT> ClientPipeline<RequestT, ResponseT> of(
            ClientProtocol<?, ?> protocol,
            ClientTransport<?, ?> transport
    ) {
        validateProtocolAndTransport(protocol, transport);
        return new ClientPipeline(protocol, transport);
    }

    /**
     * Ensures that the given protocol and transport are compatible by comparing their {@link MessageExchange} class
     * for instance equality.
     *
     * @param protocol  Protocol to check.
     * @param transport Transport to check.
     * @throws IllegalStateException if the protocol and transport use different request or response classes.
     */
    static void validateProtocolAndTransport(ClientProtocol<?, ?> protocol, ClientTransport<?, ?> transport) {
        if (!protocol.messageExchange().equals(transport.messageExchange())) {
            throw new IllegalStateException(
                    "Protocol MessageExchange, " + protocol.messageExchange().getClass().getName() + ", does not match "
                            + "transport MessageExchange: " + transport.messageExchange().getClass().getName());
        }
    }

    <I extends SerializableStruct, O extends SerializableStruct> O send(ClientCall<I, O> call) {
        var input = call.input;

        // Always start the attempt count at 1.
        call.context.put(CallContext.RETRY_ATTEMPT, call.attemptCount);

        // Set up a new feature IDs list.
        call.context.put(CallContext.FEATURE_IDS, new HashSet<>());

        RequestT request = null;
        // Interceptors can replace the request body. Keep the original lease until all attempts complete.
        // Keep the lease local because concurrent calls can share a context.
        PooledDataStream pooledBody = null;
        try {
            RequestHook<I, O, RequestT> requestHook;
            try {
                // 2. Interceptors: Invoke ReadBeforeExecution.
                var inputHook = new InputHook<>(call.operation, call.context, input);
                call.interceptor.readBeforeExecution(inputHook);

                // 3. Interceptors: Invoke ModifyBeforeSerialization.
                input = call.interceptor.modifyBeforeSerialization(inputHook);
                inputHook = inputHook.withInput(input);

                // 4. Interceptors: Invoke ReadBeforeSerialization.
                call.interceptor.readBeforeSerialization(inputHook);

                // 5. Serialize the input message into a protocol request message.
                //    Use the UNRESOLVED URI of "/" for now, and resolve the actual endpoint later.
                request = protocol.createRequest(call.operation, input, call.context, UNRESOLVED);
                pooledBody = protocol.pooledRequestBody(request);
                requestHook = new RequestHook<>(call.operation, call.context, input, request);

                // 6. Interceptors: Invoke ReadAfterSerialization.
                call.interceptor.readAfterSerialization(requestHook);

                // 7. Interceptors: Invoke ModifyBeforeRetryLoop.
                requestHook = requestHook.withRequest(call.interceptor.modifyBeforeRetryLoop(requestHook));
            } catch (RuntimeException e) {
                // An error in steps 2-7 skips the retry loop and jumps to ModifyBeforeCompletion.
                var outputHook = new OutputHook<I, O, RequestT, ResponseT>(
                        call.operation,
                        call.context,
                        input,
                        request,
                        null,
                        null);
                return completeExecution(outputHook, e, call.interceptor);
            }

            return acquireRetryToken(call, requestHook);
        } finally {
            releasePooledRequestBody(pooledBody);
        }
    }

    private static void releasePooledRequestBody(PooledDataStream pooled) {
        if (pooled != null) {
            try {
                pooled.release();
            } catch (RuntimeException e) {
                // A failure to recycle memory must not change the call's result.
                LOGGER.debug("Failed to release pooled request body", e);
            }
        }
    }

    private <I extends SerializableStruct, O extends SerializableStruct> O acquireRetryToken(
            ClientCall<I, O> call,
            RequestHook<I, O, RequestT> requestHook
    ) {
        // 8. RetryStrategy: Invoke AcquireRetryToken.
        //    Can potentially short-circuit the request.
        AcquireInitialTokenResponse result;
        try {
            result = call.retryStrategy.acquireInitialToken(new AcquireInitialTokenRequest(call.retryScope));
        } catch (RuntimeException e) {
            // Execution has started, so the execution completion hooks still run once. No attempt was made.
            var outputHook = new OutputHook<I, O, RequestT, ResponseT>(
                    call.operation,
                    call.context,
                    requestHook.input(),
                    requestHook.request(),
                    null,
                    null);
            return completeExecution(outputHook, e, call.interceptor);
        }
        call.setRetryToken(result.token());
        // Delay if the initial request is pre-emptively throttled.
        if (result.delay().toMillis() > 0) {
            sleep(result.delay());
        }
        return doSendOrRetry(call, requestHook);
    }

    private <I extends SerializableStruct, O extends SerializableStruct> O doSendOrRetry(
            ClientCall<I, O> call,
            RequestHook<I, O, RequestT> requestHook
    ) {
        // A retry starts again from this request. It is unmodifiable, so a hook, the signer or the protocol that
        // changes it makes a copy first, and an attempt that changes nothing copies nothing.
        var attemptRequest = exchange.unmodifiableRequest(requestHook.request());
        var request = attemptRequest;
        // Build the hook directly: withRequest keeps the old request when the two are equal.
        requestHook = new RequestHook<>(call.operation, call.context, requestHook.input(), attemptRequest);
        call.context.put(CallContext.RESPONSE_ERROR_CODE, null);

        RequestHook<I, O, RequestT> finalHook;
        ResolvedScheme<?, RequestT> resolvedAuthScheme;
        try {
            // 8.a. Interceptors: Invoke ReadBeforeAttempt.
            call.interceptor.readBeforeAttempt(requestHook);

            // 8.b. Resolve auth scheme, sign, etc.
            request = call.interceptor.modifyBeforeSigning(requestHook);
            finalHook = requestHook.withRequest(request);

            // 8.h. Interceptors: Invoke ReadBeforeSigning.
            call.interceptor.readBeforeSigning(finalHook);

            resolvedAuthScheme = resolveAuthScheme(call, request);
        } catch (RuntimeException e) {
            return failAttempt(call, attemptRequest, request, e);
        }
        return afterIdentity(call, attemptRequest, finalHook, resolvedAuthScheme.identity(), resolvedAuthScheme);
    }

    /**
     * Completes an attempt that failed before a response was received. The retry strategy decides whether the
     * error is retryable.
     *
     * @param attemptRequest Request the attempt started with, used to start a retry.
     * @param request        Request passed to the completion hooks.
     */
    private <I extends SerializableStruct, O extends SerializableStruct> O failAttempt(
            ClientCall<I, O> call,
            RequestT attemptRequest,
            RequestT request,
            RuntimeException error
    ) {
        var outputHook = new OutputHook<I, O, RequestT, ResponseT>(
                call.operation,
                call.context,
                call.input,
                request,
                null,
                null);
        return completeAttempt(call, attemptRequest, outputHook, error, call.interceptor, null, null);
    }

    private <I extends SerializableStruct, O extends SerializableStruct> O afterIdentity(
            ClientCall<I, O> call,
            RequestT attemptRequest,
            RequestHook<I, O, RequestT> requestHook,
            IdentityResult<?> identityResult,
            ResolvedScheme<?, RequestT> resolvedAuthScheme
    ) {
        // The latest request, passed to the completion hooks if this attempt fails.
        RequestT req = requestHook.request();
        try {
            // This throws if no identity was found.
            var identity = identityResult.unwrap();
            call.context.put(CallContext.IDENTITY, identity);
            call.context.put(CallContext.IDENTITY_RESOLVER, resolvedAuthScheme.identityResolver());

            Endpoint endpoint = resolveEndpoint(call);
            call.context.put(CallContext.ENDPOINT, endpoint);

            // Augment or swap the resolved auth scheme based on the endpoint's authSchemes property.
            resolvedAuthScheme = applyEndpointAuthSchemeOverrides(
                    call,
                    endpoint,
                    requestHook.request(),
                    resolvedAuthScheme);
            call.context.put(CallContext.IDENTITY, resolvedAuthScheme.identity().unwrap());
            call.context.put(CallContext.IDENTITY_RESOLVER, resolvedAuthScheme.identityResolver());

            req = protocol.setServiceEndpoint(requestHook.request(), endpoint);
            var signResult = resolvedAuthScheme.sign(req);
            req = signResult.signedRequest();
            if (call.eventStreamWriter != null) {
                var eventSigner = resolvedAuthScheme.eventSigner(signResult);
                call.eventStreamWriter.addFrameProcessor(eventSigner);
                // Activation consumes the writer's encoder setup and lets events flow, so this call can no
                // longer be retried once it begins.
                call.eventStreamActivated = true;
                call.eventStreamWriter.activate();
            }

            var updatedHook = requestHook.withRequest(req);
            call.interceptor.readAfterSigning(updatedHook);
            req = call.interceptor.modifyBeforeTransmit(updatedHook);

            // Track the used idempotency token, if any.
            setIdemTokenValue(call.operation, call.context, call.input);
            call.interceptor.readBeforeTransmit(updatedHook.withRequest(req));
        } catch (RuntimeException e) {
            return failAttempt(call, attemptRequest, req, e);
        }

        ResponseT response;
        try {
            response = transport.send(call.context, req);
        } catch (Exception e) {
            // A transport failure has no response to deserialize, but the attempt still completes: attempt and
            // execution completion hooks run, and the retry strategy decides whether to retry.
            // In case the transport doesn't do the remapping, do that here now.
            return failAttempt(call, attemptRequest, req, ClientTransport.remapExceptions(e));
        }

        return deserialize(call, attemptRequest, req, response, call.interceptor);
    }

    private static void setIdemTokenValue(ApiOperation<?, ?> operation, Context context, SerializableStruct input) {
        var tokenMember = operation.idempotencyTokenMember();
        if (tokenMember != null) {
            String value = input.getMemberValue(tokenMember);
            if (value != null) {
                context.put(CallContext.IDEMPOTENCY_TOKEN, value);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private <I extends SerializableStruct, O extends SerializableStruct> ResolvedScheme<?, RequestT> resolveAuthScheme(
            ClientCall<I, O> call,
            RequestT request
    ) {
        var params = AuthSchemeResolverParams.builder()
                .protocolId(protocol.id())
                .operation(call.operation)
                .context(Context.unmodifiableView(call.context))
                .build();
        var authSchemeOptions = call.authSchemeResolver.resolveAuthScheme(params);

        // Determine if the auth scheme option is actually supported.
        for (var authSchemeOption : authSchemeOptions) {
            AuthScheme<?, ?> authScheme = call.supportedAuthSchemes.get(authSchemeOption.schemeId());
            if (authScheme != null && authScheme.requestClass().isAssignableFrom(request.getClass())) {
                AuthScheme<RequestT, ?> castAuthScheme = (AuthScheme<RequestT, ?>) authScheme;
                var resolved = createResolvedSchema(
                        call.identityResolvers,
                        call.context,
                        castAuthScheme,
                        authSchemeOption);
                if (resolved != null) {
                    return resolved;
                }
            }
        }

        var options = new StringJoiner(", ", "[", "]");
        for (var authSchemeOption : authSchemeOptions) {
            options.add(authSchemeOption.schemeId().toString());
        }
        throw new CallException(
                "No auth scheme could be resolved for operation " + call.operation.schema().id()
                        + "; protocol=" + protocol.id()
                        + "; requestClass=" + request.getClass()
                        + "; auth scheme options=" + options);
    }

    private <IdentityT extends Identity> ResolvedScheme<IdentityT, RequestT> createResolvedSchema(
            IdentityResolvers identityResolvers,
            Context context,
            AuthScheme<RequestT, IdentityT> authScheme,
            AuthSchemeOption option
    ) {
        var identityResolver = authScheme.identityResolver(identityResolvers);
        if (identityResolver == null) {
            return null;
        }
        var identityProperties = withOverrides(
                authScheme.getIdentityProperties(context),
                option.identityPropertyOverrides());
        var signerProperties = withOverrides(
                authScheme.getSignerProperties(context),
                option.signerPropertyOverrides());
        return new ResolvedScheme<>(
                signerProperties,
                authScheme,
                identityResolver,
                identityResolver.resolveIdentity(identityProperties));
    }

    private static Context withOverrides(Context base, Context overrides) {
        return overrides == Context.empty() ? base : base.merge(overrides);
    }

    private record ResolvedScheme<IdentityT extends Identity, RequestT>(
            Context signerProperties,
            AuthScheme<RequestT, IdentityT> authScheme,
            IdentityResolver<IdentityT> identityResolver,
            IdentityResult<IdentityT> identity) {
        public SignResult<RequestT> sign(RequestT request) {
            // Throws when no identity is found.
            var resolvedIdentity = identity.unwrap();
            try (var signer = authScheme.signer()) {
                return signer.sign(request, resolvedIdentity, signerProperties);
            }
        }

        public FrameProcessor<Frame<?>> eventSigner(SignResult<RequestT> result) {
            var resolvedIdentity = identity.unwrap();
            return authScheme.eventSigner(resolvedIdentity, signerProperties, result.signature());
        }
    }

    private <I extends SerializableStruct, O extends SerializableStruct> Endpoint resolveEndpoint(
            ClientCall<I, O> call
    ) {
        var request = EndpointResolverParams.builder()
                .operation(call.operation)
                .inputValue(call.input)
                .context(Context.unmodifiableView(call.context))
                .build();
        return call.endpointResolver.resolveEndpoint(request);
    }

    /**
     * Apply the {@code authSchemes} property emitted by an Endpoints 2.0 rule set:
     *
     * <ul>
     *     <li>If no {@code authSchemes} entries are emitted, keep the resolver-chosen scheme.</li>
     *     <li>Iterate emitted entries; pick the first one whose ID is in {@code supportedAuthSchemes}
     *         and whose request type is compatible with the serialized request.</li>
     *     <li>If that entry matches the resolver-chosen scheme, merge its property overrides onto
     *         the existing signer Context (no re-resolution).</li>
     *     <li>If it differs, swap to the new scheme: re-resolve identity for it, then apply the
     *         property overrides to its signer properties.</li>
     *     <li>If no emitted entry is supported, throw {@link CallException}.</li>
     * </ul>
     *
     * <p>This is a deprecated compat path kept alive for the four services that depend on it
     * (s3, ses, eventbridge, cloudfront-keyvaluestore). New services should use a custom
     * {@link AuthSchemeResolver} instead of stuffing scheme selection into endpoint rules.
     */
    @SuppressWarnings("unchecked")
    private <I extends SerializableStruct,
            O extends SerializableStruct> ResolvedScheme<?, RequestT> applyEndpointAuthSchemeOverrides(
                    ClientCall<I, O> call,
                    Endpoint endpoint,
                    RequestT request,
                    ResolvedScheme<?, RequestT> resolvedScheme
            ) {
        var endpointAuthSchemes = endpoint.authSchemes();
        if (endpointAuthSchemes.isEmpty()) {
            return resolvedScheme;
        }

        var resolvedSchemeId = resolvedScheme.authScheme().schemeId().toString();
        for (var endpointAuthScheme : endpointAuthSchemes) {
            String endpointSchemeId = endpointAuthScheme.authSchemeId();
            if (resolvedSchemeId.equals(endpointSchemeId)) {
                return mergeOverrides(resolvedScheme, endpointAuthScheme);
            }

            // Endpoint asked for a different scheme. If the client supports it for this request type, swap.
            ShapeId targetId = ShapeId.from(endpointSchemeId);
            AuthScheme<?, ?> swapped = call.supportedAuthSchemes.get(targetId);
            if (swapped == null || !swapped.requestClass().isAssignableFrom(request.getClass())) {
                continue;
            }
            AuthScheme<RequestT, ?> targetScheme = (AuthScheme<RequestT, ?>) swapped;
            var swappedScheme = createResolvedSchema(
                    call.identityResolvers,
                    call.context,
                    targetScheme,
                    new AuthSchemeOption(targetId));
            if (swappedScheme != null) {
                return mergeOverrides(swappedScheme, endpointAuthScheme);
            }
        }

        var options = new StringJoiner(", ", "[", "]");
        for (var endpointAuthScheme : endpointAuthSchemes) {
            options.add(endpointAuthScheme.authSchemeId());
        }
        throw new CallException(
                "UnsupportedOperationException: This operation requested one of " + options
                        + " from endpoint resolution, but the client only supports "
                        + call.supportedAuthSchemes.keySet());
    }

    @SuppressWarnings("unchecked")
    private <IdentityT extends Identity> ResolvedScheme<IdentityT, RequestT> mergeOverrides(
            ResolvedScheme<IdentityT, RequestT> resolvedScheme,
            EndpointAuthScheme endpointAuthScheme
    ) {
        var overrides = endpointAuthScheme.properties();
        if (overrides.isEmpty()) {
            return resolvedScheme;
        }
        var merged = Context.create();
        resolvedScheme.signerProperties().copyTo(merged);
        for (var key : overrides) {
            merged.put((Context.Key<Object>) key, endpointAuthScheme.property(key));
        }
        return new ResolvedScheme<>(
                merged,
                resolvedScheme.authScheme(),
                resolvedScheme.identityResolver(),
                resolvedScheme.identity());
    }

    private <I extends SerializableStruct, O extends SerializableStruct> O deserialize(
            ClientCall<I, O> call,
            RequestT attemptRequest,
            RequestT request,
            ResponseT response,
            ClientInterceptor interceptor
    ) {
        var input = call.input;
        LOGGER.trace("Deserializing response with {} for {}:{}", protocol.getClass(), request, response);

        Context context = call.context;
        var responseHook = new ResponseHook<>(call.operation, context, input, request, response);

        var transportBody = exchange.responseBody(response);
        ResponseT modifiedResponse = response;
        try {
            interceptor.readAfterTransmit(responseHook);

            modifiedResponse = interceptor.modifyBeforeDeserialization(responseHook);
            if (modifiedResponse != response) {
                responseHook = new ResponseHook<>(call.operation, context, input, request, modifiedResponse);
            }

            interceptor.readBeforeDeserialization(responseHook);
        } catch (RuntimeException e) {
            var outputHook = new OutputHook<I, O, RequestT, ResponseT>(
                    call.operation,
                    context,
                    input,
                    request,
                    modifiedResponse,
                    null);
            return completeAttempt(call,
                    attemptRequest,
                    outputHook,
                    e,
                    interceptor,
                    transportBody,
                    exchange.responseBody(modifiedResponse));
        }

        O shape = null;
        RuntimeException error = null;

        try {
            shape = protocol.deserializeResponse(call.operation, context, call.typeRegistry, request, modifiedResponse);
        } catch (RuntimeException e) {
            error = e;
        }

        var outputHook = new OutputHook<>(call.operation, context, input, request, response, shape);

        try {
            interceptor.readAfterDeserialization(outputHook, error);
        } catch (RuntimeException e) {
            error = swapError("readAfterDeserialization", error, e);
        }

        return completeAttempt(call, attemptRequest, outputHook, error, interceptor, null, null);
    }

    /**
     * Completes an attempt, whether it produced a response or failed in the transport, then either retries or
     * completes the execution.
     *
     * @param attemptRequest Request the attempt started with, used to start a retry.
     */
    private <I extends SerializableStruct, O extends SerializableStruct> O completeAttempt(
            ClientCall<I, O> call,
            RequestT attemptRequest,
            OutputHook<I, O, RequestT, ResponseT> outputHook,
            RuntimeException error,
            ClientInterceptor interceptor,
            DataStream abandonedBody,
            DataStream replacementBody
    ) {
        try {
            O shape;
            try {
                shape = interceptor.modifyBeforeAttemptCompletion(outputHook, error);
                outputHook = outputHook.withOutput(shape);
                // The expectation is that errors are re-thrown by hooks, or else they are disassociated.
                error = null;
            } catch (RuntimeException e) {
                error = swapError("modifyBeforeAttemptCompletion", error, e);
            }

            try {
                interceptor.readAfterAttempt(outputHook, error);
            } catch (RuntimeException e) {
                error = swapError("readAfterAttempt", error, e);
            }

            // 9.a If error is a retryable failure:
            if (error != null && !call.isRetryDisallowed() && exchange.isRequestBodyAvailable(attemptRequest)) {
                RefreshRetryTokenResponse acquireResult = null;
                try {
                    var suggestedDelay = (error instanceof RetryInfo i) ? i.retryAfter() : null;
                    var acquireRequest = new RefreshRetryTokenRequest(call.retryToken, error, suggestedDelay);
                    acquireResult = call.retryStrategy.refreshRetryToken(acquireRequest);
                } catch (TokenAcquisitionFailedException tafe) {
                    // 9.b If InterceptorContext.response() is an unretryable failure, continue to step 10.
                    // For long-polling operations, backoff before returning.
                    if (tafe.delay() != null && !tafe.delay().isZero()) {
                        sleep(tafe.delay());
                    }
                    LOGGER.debug("Cannot acquire a retry token: {}", tafe);
                }
                if (acquireResult != null) {
                    // If it's retryable, keep retrying and jump to step 8a. The retry completes the execution itself,
                    // so nothing it throws is caught here.
                    closeResponseBodies(abandonedBody, replacementBody);
                    abandonedBody = null;
                    replacementBody = null;
                    return retry(call, attemptRequest, acquireResult.token(), acquireResult.delay());
                }
            }

            // Clear out the retry token.
            var token = call.retryToken;
            call.setRetryToken(null);

            // 9.c.i If successful: RetryStrategy: Invoke RecordSuccess.
            if (error == null) {
                try {
                    call.retryStrategy.recordSuccess(new RecordSuccessRequest(token));
                } catch (RuntimeException e) {
                    error = e;
                }
            }

            return completeExecution(outputHook, error, interceptor);
        } finally {
            closeResponseBodies(abandonedBody, replacementBody);
        }
    }

    private static void closeResponseBodies(DataStream original, DataStream replacement) {
        closeResponseBody(original);
        if (replacement != original) {
            closeResponseBody(replacement);
        }
    }

    private static void closeResponseBody(DataStream body) {
        if (body != null) {
            try {
                body.close();
            } catch (RuntimeException e) {
                LOGGER.debug("Failed to close abandoned response body", e);
            }
        }
    }

    /**
     * Runs the execution completion hooks, then returns the output or throws the error.
     */
    private <I extends SerializableStruct, O extends SerializableStruct> O completeExecution(
            OutputHook<I, O, RequestT, ResponseT> outputHook,
            RuntimeException error,
            ClientInterceptor interceptor
    ) {
        O shape;
        // 10. Interceptors: Invoke ModifyBeforeCompletion. (End of retry loop).
        try {
            shape = interceptor.modifyBeforeCompletion(outputHook, error);
            outputHook = outputHook.withOutput(shape);
            error = null;
        } catch (RuntimeException e) {
            error = swapError("modifyBeforeCompletion", error, e);
        }

        // TODO: 11. TraceProbe: Invoke DispatchEvents.

        // 12. Interceptors: Invoke ReadAfterExecution.
        try {
            interceptor.readAfterExecution(outputHook, error);
        } catch (RuntimeException e) {
            error = swapError("readAfterExecution", error, e);
        }

        if (error != null) {
            throw error;
        }

        return outputHook.output();
    }

    private static RuntimeException swapError(String hook, RuntimeException oldE, RuntimeException newE) {
        if (oldE != null && oldE != newE) {
            LOGGER.trace("Replacing error after {}: {}", hook, newE.getClass().getName(), newE.getMessage());
        }
        return newE;
    }

    private <I extends SerializableStruct, O extends SerializableStruct> O retry(
            ClientCall<I, O> call,
            RequestT request,
            RetryToken retryToken,
            Duration after
    ) {
        // Associate the retry token with the call.
        call.setRetryToken(retryToken);
        // Adjust the current retry count on the context (e.g., protocols can use this to add retry headers).
        call.context.put(CallContext.RETRY_ATTEMPT, ++call.attemptCount);

        var requestHook = new RequestHook<>(call.operation, call.context, call.input, request);

        if (after.toMillis() > 0) {
            sleep(after);
        }

        return doSendOrRetry(call, requestHook);
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while waiting for retry delay", e);
        }
    }
}
