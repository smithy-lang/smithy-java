/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.mcp.server;

import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.mcp.model.JsonRpcRequest;
import software.amazon.smithy.java.mcp.model.JsonRpcResponse;

/** Per-outer-connection protocol and server-request routing state. */
final class McpSession {
    static final Context.Key<McpSession> KEY = Context.key("mcp-session");

    private final ReentrantLock negotiationLock = new ReentrantLock();
    private final McpProtocolRegistry protocols;
    private ProtocolVersion version;
    private volatile Document outerCapabilities = Document.of(Map.of());
    private volatile Function<JsonRpcRequest, JsonRpcResponse> serverRequestSender;
    private volatile Consumer<JsonRpcRequest> notificationWriter;

    McpSession(McpProtocolRegistry protocols) {
        this.protocols = protocols;
        version = protocols.defaultProtocol().protocolVersion();
    }

    void recordOuterCapabilities(Document capabilities) {
        outerCapabilities = capabilities == null ? Document.of(Map.of()) : capabilities;
    }

    void bindServerRequestSender(Function<JsonRpcRequest, JsonRpcResponse> sender) {
        serverRequestSender = sender;
    }

    void bindNotificationWriter(Consumer<JsonRpcRequest> writer) {
        notificationWriter = writer;
    }

    /** Uses per-call capabilities when present, otherwise the stateful session's capabilities. */
    static McpRemoteClient.ServerRequestRouting routingFor(McpRequestContext context, Document callCapabilities) {
        var session = context.attributes().get(KEY);
        if (session == null) {
            return McpRemoteClient.ServerRequestRouting.NONE;
        }
        var capabilities = callCapabilities != null ? callCapabilities : session.outerCapabilities;
        return new McpRemoteClient.ServerRequestRouting(
                session.serverRequestSender,
                capabilities,
                session.notificationWriter);
    }

    ProtocolVersion negotiate(McpCall call, ProtocolVersion transportClaim) {
        negotiationLock.lock();
        try {
            var claimed = call.metadata().protocolVersion();
            if (claimed != null) {
                version = protocols.require(claimed).protocolVersion();
                return version;
            }
            if (call instanceof McpCall.Initialize initialize) {
                var requested = initialize.requestedVersion();
                var requestedProtocol = protocols.find(requested);
                version = requestedProtocol != null && !requestedProtocol.usesStatelessMetadata()
                        ? requestedProtocol.protocolVersion()
                        : protocols.initializationFallbackProtocol().protocolVersion();
                return version;
            }
            if (transportClaim != null) {
                version = protocols.require(transportClaim).protocolVersion();
            }
            return version;
        } finally {
            negotiationLock.unlock();
        }
    }
}
