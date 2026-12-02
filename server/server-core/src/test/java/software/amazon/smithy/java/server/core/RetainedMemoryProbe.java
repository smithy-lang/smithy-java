/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerBuilder;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.core.PipelineFixtures.Everything;
import software.amazon.smithy.java.server.core.PipelineFixtures.MockService;
import software.amazon.smithy.java.server.core.PipelineFixtures.Routed;
import software.amazon.smithy.java.server.interceptors.InterceptorScope;

/**
 * Not a test of behaviour: prints how many bytes a built server keeps alive for its interceptors, as the
 * configuration and the pipeline an engine holds. It uses only registration calls that take an interceptor and a
 * scope, so that the same source measures one commit against another.
 *
 * <pre>
 * SMITHY_JAVA_ALLOCATION_PROBE=true ./gradlew :server:server-core:test --tests '*RetainedMemoryProbe*' -i
 * </pre>
 */
@EnabledIfEnvironmentVariable(named = "SMITHY_JAVA_ALLOCATION_PROBE", matches = "true")
class RetainedMemoryProbe {

    private static final int OPERATIONS = 500;
    private static final int SERVERS = 200;

    /** What an engine holds. */
    private record Built(ServerConfig config, ServerPipeline pipeline) {}

    @Test
    void bytesRetainedPerBuiltServer() {
        long none = measure(b -> b);
        long unscoped = measure(b -> {
            for (int i = 0; i < 6; i++) {
                b.addInterceptor(new Everything());
            }
            return b;
        });
        long scoped = measure(b -> {
            for (int i = 0; i < 50; i++) {
                b.addInterceptor(new Routed(), InterceptorScope.forOperations(half(i)));
            }
            return b;
        });
        long oneScope = measure(b -> {
            var scope = InterceptorScope.forOperations(half(0));
            for (int i = 0; i < 50; i++) {
                b.addInterceptor(new Routed(), scope);
            }
            return b;
        });
        System.out.println("RETAINED " + OPERATIONS + " operations, 2 protocols, no interceptor: " + none
                + " bytes/server");
        System.out.println("RETAINED 6 interceptors for every operation: " + (unscoped - none)
                + " bytes/server more");
        System.out.println("RETAINED 50 interceptors, each scoped to its own half of the operations: "
                + (scoped - none) + " bytes/server more");
        System.out.println("RETAINED 50 interceptors scoped to the same half of the operations: "
                + (oneScope - none) + " bytes/server more");
    }

    /** Every second operation, starting at an offset that differs from one interceptor to the next. */
    private static String[] half(int offset) {
        var names = new String[OPERATIONS / 2];
        for (int i = 0; i < names.length; i++) {
            names[i] = "Operation" + ((2 * i + offset) % OPERATIONS);
        }
        return names;
    }

    private static long measure(UnaryOperator<ServerBuilder> configure) {
        // The services are made first and are not what is measured.
        var services = new ArrayList<MockService>();
        for (int i = 0; i < SERVERS; i++) {
            services.add(MockService.withOperations("Big", OPERATIONS));
        }
        List<Built> built = new ArrayList<>(SERVERS);
        long before = used();
        for (var service : services) {
            var config = configure.apply(Server.builder().addService(service)).toConfig();
            built.add(new Built(config, ServerPipeline.create(config, PipelineFixtures.twoProtocols())));
        }
        long after = used();
        if (built.size() != SERVERS) {
            throw new IllegalStateException();
        }
        return (after - before) / SERVERS;
    }

    private static long used() {
        var runtime = Runtime.getRuntime();
        long used = Long.MAX_VALUE;
        for (int i = 0; i < 5; i++) {
            System.gc();
            used = Math.min(used, runtime.totalMemory() - runtime.freeMemory());
        }
        return used;
    }
}
