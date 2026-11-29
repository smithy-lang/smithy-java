/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.interceptors;

import java.util.Objects;
import software.amazon.smithy.java.server.RequestContext;

/**
 * Hook data available from the start of a request: the context and the transport request.
 *
 * @param <RequestT> transport request type, such as an HTTP request
 */
public sealed class RequestHook<RequestT> permits OperationRequestHook {

    private final RequestContext context;
    private final RequestT request;

    public RequestHook(RequestContext context, RequestT request) {
        this.context = Objects.requireNonNull(context, "context");
        this.request = request;
    }

    public RequestContext context() {
        return context;
    }

    /** The transport request. */
    public RequestT request() {
        return request;
    }

    public RequestHook<RequestT> withRequest(RequestT request) {
        return request == this.request ? this : new RequestHook<>(context, request);
    }

    /**
     * Casts {@code request} to this hook's request type if it is an instance of {@code type}.
     *
     * @return the request, or null if it is not of the given type.
     */
    public <R> R mapRequest(Class<R> type) {
        return type.isInstance(request) ? type.cast(request) : null;
    }

    @SuppressWarnings("unchecked")
    public RequestT asRequestType(Object request) {
        return (RequestT) request;
    }
}
