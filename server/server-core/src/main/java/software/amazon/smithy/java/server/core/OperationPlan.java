/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.server.Operation;
import software.amazon.smithy.java.server.OperationHandler;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.auth.Authenticator;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Everything the server decides about an operation ahead of time, for one protocol.
 *
 * <p>Built once when the server is built: the handler, the interceptors that apply, the authenticators for the
 * operation's auth schemes, whether its input or output streams, and whatever the protocol attaches for itself
 * (codecs, binding plans). The request path reads the plan; what remains per request is what depends on the
 * request, such as content negotiation, credentials and lengths.
 */
public final class OperationPlan<I extends SerializableStruct, O extends SerializableStruct> {

    private final Operation<I, O> operation;
    private final ApiOperation<I, O> apiOperation;
    private final ShapeId protocolId;
    final OperationHandler<I, O> handler;
    final InterceptorSet interceptors;
    final Authenticator[] authenticators;
    final boolean anonymousAllowed;
    final boolean cors;
    private final boolean streamingInput;
    private final boolean streamingOutput;
    /** Names for the request's metrics, made once here and not per request. */
    final String serviceName;
    final String operationName;
    final String protocolName;
    ServerProtocol protocol;
    private Object protocolData;
    /**
     * Whether a response of this operation may be serialized into a pooled buffer at all: false when an
     * interceptor is given the serialized response, since it may keep it.
     */
    final boolean responseLeasable;
    /**
     * Whether the operation's last buffered response was large enough to be worth a pooled buffer. Only a hint
     * for the next one, so it is read and written without synchronization, and written only when it changes:
     * requests on other threads do not write to the plan in the steady state.
     */
    boolean largeResponses;

    OperationPlan(
            Operation<I, O> operation,
            ShapeId protocolId,
            InterceptorSet interceptors,
            Authenticator[] authenticators,
            boolean anonymousAllowed,
            boolean cors
    ) {
        this.operation = operation;
        this.apiOperation = operation.getApiOperation();
        this.protocolId = protocolId;
        this.handler = operation.handler();
        this.interceptors = interceptors;
        this.authenticators = authenticators;
        this.anonymousAllowed = anonymousAllowed;
        this.cors = cors;
        this.streamingInput = apiOperation.inputStreamMember() != null;
        this.streamingOutput = apiOperation.outputStreamMember() != null;
        var serviceSchema = operation.getOwningService().schema();
        this.serviceName = serviceSchema == null ? null : serviceSchema.id().toString();
        this.operationName = apiOperation.schema().id().getName();
        this.protocolName = protocolId.toString();
        this.responseLeasable = (interceptors.mask & InterceptorSet.RESPONSE_HOOKS) == 0;
    }

    public Operation<I, O> operation() {
        return operation;
    }

    public ApiOperation<I, O> apiOperation() {
        return apiOperation;
    }

    public Service service() {
        return operation.getOwningService();
    }

    /** The protocol this plan is for. */
    public ShapeId protocolId() {
        return protocolId;
    }

    /** Whether the input has a streaming member, so the request body must not be buffered. */
    public boolean streamingInput() {
        return streamingInput;
    }

    public boolean streamingOutput() {
        return streamingOutput;
    }

    /**
     * Attaches protocol-specific data computed when the protocol is created. Not safe to call once the server is
     * serving.
     */
    public void attach(Object protocolData) {
        this.protocolData = protocolData;
    }

    /** The data given to {@link #attach}. */
    @SuppressWarnings("unchecked")
    public <T> T attachment() {
        return (T) protocolData;
    }

    @Override
    public String toString() {
        return "OperationPlan{" + apiOperation.schema().id() + ", " + protocolId + '}';
    }
}
