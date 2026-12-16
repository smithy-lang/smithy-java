/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.core;

import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.error.CallException;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.Codec;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.java.endpoints.Endpoint;
import software.amazon.smithy.java.io.datastream.PooledDataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Handles request and response serialization.
 *
 * @param <RequestT> Request type to create.
 * @param <ResponseT> Response type to create.
 */
public interface ClientProtocol<RequestT, ResponseT> {
    /**
     * Get the ID of the protocol (e.g., aws.protocols#restJson1).
     *
     * @return the protocol ID.
     */
    ShapeId id();

    /**
     * Get the {@link Codec} used for serializing and deserializing the payloads of requests and responses.
     *
     * @return the payload codec of the protocol, or null if the protocol has no payload codec.
     */
    Codec payloadCodec();

    /**
     * Get the message exchange.
     *
     * @return the message exchange.
     */
    MessageExchange<RequestT, ResponseT> messageExchange();

    /**
     * Creates the underlying transport request.
     *
     * @param operation Operation to create request for.
     * @param input     Input shape for the request.
     * @param context   Context for the request.
     * @param endpoint  Where to send the request.
     * @return Returns the request to send.
     */
    <I extends SerializableStruct, O extends SerializableStruct> RequestT createRequest(
            ApiOperation<I, O> operation,
            I input,
            Context context,
            SmithyUri endpoint
    );

    /**
     * Updates the underlying transport request to use the service endpoint.
     *
     * <p>The service endpoint should be considered the root of the endpoint, and any existing endpoint information
     * on the request should be combined with the service endpoint. The actual behavior of how the endpoint is
     * combined is protocol-specific. For example, with HTTP protocols, any path found on the request
     * should be concatenated to the end of the service endpoint's path, if any.
     *
     * @param request  Request to update.
     * @param endpoint Where to send the request.
     * @return Returns the request to send.
     */
    RequestT setServiceEndpoint(RequestT request, Endpoint endpoint);

    /**
     * Returns the request's pooled body, or null if the body is not pooled.
     *
     * <p>The pipeline captures this body before interceptors can replace it.
     * The pipeline releases it after the call completes, including retries. The default returns null.
     *
     * @param request request returned by {@link #createRequest}
     * @return the pooled body, or null
     */
    default PooledDataStream pooledRequestBody(RequestT request) {
        return null;
    }

    /**
     * Returns an unmodifiable version of the request, or the request itself if it is already unmodifiable.
     *
     * <p>The pipeline starts each attempt from this request and passes it to the attempt's interceptor hooks, signer
     * and {@link #setServiceEndpoint}. A step that changes the request makes a modifiable copy first
     * (copy-on-write), so a retry starts from the request the failed attempt started with. The default returns the
     * request as is, which is only safe when the request type can't be changed.
     *
     * @param request request the attempt starts with
     * @return an unmodifiable request with the same contents
     */
    default RequestT unmodifiableRequest(RequestT request) {
        return request;
    }

    /**
     * Deserializes the output from the transport response or throws a modeled or unmodeled exception.
     *
     * <p>For modeled exceptions, the {@code errorRegistry} can be used to build the error. If the errorRegistry is null
     * or is unaware of a desired shape, the protocol can create an error based on protocol hints (e.g., HTTP status
     * codes).
     *
     * <p>Any exception thrown here is passed to the attempt and execution completion interceptor hooks. When the
     * execution ends in failure, the caller receives the exception left after {@code modifyBeforeCompletion} and
     * {@code readAfterExecution} run, without wrapping. Unless a hook or a later retry attempt replaces it, that is the exception thrown
     * here. For example, a malformed payload can surface as a
     * {@link software.amazon.smithy.java.core.serde.SerializationException}, which lets callers tell a decoding
     * failure apart from a transport failure.
     *
     * @param operation    Operation to create request for.
     * @param context      Context for the request.
     * @param errorRegistry TypeRegistry that can be used to create shapes.
     * @param request      Request that was sent for this response.
     * @param response     Response to deserialize.
     * @return the deserialized output shape.
     * @throws CallException if an error occurs, including deserialized modeled errors and protocol errors.
     * @throws RuntimeException any other error, such as a
     *     {@link software.amazon.smithy.java.core.serde.SerializationException} for a malformed payload.
     */
    <I extends SerializableStruct, O extends SerializableStruct> O deserializeResponse(
            ApiOperation<I, O> operation,
            Context context,
            TypeRegistry errorRegistry,
            RequestT request,
            ResponseT response
    );
}
