/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.mcp.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.mcp.model.JsonRpcErrorResponse;
import software.amazon.smithy.java.mcp.model.JsonRpcRequest;
import software.amazon.smithy.java.mcp.model.JsonRpcResponse;
import software.amazon.smithy.java.mcp.model.ListPromptsResult;
import software.amazon.smithy.java.mcp.model.ListToolsResult;
import software.amazon.smithy.java.mcp.model.PromptInfo;
import software.amazon.smithy.java.mcp.model.ToolInfo;

class McpRemoteClientTest {

    private static final class FakeClient extends McpRemoteClient {
        private final List<JsonRpcRequest> requests = new ArrayList<>();
        private final List<JsonRpcResponse> responses;
        private int index;

        FakeClient(List<JsonRpcResponse> responses) {
            this.responses = responses;
        }

        @Override
        protected JsonRpcResponse exchange(JsonRpcRequest request) {
            requests.add(request);
            return responses.get(index++);
        }

        @Override
        public void start() {}

        @Override
        public void close() {}

        @Override
        public String name() {
            return "fake";
        }
    }

    @Test
    void toolsPaginationFetchesOnePageAtATime() {
        var client = new FakeClient(List.of(
                toolsResponse(List.of(tool("a"), tool("b")), "CURSOR1"),
                toolsResponse(List.of(tool("c"), tool("d")), "CURSOR2"),
                toolsResponse(List.of(tool("e")), null)));

        var first = client.listTools();
        assertEquals(List.of("a", "b"), names(first.items()));
        assertEquals(1, client.requests.size());
        assertNull(client.requests.getFirst().getParams());

        var second = first.nextPage().orElseThrow().fetch();
        assertEquals(List.of("c", "d"), names(second.items()));
        assertEquals(2, client.requests.size());
        assertEquals("CURSOR1", client.requests.get(1).getParams().getMember("cursor").asString());

        var third = second.nextPage().orElseThrow().fetch();
        assertEquals(List.of("e"), names(third.items()));
        assertFalse(third.nextPage().isPresent());
        assertEquals("CURSOR2", client.requests.get(2).getParams().getMember("cursor").asString());
    }

    @Test
    void promptsPaginationFetchesOnePageAtATime() {
        var client = new FakeClient(List.of(
                promptsResponse(List.of(prompt("p1")), "PC1"),
                promptsResponse(List.of(prompt("p2"), prompt("p3")), null)));

        var first = client.listPrompts();
        assertEquals(List.of("p1"), first.items().stream().map(PromptInfo::getName).toList());
        assertEquals(1, client.requests.size());

        var second = first.nextPage().orElseThrow().fetch();
        assertEquals(List.of("p2", "p3"), second.items().stream().map(PromptInfo::getName).toList());
        assertEquals("PC1", client.requests.get(1).getParams().getMember("cursor").asString());
    }

    @Test
    void forwardedRequestsUseClientOwnedIdsAndRestoreTheCallerId() {
        var client = new FakeClient(List.of(
                success(Document.of(Map.of())),
                success(Document.of(Map.of()))));
        var callerId = Document.of("shared-caller-id");
        var request = JsonRpcRequest.builder()
                .jsonrpc("2.0")
                .id(callerId)
                .method(McpMethod.Standard.PING.wireName())
                .build();

        var first = client.exchangeForwarded(request);
        var second = client.exchangeForwarded(request);

        assertEquals(callerId, first.getId());
        assertEquals(callerId, second.getId());
        assertFalse(client.requests.getFirst().getId().equals(callerId));
        assertFalse(client.requests.get(1).getId().equals(callerId));
        assertFalse(client.requests.getFirst().getId().equals(client.requests.get(1).getId()));
    }

