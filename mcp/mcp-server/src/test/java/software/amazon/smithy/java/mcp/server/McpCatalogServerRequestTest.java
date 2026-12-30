/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.mcp.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.mcp.model.JsonRpcRequest;
import software.amazon.smithy.java.mcp.model.JsonRpcResponse;
import software.amazon.smithy.java.mcp.model.PromptInfo;
import software.amazon.smithy.java.mcp.model.ToolInfo;

class McpCatalogServerRequestTest {

    @Test
    void propagatesOuterCapabilitiesToARemoteThatCanRelayServerRequests() {
        var remote = new RecordingRemoteClient("remote", true);

        try (var catalog = new McpCatalog(Map.of(), List.of(remote))) {
            catalog.bindTransport(ignored -> {}, ignored -> {});
            catalog.initializeRemoteClients(
                    BuiltInProtocols.protocol(KnownProtocolVersion.V2025_11_25),
                    Document.of(Map.of("elicitation", Document.of(Map.of()))));

            var sent = remote.requests.getFirst();
            assertEquals(McpMethod.Standard.INITIALIZE.wireName(), sent.getMethod());
            assertEquals(
                    Document.of(Map.of()),
                    sent.getParams().getMember("capabilities").getMember("elicitation"));
        }
    }

    @Test
    void neverAdvertisesServerRequestCapabilitiesToARemoteThatCannotRelayThem() {
        var remote = new RecordingRemoteClient("remote", false);

        try (var catalog = new McpCatalog(Map.of(), List.of(remote))) {
            catalog.bindTransport(ignored -> {}, ignored -> {});
            catalog.initializeRemoteClients(
                    BuiltInProtocols.protocol(KnownProtocolVersion.V2025_11_25),
                    Document.of(Map.of("elicitation", Document.of(Map.of()))));

            var sent = remote.requests.getFirst();
            assertNull(sent.getParams().getMember("capabilities").getMember("elicitation"));
        }
    }

    @Test
    void defaultOuterCapabilitiesAreEmpty() {
        var remote = new RecordingRemoteClient("remote", true);

        try (var catalog = new McpCatalog(Map.of(), List.of(remote))) {
            catalog.bindTransport(ignored -> {}, ignored -> {});
            catalog.initializeRemoteClients(
                    BuiltInProtocols.protocol(KnownProtocolVersion.V2025_11_25),
                    Document.of(Map.of()));

            var sent = remote.requests.getFirst();
            assertNull(sent.getParams().getMember("capabilities").getMember("elicitation"));
        }
    }

    private static class RecordingRemoteClient extends McpRemoteClient {
        final List<JsonRpcRequest> requests = new ArrayList<>();
        private final String name;
        private final boolean supportsServerRequests;

        RecordingRemoteClient(String name, boolean supportsServerRequests) {
            this.name = name;
            this.supportsServerRequests = supportsServerRequests;
        }

        @Override
        protected boolean supportsServerRequests() {
            return supportsServerRequests;
        }

        @Override
        public McpPage<ToolInfo> listTools() {
            return McpPage.last(List.of());
        }

        @Override
        public McpPage<PromptInfo> listPrompts() {
            return McpPage.last(List.of());
        }

        @Override
        protected JsonRpcResponse exchange(JsonRpcRequest request) {
            requests.add(request);
            if (request.getId() == null) {
                return null;
            }
            return JsonRpcResponse.builder()
                    .jsonrpc("2.0")
                    .id(request.getId())
                    .result(Document.of(Map.of()))
                    .build();
        }

        @Override
        public void start() {}

        @Override
        public void close() {}

        @Override
        public String name() {
            return name;
        }
    }

}
