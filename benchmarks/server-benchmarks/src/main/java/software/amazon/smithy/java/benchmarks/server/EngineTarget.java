/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.Service;

/** The smithy-java server on one of its engines, with default settings. */
final class EngineTarget implements ServerTarget {

    /** The built-in engine: HTTP/1.1 with blocking I/O on virtual threads. */
    static final String SMITHY_HTTP = "smithy-http";
    /** The same request pipeline on Netty. */
    static final String NETTY = "netty";

    private final String name;
    private final String engine;
    private Server server;

    EngineTarget(String name, String engine) {
        this.name = name;
        this.engine = engine;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String description() {
        return "smithy-java server on the '" + engine + "' engine with default settings, HTTP/1.1 plaintext on "
                + "loopback, one server hosting one multi-protocol service";
    }

    @Override
    public InetSocketAddress start(Service service) throws Exception {
        close();
        // The benchmark's clients do not sign requests, so the service's sigv4 scheme has no authenticator.
        Server candidate = Server.builder()
                .engine(engine)
                // A literal address: the load generator must not resolve a name to another loopback address.
                .listen(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), 0))
                .addService(service)
                .disableAuthentication()
                .build();
        candidate.start();
        server = candidate;
        return candidate.localAddresses().get(0);
    }

    @Override
    public void close() throws Exception {
        if (server != null) {
            Server stopping = server;
            server = null;
            stopping.shutdown().get(30, TimeUnit.SECONDS);
        }
    }
}
