/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.ServerProvider;
import software.amazon.smithy.java.server.core.ManagedServer;

/**
 * Provides the built-in engine under the name {@code smithy}.
 */
public final class HttpServerProvider implements ServerProvider {

    public static final String NAME = "smithy";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int priority() {
        return 10;
    }

    @Override
    public Server create(ServerConfig config) {
        return ManagedServer.create(config, pipeline -> new HttpServer(config, pipeline));
    }
}
