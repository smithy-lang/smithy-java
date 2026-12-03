/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.example;

import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.server.interceptors.InputHook;
import software.amazon.smithy.java.server.interceptors.NextCall;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.Contributions;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.Rule;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
import software.amazon.smithy.java.server.plugins.Target;

/**
 * Times the handler and everything wrapped around it that is inside this plugin's wrapper.
 *
 * <p>It has an opinion about one other plugin: if the audit plugin is there, this one must be outside it, so that
 * the audit is part of the time. That is a rule, and it holds whichever of the two the application adds first.
 * "IfPresent" makes it a rule only when there is an audit plugin; without one this plugin is placed like any other.
 */
final class TimingPlugin implements ServerPlugin {

    static final String ID = "example.timing";
    private static final PluginDescriptor DESCRIPTOR = PluginDescriptor.builder(ID).build();

    @Override
    public PluginDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public void assemble(PluginContext context, Contributions out) {
        // At the call wrapper, "before" is "outside": the first in the order is the outermost.
        out.interceptor("measure", new Measure())
                .at(Point.INTERCEPT_CALL, Rule.beforeIfPresent(Target.plugin(AuditPlugin.ID)));
    }

    private static final class Measure implements ServerInterceptor {
        @Override
        public boolean interceptCalls() {
            return true;
        }

        @Override
        public <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
                InputHook<I, O, ?> hook,
                NextCall<I, O> next
        ) {
            long start = System.nanoTime();
            try {
                return next.proceed(hook.input());
            } finally {
                System.out.println("timing: " + hook.operation().schema().id().getName() + " took "
                        + (System.nanoTime() - start) / 1_000 + " us");
            }
        }
    }
}
