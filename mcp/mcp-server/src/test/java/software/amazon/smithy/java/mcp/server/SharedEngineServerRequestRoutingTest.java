/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.mcp.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.json.JsonCodec;
import software.amazon.smithy.java.json.JsonSettings;
import software.amazon.smithy.java.mcp.model.JsonObjectSchema;
import software.amazon.smithy.java.mcp.model.JsonRpcRequest;
import software.amazon.smithy.java.mcp.model.JsonRpcResponse;
import software.amazon.smithy.java.mcp.model.PromptInfo;
import software.amazon.smithy.java.mcp.model.ToolInfo;
import software.amazon.smithy.java.server.Server;

class SharedEngineServerRequestRoutingTest {
    private static final JsonCodec CODEC = JsonCodec.builder()
            .settings(JsonSettings.builder().serializeTypeInDocuments(false).useJsonName(true).build())
            .build();

    private final List<Server> servers = new ArrayList<>();

    @AfterEach
    void afterEach() {
        servers.forEach(server -> server.shutdown().join());
    }

    @Test
    void twoOuterSessionsSharingOneEngineNeverCrossRouteOrCrossAnswerEachOthersServerRequest() throws Exception {
        var remote = new RoutingProbeRemoteClient();
        var engine = McpEngine.builder().remoteClients(List.of(remote)).build();

        var inputA = new TestInputStream();
        var outputA = new TestOutputStream();
        var serverA = StdioMcpServer.builder().engine(engine).input(inputA).output(outputA).build();
        servers.add(serverA);
        serverA.start();

        var inputB = new TestInputStream();
        var outputB = new TestOutputStream();
        var serverB = StdioMcpServer.builder().engine(engine).input(inputB).output(outputB).build();
        servers.add(serverB);
        serverB.start();

        initializeWithElicitation(inputA, outputA, 1);
        initializeWithElicitation(inputB, outputB, 1);

        callToolAsync(inputA, 2);
        callToolAsync(inputB, 2);

        var forwardedToA = readRequest(outputA);
        var forwardedToB = readRequest(outputB);
        assertEquals("elicitation/create", forwardedToA.getMethod());
        assertEquals("elicitation/create", forwardedToB.getMethod());

        answer(inputA, outputA, forwardedToA.getId(), "answer-for-A");
        answer(inputB, outputB, forwardedToB.getId(), "answer-for-B");

        var responseA = readResponse(outputA, 2);
        var responseB = readResponse(outputB, 2);
        assertEquals("answer-for-A", responseA.getResult().asString());
        assertEquals("answer-for-B", responseB.getResult().asString());
    }

    @Test
    void anHttpOuterCallIsNeverRoutedThroughAStdioSenderBoundToTheSameEngine() throws Exception {
        var remote = new RoutingProbeRemoteClient();
        var engine = McpEngine.builder().remoteClients(List.of(remote)).build();

        var stdioInput = new TestInputStream();
        var stdioOutput = new TestOutputStream();
        var stdioServer = StdioMcpServer.builder().engine(engine).input(stdioInput).output(stdioOutput).build();
        servers.add(stdioServer);
        stdioServer.start();
        initializeWithElicitation(stdioInput, stdioOutput, 1);

        var httpHandler = new McpHttpHandler(engine);
        var httpInitialize = JsonRpcRequest.builder()
                .jsonrpc("2.0")
                .id(Document.of(1))
                .method(McpMethod.Standard.INITIALIZE.wireName())
                .params(Document.of(Map.of(
                        "protocolVersion",
                        Document.of(KnownProtocolVersion.V2025_11_25.identifier()),
                        "capabilities",
                        Document.of(Map.of("elicitation", Document.of(Map.of()))),
                        "clientInfo",
                        Document.of(Map.of()))))
                .build();
        httpHandler.handle(httpInitialize, Map.of());

        var httpToolCall = JsonRpcRequest.builder()
                .jsonrpc("2.0")
                .id(Document.of(2))
                .method("tools/call")
                .params(Document.of(Map.of("name", Document.of("echo"), "arguments", Document.of(Map.of()))))
                .build();
        var httpResponse = assertTimeoutPreemptively(
                Duration.ofSeconds(5),
                () -> httpHandler.handle(httpToolCall, Map.of()));

        assertNotNull(httpResponse.body());
        assertNull(httpResponse.body().getError());
        assertEquals(
                "error:No outer MCP transport is attached to forward server requests",
                httpResponse.body().getResult().asString());
        stdioOutput.assertNoOutput();
    }

