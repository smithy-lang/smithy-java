/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.netty;

import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.ServerProvider;
import software.amazon.smithy.java.server.core.ManagedServer;

/**
 * Provides the Netty engine under the name {@code netty}.
 */
public final class NettyServerProvider implements ServerProvider {

    public static final String NAME = "netty";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int priority() {
        return 0;
    }

    @Override
    public Server create(ServerConfig config) {
        return ManagedServer.create(config, pipeline -> new NettyServer(config, pipeline));
    }
}
