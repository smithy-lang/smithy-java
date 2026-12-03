/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.example;

import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.Contributions;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.ServerPlugin;

/**
 * Adds a header to every response that says which platform served it. The application never mentions this plugin:
 * the policy {@link ExamplePolicy} requires it, and says where it goes.
 */
public final class ServedByPlugin implements ServerPlugin {

    static final String ID = "example.served-by";
    private static final PluginDescriptor DESCRIPTOR = PluginDescriptor.builder(ID).build();

    @Override
    public PluginDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public void assemble(PluginContext context, Contributions out) {
        out.interceptor("header", new ServerInterceptor() {
            @Override
            public <ResponseT> ResponseT modifyBeforeTransmit(ResponseHook<?, ?, ?, ResponseT> hook) {
                var response = hook.mapResponse(HttpResponse.class);
                return hook.asResponseType(response.toModifiableCopy().setHeader("x-served-by", "example-platform"));
            }
        });
    }
}