    @Test
    void sessionThatAnsweredElicitationReceivesTheMatchingCompletionNotificationAndTheOtherSessionDoesNot()
            throws Exception {
        var remote = new RoutingProbeRemoteClient(true);
        var engine = McpEngine.builder().remoteClients(List.of(remote)).build();

        var inputA = new TestInputStream();
        var outputA = new TestOutputStream();
        var serverA = StdioMcpServer.builder().engine(engine).input(inputA).output(outputA).build();
        servers.add(serverA);
        serverA.start();

        var inputB = new TestInputStream();
        var outputB = new TestOutputStream();
        var serverB = StdioMcpServer.builder().engine(engine).input(inputB).output(outputB).build();
        servers.add(serverB);
        serverB.start();

        initializeWithElicitation(inputA, outputA, 1);
        initializeWithElicitation(inputB, outputB, 1);

        callToolAsync(inputA, 2);

        var forwardedToA = readRequest(outputA);
        assertEquals("elicitation/create", forwardedToA.getMethod());
        answer(inputA, outputA, forwardedToA.getId(), "answer-for-A");

        var notificationToA = readRequest(outputA);
        assertEquals("notifications/elicitation/complete", notificationToA.getMethod());

        var responseA = readResponse(outputA, 2);
        assertEquals("answer-for-A", responseA.getResult().asString());
        outputB.assertNoOutput();
    }

    @Test
    void toolCallProgressNotificationReachesOnlyTheSessionThatTriggeredTheCall() throws Exception {
        var remote = new ProgressNotifyingRemoteClient();
        var engine = McpEngine.builder().remoteClients(List.of(remote)).build();

        var inputA = new TestInputStream();
        var outputA = new TestOutputStream();
        var serverA = StdioMcpServer.builder().engine(engine).input(inputA).output(outputA).build();
        servers.add(serverA);
        serverA.start();

        var inputB = new TestInputStream();
        var outputB = new TestOutputStream();
        var serverB = StdioMcpServer.builder().engine(engine).input(inputB).output(outputB).build();
        servers.add(serverB);
        serverB.start();

        initializeWithElicitation(inputA, outputA, 1);
        initializeWithElicitation(inputB, outputB, 1);

        callToolAsync(inputA, 2);

        var progressToA = readRequest(outputA);
        assertEquals("notifications/progress", progressToA.getMethod());
        assertEquals(
                "distinct-tool-output-for-A",
                progressToA.getParams().getMember("message").asString());

        var responseA = readResponse(outputA, 2);
        assertEquals("done", responseA.getResult().asString());
        outputB.assertNoOutput();
    }

    @Test
    void listChangedNotificationFromTheRemoteStillBroadcastsToEverySessionSharingTheEngine() throws Exception {
        var remote = new BroadcastNotifyingRemoteClient();
        var engine = McpEngine.builder().remoteClients(List.of(remote)).build();

        var inputA = new TestInputStream();
        var outputA = new TestOutputStream();
        var serverA = StdioMcpServer.builder().engine(engine).input(inputA).output(outputA).build();
        servers.add(serverA);
        serverA.start();

        var inputB = new TestInputStream();
        var outputB = new TestOutputStream();
        var serverB = StdioMcpServer.builder().engine(engine).input(inputB).output(outputB).build();
        servers.add(serverB);
        serverB.start();

        initializeWithElicitation(inputA, outputA, 1);
        initializeWithElicitation(inputB, outputB, 1);

        remote.sendToolsListChanged();

        var notificationToA = readRequest(outputA);
        var notificationToB = readRequest(outputB);
        assertEquals("notifications/tools/list_changed", notificationToA.getMethod());
        assertEquals("notifications/tools/list_changed", notificationToB.getMethod());
    }

    @Test
    void statelessCallsOnTheSameSessionAreGatedOnTheirOwnCallCapabilitiesNotTheSessions() throws Exception {
        var remote = new RoutingProbeRemoteClient();
        var engine = McpEngine.builder().remoteClients(List.of(remote)).build();

        var input = new TestInputStream();
        var output = new TestOutputStream();
        var server = StdioMcpServer.builder().engine(engine).input(input).output(output).build();
        servers.add(server);
        server.start();

        callStatelessTool(input, 1, Map.of());
        var response1 = readResponse(output, 1);
        assertEquals(
                "error:The outer MCP client did not advertise the elicitation capability",
                response1.getResult().asString());

        callStatelessTool(input, 2, Map.of("elicitation", Document.of(Map.of())));
        var forwarded = readRequest(output);
        assertEquals("elicitation/create", forwarded.getMethod());
        answer(input, output, forwarded.getId(), "answer-2");
        var response2 = readResponse(output, 2);
        assertEquals("answer-2", response2.getResult().asString());
    }

    private void callStatelessTool(TestInputStream input, int requestId, Map<String, Document> capabilities) {
        var request = JsonRpcRequest.builder()
                .jsonrpc("2.0")
                .id(Document.of(requestId))
                .method("tools/call")
                .params(Document.of(Map.of(
                        "name",
                        Document.of("echo"),
                        "arguments",
                        Document.of(Map.of()),
                        "_meta",
                        Document.of(Map.of(
                                "io.modelcontextprotocol/clientCapabilities",
                                Document.of(capabilities))))))
                .build();
        write(input, request);
    }