    @Test
    void initializeUsesTheProtocolVersionNegotiatedByTheRemote() {
        var client = new McpRemoteClient() {
            @Override
            protected JsonRpcResponse exchange(JsonRpcRequest request) {
                if (McpHttpBinding.isInitialize(request)) {
                    return JsonRpcResponse.builder()
                            .jsonrpc("2.0")
                            .id(request.getId())
                            .result(Document.of(Map.of(
                                    "protocolVersion",
                                    Document.of(KnownProtocolVersion.V2025_03_26.identifier()))))
                            .build();
                }
                return null;
            }

            ProtocolVersion currentProtocolVersion() {
                return protocolVersion();
            }

            @Override
            public void start() {}

            @Override
            public void close() {}

            @Override
            public String name() {
                return "negotiating";
            }
        };
        var requested = BuiltInProtocols.protocol(KnownProtocolVersion.V2025_11_25);

        client.initialize(
                ignored -> {},
                ignored -> {},
                JsonRpcRequest.builder()
                        .jsonrpc("2.0")
                        .id(Document.of(1))
                        .method(McpMethod.Standard.INITIALIZE.wireName())
                        .params(Document.of(Map.of(
                                "protocolVersion",
                                Document.of(requested.id().identifier()))))
                        .build(),
                requested);

        assertEquals(KnownProtocolVersion.V2025_03_26, client.currentProtocolVersion());
        assertEquals(
                KnownProtocolVersion.V2025_11_25,
                client.usingProtocol(requested, client::currentProtocolVersion));
    }

    @Test
    void forwardServerRequestUsesTheRoutingBoundForTheCurrentCall() {
        var client = new FakeClient(List.of());
        var captured = new ArrayList<JsonRpcRequest>();
        var handlerResponse = success(Document.of("elicited"));
        var routing = new McpRemoteClient.ServerRequestRouting(
                request -> {
                    captured.add(request);
                    return handlerResponse;
                },
                Document.of(Map.of("elicitation", Document.of(Map.of()))),
                null);

        var serverRequest = JsonRpcRequest.builder()
                .jsonrpc("2.0")
                .id(Document.of(7))
                .method("elicitation/create")
                .build();

        var response = client.withServerRequestRouting(routing, () -> client.forwardServerRequest(serverRequest));

        assertEquals(List.of(serverRequest), captured);
        assertEquals(handlerResponse, response);
    }

    @Test
    void forwardServerRequestFailsClosedWithoutRoutingBound() {
        var client = new FakeClient(List.of());
        var serverRequest = JsonRpcRequest.builder()
                .jsonrpc("2.0")
                .id(Document.of(7))
                .method("elicitation/create")
                .build();

        var response = client.forwardServerRequest(serverRequest);

        assertEquals(Document.of(7), response.getId());
        assertFalse(client.requests.contains(serverRequest), "Must not forward to the remote server");
        assertTrue(response.getError().getMessage().contains("No outer MCP transport"));
    }

    @Test
    void forwardServerRequestFailsClosedWhenRoutingDidNotAdvertiseTheCapability() {
        var client = new FakeClient(List.of());
        var senderCalls = new ArrayList<JsonRpcRequest>();
        var routing = new McpRemoteClient.ServerRequestRouting(
                request -> {
                    senderCalls.add(request);
                    return success(Document.of(Map.of()));
                },
                Document.of(Map.of()),
                null);

        var serverRequest = JsonRpcRequest.builder()
                .jsonrpc("2.0")
                .id(Document.of(7))
                .method("elicitation/create")
                .build();

        var response = client.withServerRequestRouting(routing, () -> client.forwardServerRequest(serverRequest));

        assertTrue(senderCalls.isEmpty(), "Must not invoke the sender without the capability");
        assertEquals(Document.of(7), response.getId());
        assertTrue(response.getError().getMessage().contains("elicitation"));
    }

    @Test
    void forwardServerRequestRequiresAnId() {
        var client = new FakeClient(List.of());
        var notification = JsonRpcRequest.builder()
                .jsonrpc("2.0")
                .method("notifications/cancelled")
                .build();

        assertThrows(NullPointerException.class, () -> client.forwardServerRequest(notification));
    }

