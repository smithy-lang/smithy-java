/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.http;

import software.amazon.smithy.java.client.core.MessageExchange;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.io.datastream.DataStream;

/**
 * HTTP request / response message exchange.
 */
public final class HttpMessageExchange implements MessageExchange<HttpRequest, HttpResponse> {
    /**
     * Static instance of the message exchange.
     */
    public static final HttpMessageExchange INSTANCE = new HttpMessageExchange();

    private HttpMessageExchange() {}

    @Override
    public HttpRequest unmodifiableRequest(HttpRequest request) {
        return request.toUnmodifiable();
    }

    @Override
    public boolean isRequestBodyAvailable(HttpRequest request) {
        return request.body().isAvailable();
    }

    @Override
    public DataStream responseBody(HttpResponse response) {
        return response == null ? null : response.body();
    }
}