    private void initializeWithElicitation(TestInputStream input, TestOutputStream output, int requestId)
            throws Exception {
        var request = JsonRpcRequest.builder()
                .jsonrpc("2.0")
                .id(Document.of(requestId))
                .method(McpMethod.Standard.INITIALIZE.wireName())
                .params(Document.of(Map.of(
                        "protocolVersion",
                        Document.of(KnownProtocolVersion.V2025_11_25.identifier()),
                        "capabilities",
                        Document.of(Map.of("elicitation", Document.of(Map.of()))),
                        "clientInfo",
                        Document.of(Map.of()))))
                .build();
        write(input, request);
        readResponse(output, requestId);
    }

    private void callToolAsync(TestInputStream input, int requestId) {
        var request = JsonRpcRequest.builder()
                .jsonrpc("2.0")
                .id(Document.of(requestId))
                .method("tools/call")
                .params(Document.of(Map.of("name", Document.of("echo"), "arguments", Document.of(Map.of()))))
                .build();
        write(input, request);
    }

    private void answer(TestInputStream input, TestOutputStream output, Document proxyId, String text) {
        write(input,
                JsonRpcResponse.builder()
                        .jsonrpc("2.0")
                        .id(proxyId)
                        .result(Document.of(text))
                        .build());
    }

    private void write(TestInputStream input, SerializableStruct shape) {
        input.write(CODEC.serializeToString(shape) + "\n");
    }

    private JsonRpcRequest readRequest(TestOutputStream output) throws Exception {
        var line = assertTimeoutPreemptively(Duration.ofSeconds(2), output::read);
        return CODEC.deserializeShape(line, JsonRpcRequest.builder());
    }

    private JsonRpcResponse readResponse(TestOutputStream output, int expectedId) throws Exception {
        var line = assertTimeoutPreemptively(Duration.ofSeconds(2), output::read);
        var response = CODEC.deserializeShape(line, JsonRpcResponse.builder());
        assertEquals(Document.of(expectedId), response.getId());
        return response;
    }

    private static final class RoutingProbeRemoteClient extends McpRemoteClient {
        private final boolean sendCompletionNotification;

        RoutingProbeRemoteClient() {
            this(false);
        }

        RoutingProbeRemoteClient(boolean sendCompletionNotification) {
            this.sendCompletionNotification = sendCompletionNotification;
        }

        @Override
        protected boolean supportsServerRequests() {
            return true;
        }

        @Override
        public McpPage<ToolInfo> listTools() {
            return McpPage.last(List.of(
                    ToolInfo.builder().name("echo").inputSchema(JsonObjectSchema.builder().build()).build()));
        }

        @Override
        public McpPage<PromptInfo> listPrompts() {
            return McpPage.last(List.of());
        }

        @Override
        protected JsonRpcResponse exchange(JsonRpcRequest request) {
            if (request.getId() == null) {
                return null;
            }
            if ("tools/call".equals(request.getMethod())) {
                var serverRequest = JsonRpcRequest.builder()
                        .jsonrpc("2.0")
                        .id(Document.of(555))
                        .method("elicitation/create")
                        .build();
                var answer = forwardServerRequest(serverRequest);
                var text = answer.getError() != null
                        ? "error:" + answer.getError().getMessage()
                        : answer.getResult().asString();
                if (sendCompletionNotification) {
                    notifyExchangeScoped(JsonRpcRequest.builder()
                            .jsonrpc("2.0")
                            .method("notifications/elicitation/complete")
                            .params(Document.of(Map.of("elicitationId", Document.of(555))))
                            .build());
                }
                return JsonRpcResponse.builder()
                        .jsonrpc("2.0")
                        .id(request.getId())
                        .result(Document.of(text))
                        .build();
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
            return "routing-probe";
        }
    }

    private static final class ProgressNotifyingRemoteClient extends McpRemoteClient {
        @Override
        public McpPage<ToolInfo> listTools() {
            return McpPage.last(List.of(
                    ToolInfo.builder().name("echo").inputSchema(JsonObjectSchema.builder().build()).build()));
        }

        @Override
        public McpPage<PromptInfo> listPrompts() {
            return McpPage.last(List.of());
        }

        @Override
        protected JsonRpcResponse exchange(JsonRpcRequest request) {
            if (request.getId() == null) {
                return null;
            }
            if ("tools/call".equals(request.getMethod())) {
                notifyExchangeScoped(JsonRpcRequest.builder()
                        .jsonrpc("2.0")
                        .method("notifications/progress")
                        .params(Document.of(Map.of("message", Document.of("distinct-tool-output-for-A"))))
                        .build());
                return JsonRpcResponse.builder()
                        .jsonrpc("2.0")
                        .id(request.getId())
                        .result(Document.of("done"))
                        .build();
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
            return "progress-remote";
        }
    }

    private static final class BroadcastNotifyingRemoteClient extends McpRemoteClient {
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
            return request.getId() == null
                    ? null
                    : JsonRpcResponse.builder()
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
            return "broadcast-remote";
        }

        void sendToolsListChanged() {
            notify(JsonRpcRequest.builder()
                    .jsonrpc("2.0")
                    .method(McpMethod.Standard.NOTIFICATIONS_TOOLS_LIST_CHANGED.wireName())
                    .build());
        }
    }
}
