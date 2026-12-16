/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.core;

import software.amazon.smithy.java.io.datastream.DataStream;

/**
 * Defines the request and response types of a message exchange and how the pipeline manages them.
 *
 * @param <RequestT> Request type.
 * @param <ResponseT> Response type.
 */
public interface MessageExchange<RequestT, ResponseT> {
    /**
     * Returns the request state that each attempt starts from. Mutable request types should return an unmodifiable
     * snapshot that preserves the request contents. The default returns the original request.
     *
     * @param request request produced before the retry loop
     * @return the starting request for each attempt
     */
    default RequestT unmodifiableRequest(RequestT request) {
        return request;
    }

    /**
     * Checks if the request that would start a retry still has an available body.
     *
     * @param request request the next attempt would start with
     * @return whether the body can still be read, or true when there is no body to check
     */
    default boolean isRequestBodyAvailable(RequestT request) {
        return true;
    }

    /**
     * Returns the response body for the pipeline to close if a hook aborts the attempt before deserialization.
     *
     * @param response response received from the transport or supplied by an interceptor, which may be null
     * @return the response body, or null when there is none to manage
     */
    default DataStream responseBody(ResponseT response) {
        return null;
    }
}