    @Test
    void concurrentRoutingsOnTheSameClientDoNotCrossTalk() throws Exception {
        var client = new FakeClient(List.of());
        var sessionACalls = new ArrayList<JsonRpcRequest>();
        var sessionBCalls = new ArrayList<JsonRpcRequest>();
        var routingA = new McpRemoteClient.ServerRequestRouting(
                request -> {
                    sessionACalls.add(request);
                    return success(Document.of("A-answer"));
                },
                Document.of(Map.of("elicitation", Document.of(Map.of()))),
                null);
        var routingB = new McpRemoteClient.ServerRequestRouting(
                request -> {
                    sessionBCalls.add(request);
                    return success(Document.of("B-answer"));
                },
                Document.of(Map.of("elicitation", Document.of(Map.of()))),
                null);

        var requestA = JsonRpcRequest.builder()
                .jsonrpc("2.0")
                .id(Document.of("from-A"))
                .method("elicitation/create")
                .build();
        var requestB = JsonRpcRequest.builder()
                .jsonrpc("2.0")
                .id(Document.of("from-B"))
                .method("elicitation/create")
                .build();
        var startA = new CountDownLatch(1);
        var startB = new CountDownLatch(1);
        var readyA = new CountDownLatch(1);
        var readyB = new CountDownLatch(1);

        try (var executor = Executors.newFixedThreadPool(2)) {
            var futureA = executor.submit(() -> client.withServerRequestRouting(routingA, () -> {
                readyA.countDown();
                await(startA);
                return client.forwardServerRequest(requestA);
            }));
            var futureB = executor.submit(() -> client.withServerRequestRouting(routingB, () -> {
                readyB.countDown();
                await(startB);
                return client.forwardServerRequest(requestB);
            }));

            assertTrue(readyA.await(2, TimeUnit.SECONDS));
            assertTrue(readyB.await(2, TimeUnit.SECONDS));
            startB.countDown();
            startA.countDown();

            assertEquals("A-answer", futureA.get(2, TimeUnit.SECONDS).getResult().asString());
            assertEquals("B-answer", futureB.get(2, TimeUnit.SECONDS).getResult().asString());
        }

        assertEquals(List.of(requestA), sessionACalls);
        assertEquals(List.of(requestB), sessionBCalls);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    @Test
    void modernProtocolMetadataIsRetainedAcrossToolPages() {
        var client = new FakeClient(List.of(
                toolsResponse(List.of(tool("FirstTool")), "next"),
                toolsResponse(List.of(tool("SecondTool")), null)));
        var modern = BuiltInProtocols.protocol(KnownProtocolVersion.V2026_07_28);

        var first = client.usingProtocol(modern, client::listTools);
        var second = first.nextPage().orElseThrow().fetch();

        assertEquals(List.of("FirstTool"), names(first.items()));
        assertEquals(List.of("SecondTool"), names(second.items()));
        for (var request : client.requests) {
            var metadata = request.getParams().getMember("_meta");
            assertEquals(
                    KnownProtocolVersion.V2026_07_28.identifier(),
                    metadata.getMember(McpWireNames.PROTOCOL_VERSION).asString());
            assertEquals(
                    Map.of(),
                    metadata.getMember(McpWireNames.CLIENT_CAPABILITIES).asStringMap());
        }
    }

    @Test
    void blankCursorEndsListing() {
        var client = new FakeClient(List.of(toolsResponse(List.of(tool("a")), "")));

        var page = client.listTools();

        assertFalse(page.nextPage().isPresent());
        assertEquals(1, client.requests.size());
    }

    @Test
    void laterPageErrorsAreDeferredUntilContinuationIsInvoked() {
        var client = new FakeClient(List.of(
                toolsResponse(List.of(tool("a")), "next"),
                errorResponse("boom")));

        var first = client.listTools();
        assertEquals(List.of("a"), names(first.items()));

        var error = assertThrows(
                McpRemoteException.class,
                () -> first.nextPage().orElseThrow().fetch());
        assertTrue(error.getMessage().contains("boom"));
    }

    @Test
    void repeatedCursorFailsWhenTheContinuationIsInvoked() {
        var client = new FakeClient(List.of(
                toolsResponse(List.of(tool("FirstTool")), "same"),
                toolsResponse(List.of(tool("SecondTool")), "same")));

        var first = client.listTools();

        var error = assertThrows(
                McpRemoteException.class,
                () -> first.nextPage().orElseThrow().fetch());
        assertTrue(error.getMessage().contains("repeated cursor"));
        assertEquals(2, client.requests.size());
    }

    @Test
    void cachedContinuationCanStartIndependentPaginationTraversals() {
        var client = new FakeClient(List.of(
                toolsResponse(List.of(tool("FirstTool")), "cursor1"),
                toolsResponse(List.of(tool("SecondTool")), "cursor2"),
                toolsResponse(List.of(tool("SecondTool")), "cursor2")));

        var first = client.listTools();
        var continuation = first.nextPage().orElseThrow();

        var firstBranch = continuation.fetch();
        var secondBranch = continuation.fetch();

        assertEquals(List.of("SecondTool"), names(firstBranch.items()));
        assertEquals(List.of("SecondTool"), names(secondBranch.items()));
        assertTrue(firstBranch.nextPage().isPresent());
        assertTrue(secondBranch.nextPage().isPresent());
        assertEquals("cursor1", client.requests.get(1).getParams().getMember("cursor").asString());
        assertEquals("cursor1", client.requests.get(2).getParams().getMember("cursor").asString());
    }

    @Test
    void listingStopsBeforeFetchingMoreThanThePageLimit() {
        var responses = IntStream.range(0, 1_000)
                .mapToObj(index -> toolsResponse(
                        List.of(tool("Tool" + index)),
                        "cursor" + index))
                .toList();
        var client = new FakeClient(responses);

        var page = client.listTools();
        for (int index = 1; index < 1_000; index++) {
            page = page.nextPage().orElseThrow().fetch();
        }

        var lastPage = page;
        var error = assertThrows(
                McpRemoteException.class,
                () -> lastPage.nextPage().orElseThrow().fetch());
        assertTrue(error.getMessage().contains("maximum of 1000 pages"));
        assertEquals(1_000, client.requests.size());
    }

    @Test
    void missingResultProducesAnActionableRemoteError() {
        var client = new FakeClient(List.of(JsonRpcResponse.builder()
                .jsonrpc("2.0")
                .id(Document.of(1))
                .build()));

        var error = assertThrows(McpRemoteException.class, client::listTools);

        assertTrue(error.getMessage().contains("listing tools"));
        assertTrue(error.getMessage().contains("did not contain a result"));
    }

    @Test
    void pageItemsAreImmutable() {
        var client = new FakeClient(List.of(toolsResponse(List.of(tool("a")), null)));

        var page = client.listTools();

        assertThrows(UnsupportedOperationException.class, () -> page.items().add(tool("b")));
    }

    private static List<String> names(List<ToolInfo> tools) {
        return tools.stream().map(ToolInfo::getName).toList();
    }

    private static ToolInfo tool(String name) {
        return ToolInfo.builder().name(name).build();
    }

    private static PromptInfo prompt(String name) {
        return PromptInfo.builder().name(name).build();
    }

    private static JsonRpcResponse toolsResponse(List<ToolInfo> tools, String nextCursor) {
        var result = ListToolsResult.builder().tools(tools);
        if (nextCursor != null) {
            result.nextCursor(nextCursor);
        }
        return success(Document.of(result.build()));
    }

    private static JsonRpcResponse promptsResponse(List<PromptInfo> prompts, String nextCursor) {
        var result = ListPromptsResult.builder().prompts(prompts);
        if (nextCursor != null) {
            result.nextCursor(nextCursor);
        }
        return success(Document.of(result.build()));
    }

    private static JsonRpcResponse success(Document result) {
        return JsonRpcResponse.builder()
                .jsonrpc("2.0")
                .id(Document.of(1))
                .result(result)
                .build();
    }

    private static JsonRpcResponse errorResponse(String message) {
        return JsonRpcResponse.builder()
                .jsonrpc("2.0")
                .id(Document.of(1))
                .error(JsonRpcErrorResponse.builder().code(-32000).message(message).build())
                .build();
    }
}
