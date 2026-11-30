/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import software.amazon.smithy.java.benchmarks.server.loadgen.Wire;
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
    private final Wire wire;
    /** The server's TLS identity, made once and used by every server this target starts. */
    private SSLContext tls;
    private String negotiated;
    private Server server;

    EngineTarget(String name, String engine, Wire wire) {
        this.name = name;
        this.engine = engine;
        this.wire = wire;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String description() {
        String protocol = wire.http2() ? "HTTP/2" : "HTTP/1.1";
        String security = !wire.tls()
                ? (wire.http2() ? "plaintext with prior knowledge" : "plaintext")
                : "over TLS (" + (negotiated == null ? "not yet negotiated" : negotiated) + "; certificate "
                        + BenchmarkTls.CERTIFICATE + "; JDK TLS provider)";
        return "smithy-java server on the '" + engine + "' engine with default settings, " + protocol + " "
                + security + " on loopback, one server hosting one multi-protocol service";
    }

    @Override
    public InetSocketAddress start(Service service) throws Exception {
        close();
        // The benchmark's clients do not sign requests, so the service's sigv4 scheme has no authenticator.
        var builder = Server.builder()
                .engine(engine)
                // A literal address: the load generator must not resolve a name to another loopback address.
                .listen(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), 0))
                .addService(service)
                .disableAuthentication();
        if (wire.tls()) {
            if (tls == null) {
                tls = BenchmarkTls.serverContext();
            }
            builder.tls(tls);
        }
        Server candidate = builder.build();
        candidate.start();
        server = candidate;
        InetSocketAddress address = candidate.localAddresses().get(0);
        if (wire.tls() && negotiated == null) {
            // What a connection in this mode negotiates with this server, for the record of the run.
            negotiated = wire.describeTls(address);
        }
        return address;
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
