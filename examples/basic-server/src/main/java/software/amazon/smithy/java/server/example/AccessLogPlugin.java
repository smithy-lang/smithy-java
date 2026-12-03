/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.example;

import java.io.PrintStream;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.server.ServerMetrics;
import software.amazon.smithy.java.server.plugins.Contributions;
import software.amazon.smithy.java.server.plugins.Feature;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.ServerLifecycle;
import software.amazon.smithy.java.server.plugins.ServerPlugin;

/**
 * An access log as a feature. The application asks for the feature by name, {@code enable(ACCESS_LOG)}; this
 * plugin provides it, and the server finds the plugin because it is listed in
 * {@code META-INF/services/software.amazon.smithy.java.server.plugins.ServerPlugin}. In a real project the
 * feature would be in a small library that the application and the plugin both depend on, and the plugin in a
 * library of its own. A plugin that is on the classpath and that nothing asks for stays inactive.
 */
public final class AccessLogPlugin implements ServerPlugin {

    /** What an application can say about its access log. Settings are a value: a record does well. */
    public record Settings(boolean beersAdded) {}

    /** The feature: an id and the type of its settings, with the settings of a declaration that gives none. */
    public static final Feature<Settings> ACCESS_LOG =
            Feature.of("example.features#accessLog", Settings.class, new Settings(false));

    private static final PluginDescriptor DESCRIPTOR =
            PluginDescriptor.builder("example.access-log").provides(ACCESS_LOG).build();

    @Override
    public PluginDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public void assemble(PluginContext context, Contributions out) {
        // assemble acquires nothing: what the plugin owns is acquired when the server starts and released when
        // it stops, by a lifecycle that the plugin makes here, anew each time.
        var log = new Log();
        out.lifecycle("log", log);
        // A sink is handed each request's record when the request ends.
        out.metricsSink("write", sink(context.settings(ACCESS_LOG), log));
    }

    /**
     * Where the lines go. The server starts it before it listens, and stops it after it has shut down. A request
     * can still be finishing then, so writing a line is safe at any moment: before the start and after the stop
     * it is dropped.
     */
    private static final class Log implements ServerLifecycle {
        private volatile PrintStream out;

        @Override
        public void start() {
            out = System.out;
            out.println("access log opened");
        }

        @Override
        public void stop() {
            var open = out;
            out = null;
            open.println("access log closed");
            open.flush();
        }

        void line(CharSequence line) {
            var open = out;
            if (open != null) {
                open.println(line);
            }
        }
    }

    private static MetricsSink sink(Settings settings, Log log) {
        return record -> {
            if (record.parent() != null || record.find(ServerMetrics.TIME) == null) {
                // A unit of work the application started inside a request, or a request that was given up on.
                return;
            }
            var line = new StringBuilder()
                    .append(record.property(ServerMetrics.OPERATION))
                    .append(' ')
                    .append(record.property(ServerMetrics.STATUS_CODE))
                    .append(' ')
                    .append(record.property(ServerMetrics.OUTCOME))
                    .append(' ')
                    .append(record.timeNanos(ServerMetrics.TIME) / 1_000)
                    .append(" us");
            if (settings.beersAdded()) {
                line.append(", beers added: ").append((long) record.count(BasicServerExample.BEERS_ADDED));
            }
            log.line(line);
        };
    }
}
