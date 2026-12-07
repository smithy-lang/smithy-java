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
import software.amazon.smithy.java.server.plugins.Feature;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Records every beer that goes into the fridge. It provides the feature {@code example.features#audit}, which the
 * model declares with the trait {@code @audited}: the plugin is active for the operations that carry the trait,
 * with the trait's value as its settings, and is not even in the list for the others. It is found on the classpath
 * like {@link AccessLogPlugin}.
 */
public final class AuditPlugin implements ServerPlugin {

    /** The settings of the feature: what the trait's value says. */
    public record Settings(String subject) {}

    /** The feature, with the trait that declares it in a model and how the trait's value becomes settings. */
    public static final Feature<Settings> AUDIT = Feature.builder("example.features#audit", Settings.class, new Settings("request"))
            .modelTrait(ShapeId.from("smithy.example#audited"),
                    value -> new Settings(value.getMember("subject").asString()))
            .build();

    static final String ID = "example.audit";
    private static final PluginDescriptor DESCRIPTOR = PluginDescriptor.builder(ID).provides(AUDIT).build();

    @Override
    public PluginDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public void assemble(PluginContext context, Contributions out) {
        // The contribution "record" of this instance. An instance that a model declared is for the operations
        // its trait applies to, so the plugin says nothing about scope. A plugin makes its interceptors anew each
        // time it assembles.
        out.interceptor("record", new Record(context.settings(AUDIT)));
    }

    private record Record(Settings settings) implements ServerInterceptor {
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
            // What another plugin left in the request's attributes. This plugin can read it and cannot set it;
            // it is absent on a server without the timing plugin.
            Long started = hook.context().attributes().get(TimingPlugin.CALL_STARTED);
            String after = started == null ? "" : " after " + (System.nanoTime() - started) / 1_000 + " us";
            System.out.println("audit " + settings.subject() + ": " + hook.operation().schema().id().getName() + " "
                    + hook.input() + after);
            return output;
        }
    }
}
