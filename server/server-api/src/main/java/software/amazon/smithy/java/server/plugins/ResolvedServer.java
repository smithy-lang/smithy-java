/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerConfig;

/**
 * A builder's declarations resolved into one server: what was decided, and the configuration that carries it.
 * Resolving acquires nothing, so it can be done for the report alone.
 */
public interface ResolvedServer {

    /** What was bound, in what order, at which points, and why. */
    AssemblyReport report();

    /**
     * The configuration, for an engine or an in-process owner that is created without {@link #build}. It backs
     * one of them: whatever starts its lifecycles claims it, and a second claim is refused.
     */
    ServerConfig config();

    /** Creates the server with the engine that was resolved, which claims the configuration. */
    Server build();
}
