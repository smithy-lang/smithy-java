/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import java.net.InetSocketAddress;
import java.util.Map;
import software.amazon.smithy.java.server.Service;

/**
 * A server implementation under test, running in the measured JVM.
 *
 * <p>It serves one service, which carries every protocol. The service's handlers are installed once and return
 * whatever the harness's {@link CurrentCase} holds, so changing case or protocol needs no restart.
 */
interface ServerTarget extends AutoCloseable {

    /** The name recorded in results, such as {@code smithy-http}. */
    String name();

    String description();

    /**
     * Cases this target is known not to handle, with the reason. If such a case fails its checked call it is
     * skipped and recorded in the results; any other failure fails the run. A listed case that passes is run.
     */
    default Map<String, String> knownFailures() {
        return Map.of();
    }

    /** Starts serving the service on a free loopback port, stopping any service started earlier. */
    InetSocketAddress start(Service service) throws Exception;

    @Override
    void close() throws Exception;

    static ServerTarget create(String name) {
        return switch (name) {
            case EngineTarget.SMITHY_HTTP -> new EngineTarget(EngineTarget.SMITHY_HTTP, "smithy");
            case EngineTarget.NETTY -> new EngineTarget(EngineTarget.NETTY, "netty");
            default -> throw new IllegalArgumentException("Unknown target '" + name + "'. Expected: "
                    + EngineTarget.SMITHY_HTTP + ", " + EngineTarget.NETTY);
        };
    }
}
