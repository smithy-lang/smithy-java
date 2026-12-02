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

    /** The configuration, for engines and in-process pipelines that are created without {@link #build}. */
    ServerConfig config();

    /** Creates the server with the engine the builder named, or the one found. */
    Server build();
}
