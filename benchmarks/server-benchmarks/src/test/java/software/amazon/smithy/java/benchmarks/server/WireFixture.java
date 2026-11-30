/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import java.net.InetSocketAddress;
import software.amazon.smithy.java.benchmarks.server.loadgen.Wire;

/**
 * The benchmark's server in one of the wire modes, with one case's request checked against it: what a test of
 * the load generator needs in order to talk to a real server over TLS or HTTP/2.
 */
public final class WireFixture implements AutoCloseable {

    private final ServerTarget target;
    private final CaseClient client;
    private final InetSocketAddress address;
    private final CaseClient.CheckedCall call;

    private WireFixture(Wire wire, String caseId) throws Exception {
        var current = new CurrentCase();
        this.target = ServerTarget.create(EngineTarget.SMITHY_HTTP, wire);
        try {
            this.address = target.start(ServerDataPlaneService.create(current));
            this.client = new CaseClient(ServerProtocol.forBenchmarkId(caseId), address, wire);
            this.call = ServerBenchmark.checkedCall(ServerCases.build(caseId, client), client, current);
        } catch (Exception | Error e) {
            target.close();
            throw e;
        }
    }

    public static WireFixture start(Wire wire, String caseId) throws Exception {
        return new WireFixture(wire, caseId);
    }

    public InetSocketAddress address() {
        return address;
    }

    /** The case's request, as HTTP/1.1 bytes. */
    public byte[] request() {
        return call.requestBytes();
    }

    public int status() {
        return call.response().status();
    }

    public boolean headRequest() {
        return call.headRequest();
    }

    public long bodyBytes() {
        return call.response().body().length;
    }

    @Override
    public void close() throws Exception {
        client.close();
        target.close();
    }
}
