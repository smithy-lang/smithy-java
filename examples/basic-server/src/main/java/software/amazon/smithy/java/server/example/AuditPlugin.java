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
import software.amazon.smithy.java.server.plugins.OperationScope;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Records every beer that goes into the fridge. It is scoped: its interceptor runs for the operations that change
 * something and is not even in the list for the others.
 */
final class AuditPlugin implements ServerPlugin {

    static final String ID = "example.audit";
    private static final PluginDescriptor DESCRIPTOR = PluginDescriptor.builder(ID).build();

    @Override
    public PluginDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public void assemble(PluginContext context, Contributions out) {
        // The contribution example.audit/record. A plugin makes its interceptors anew each time it assembles.
        out.interceptor("record", new Record())
                .scope(OperationScope.operations(ShapeId.from("smithy.example#AddBeer")));
    }

    private static final class Record implements ServerInterceptor {
        @Override
        public boolean interceptCalls() {
            return true;
        }

        @Override
        public <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
                InputHook<I, O, ?> hook,
                NextCall<I, O> next
        ) {
            O output = next.proceed(hook.input());
            System.out.println("audit: " + hook.operation().schema().id().getName() + " " + hook.input());
            return output;
        }
    }
}
