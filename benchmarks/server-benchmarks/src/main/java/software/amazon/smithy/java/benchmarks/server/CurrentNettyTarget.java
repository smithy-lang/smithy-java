/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.util.concurrent.TimeUnit;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.Service;

/** The {@code server-netty} baseline with default settings. */
final class CurrentNettyTarget implements ServerTarget {

    static final String NAME = "current-netty";
    private static final String PROVIDER = "smithy-java-netty-server";
    private static final String LOOPBACK = "127.0.0.1";
    private static final int BIND_ATTEMPTS = 5;

    private Server server;

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "smithy-java server-netty with default settings (event loops and orchestrator workers each twice "
                + "the available processors), HTTP/1.1 plaintext on loopback, one server hosting one multi-protocol "
                + "service";
    }

    @Override
    public InetSocketAddress start(Service service) throws Exception {
        close();
        Exception last = null;
        // The builder does not report the port it bound, so pick a free one and retry if another process takes it.
        for (int attempt = 0; attempt < BIND_ATTEMPTS; attempt++) {
            int port = freePort();
            Server candidate = Server.builder(PROVIDER)
                    .endpoints(URI.create("http://" + LOOPBACK + ":" + port))
                    .addService(service)
                    .build();
            try {
                candidate.start();
                server = candidate;
                // A literal address: the load generator must not resolve a name to another loopback address.
                return new InetSocketAddress(LOOPBACK, port);
            } catch (Exception e) {
                last = e;
                candidate.shutdown();
            }
        }
        throw new IllegalStateException("Could not bind the server after " + BIND_ATTEMPTS + " attempts", last);
    }

    /**
     * Stops the listener and event loops. Each closed target retains parked daemon orchestrator threads because
     * {@code SingleThreadOrchestrator.shutdown()} completes without stopping its worker.
     */
    @Override
    public void close() throws Exception {
        if (server != null) {
            Server stopping = server;
            server = null;
            stopping.shutdown().get(30, TimeUnit.SECONDS);
        }
    }

    private static int freePort() throws IOException {
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }
}
