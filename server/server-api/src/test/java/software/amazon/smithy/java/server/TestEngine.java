/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** An engine for tests of resolution: found on the test classpath, it serves nothing. */
public final class TestEngine implements ServerProvider {

    private final String name;
    private final int priority;

    public TestEngine() {
        this("test", 1);
    }

    TestEngine(String name, int priority) {
        this.name = name;
        this.priority = priority;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public int priority() {
        return priority;
    }

    @Override
    public Server create(ServerConfig config) {
        return new Created(config);
    }

    /** What the engine was asked to create a server for. */
    record Created(ServerConfig config) implements Server {
        @Override
        public void start() {}

        @Override
        public List<InetSocketAddress> localAddresses() {
            return List.of();
        }

        @Override
        public CompletableFuture<Void> shutdown() {
            return CompletableFuture.completedFuture(null);
        }
    }
}
