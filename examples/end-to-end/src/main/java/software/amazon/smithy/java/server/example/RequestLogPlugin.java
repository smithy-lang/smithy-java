/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.example;

import software.amazon.smithy.java.server.interceptors.CompletionHook;
import software.amazon.smithy.java.server.interceptors.OperationRequestHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.Band;
import software.amazon.smithy.java.server.plugins.Contributions;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.ServerPlugin;

/**
 * A plugin: a named unit that contributes interceptors and says where each goes. The application adds it with one
 * line, {@code addPlugin(new RequestLogPlugin())}, and does not have to know the order its parts need.
 */
final class RequestLogPlugin implements ServerPlugin {

    private static final PluginDescriptor DESCRIPTOR = PluginDescriptor.builder("example.request-log").build();

    @Override
    public PluginDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public void assemble(PluginContext context, Contributions out) {
        // Two contributions, each placed where it belongs: the start is logged before anything else that runs
        // once the operation is known, the end after everything else.
        out.interceptor("start", new LogStart()).at(Point.READ_AFTER_ROUTING, Band.EARLY);
        out.interceptor("end", new LogEnd()).at(Point.READ_AFTER_EXECUTION, Band.LATE);
    }

    private static final class LogStart implements ServerInterceptor {
        @Override
        public void readAfterRouting(OperationRequestHook<?, ?, ?> hook) {
            System.out.println("--> " + hook.operation().schema().id().getName());
        }
    }

    private static final class LogEnd implements ServerInterceptor {
        @Override
        public void readAfterExecution(CompletionHook hook) {
            System.out.println("<-- " + (hook.error() == null ? "ok" : hook.error().getClass().getSimpleName()));
        }
    }
}
