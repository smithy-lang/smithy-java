/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.mcp.server;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.io.ByteBufferUtils;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.mcp.model.JsonRpcErrorResponse;
import software.amazon.smithy.java.mcp.model.JsonRpcRequest;
import software.amazon.smithy.java.mcp.model.JsonRpcResponse;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.model.shapes.ShapeType;
import software.amazon.smithy.utils.SmithyUnstableApi;

/**
 * MCP server using newline-delimited JSON-RPC over standard input and output.
 *
 * <p>Requests execute on virtual threads. Initialization is awaited before additional
 * input is dispatched so protocol negotiation cannot race later requests.
 */
@SmithyUnstableApi
public final class StdioMcpServer implements Server {
    private static final InternalLogger LOG = InternalLogger.getLogger(StdioMcpServer.class);
    private static final byte[] TOOLS_CHANGED = """
            {"jsonrpc":"2.0","method":"notifications/tools/list_changed"}
            """.getBytes(StandardCharsets.UTF_8);
    private static final Duration DEFAULT_SERVER_REQUEST_TIMEOUT = Duration.ofMinutes(5);

    private final McpEngine engine;
    private final Thread listener;
    private final InputStream input;
    private final OutputStream output;
    private final McpSession session;
    private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
    private final CountDownLatch done = new CountDownLatch(1);
    private final AtomicBoolean shuttingDown = new AtomicBoolean();
    private final Duration serverRequestTimeout;
    private final Map<String, CompletableFuture<JsonRpcResponse>> pendingServerRequests = new ConcurrentHashMap<>();
    private final AtomicLong serverRequestIds = new AtomicLong();

    StdioMcpServer(StdioMcpServerBuilder builder) {
        engine = builder.engine;
        session = engine.newSession();
        input = builder.input;
        output = builder.output;
        serverRequestTimeout = builder.serverRequestTimeout != null
                ? builder.serverRequestTimeout
                : DEFAULT_SERVER_REQUEST_TIMEOUT;
        listener = Thread.ofPlatform()
                .name("stdio-dispatcher")
                .daemon()
                .unstarted(() -> {
                    try {
                        listen();
                    } catch (RuntimeException e) {
                        LOG.error("Error handling MCP input", e);
                    } finally {
                        done.countDown();
                    }
                });
    }

    private void listen() {
        try (var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                final Document document;
                try {
                    document = McpJson.CODEC.createDeserializer(line.getBytes(StandardCharsets.UTF_8))
                            .readDocument();
                } catch (RuntimeException e) {
                    LOG.error("Error decoding MCP message", e);
                    write(parseError());
                    continue;
                }

                if (isServerRequestResponse(document)) {
                    handleServerRequestResponse(document);
                    continue;
                }

                final JsonRpcRequest request;
                try {
                    request = document.asShape(JsonRpcRequest.builder());
                } catch (RuntimeException e) {
                    LOG.error("Error decoding MCP request", e);
                    write(parseError());
                    continue;
                }

                var task = requests.submit(() -> handleRequest(request));
                if (McpMethod.Standard.INITIALIZE.wireName().equals(request.getMethod())) {
                    try {
                        task.get();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (ExecutionException e) {
                        LOG.error("Error dispatching MCP initialize request", e.getCause());
                    }
                }
            }
        } catch (IOException e) {
            if (!shuttingDown.get()) {
                LOG.error("Error reading MCP input", e);
            }
        } finally {
            failPendingServerRequests();
            requests.shutdown();
        }
    }

    private static boolean isServerRequestResponse(Document document) {
        try {
            return (document.isType(ShapeType.STRUCTURE) || document.isType(ShapeType.MAP))
                    && document.getMember("method") == null
                    && document.getMember("id") != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void handleServerRequestResponse(Document document) {
        final JsonRpcResponse response;
        try {
            response = document.asShape(JsonRpcResponse.builder());
        } catch (RuntimeException e) {
            LOG.warn("Dropping malformed MCP server-request response", e);
            return;
        }

        final String key;
        try {
            key = StdioMcpClient.requestKey(response.getId());
        } catch (RuntimeException e) {
            LOG.warn("Dropping MCP server-request response with an unsupported id type", e);
            return;
        }

        var pending = pendingServerRequests.remove(key);
        if (pending == null) {
            LOG.warn("Dropping MCP server-request response with an unknown id");
            return;
        }

        var toComplete = isValidResponseEnvelope(response)
                ? response
                : serverRequestError(response.getId(),
                        "Invalid MCP server-request response: exactly one of result or error is required");
        if (!pending.complete(toComplete)) {
            LOG.warn("MCP server-request response arrived after its request already completed");
        }
    }

    private static boolean isValidResponseEnvelope(JsonRpcResponse response) {
        return (response.getResult() != null) != (response.getError() != null);
    }

    /** Forwards a remote server request and restores its original request id. */
    JsonRpcResponse sendServerRequest(JsonRpcRequest request) {
        var upstreamId = request.getId();
        if (shuttingDown.get()) {
            return serverRequestError(upstreamId, "The MCP server is shutting down");
        }

        var proxyId = Document.of("server-request-" + serverRequestIds.incrementAndGet());
        var key = StdioMcpClient.requestKey(proxyId);
        var future = new CompletableFuture<JsonRpcResponse>();
        pendingServerRequests.put(key, future);

        write(request.toBuilder().id(proxyId).build());

        try {
            var response = future.get(serverRequestTimeout.toMillis(), TimeUnit.MILLISECONDS);
            return response.toBuilder().id(upstreamId).build();
        } catch (TimeoutException e) {
            return serverRequestError(upstreamId, "Timed out waiting for the outer MCP client to respond");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return serverRequestError(upstreamId, "Interrupted while waiting for the outer MCP client to respond");
        } catch (ExecutionException e) {
            return serverRequestError(upstreamId, "Failed while waiting for the outer MCP client to respond");
        } finally {
            pendingServerRequests.remove(key, future);
        }
    }

    private static JsonRpcResponse serverRequestError(Document id, String message) {
        return JsonRpcResponse.builder()
                .jsonrpc("2.0")
                .id(id)
                .error(JsonRpcErrorResponse.builder().code(-32001).message(message).build())
                .build();
    }

    private void failPendingServerRequests() {
        pendingServerRequests.forEach((key, future) -> future.complete(
                serverRequestError(null, "The MCP server is shutting down")));
    }

    private void handleRequest(JsonRpcRequest request) {
        var outcome = engine.execute(request, session, null, McpTransportContext.STDIO);
        var response = engine.encode(outcome);
        if (response != null) {
            write(response);
        }
    }

    public void refreshTools() {
        try {
            synchronized (output) {
                output.write(TOOLS_CHANGED);
                output.flush();
            }
        } catch (IOException e) {
            LOG.error("Failed to write tools-changed notification", e);
        }
    }

    public void addService(String id, Service service) {
        engine.addService(id, service);
        refreshTools();
    }

    public void addRemoteClient(McpRemoteClient client) {
        engine.addRemoteClient(client);
        refreshTools();
    }

    public boolean containsServer(String id) {
        return engine.containsServer(id);
    }

    private void write(SerializableStruct shape) {
        var bytes = McpJson.CODEC.serialize(shape);
        synchronized (output) {
            try {
                if (bytes.hasArray()) {
                    output.write(bytes.array(), bytes.arrayOffset() + bytes.position(), bytes.remaining());
                } else {
                    output.write(ByteBufferUtils.getBytes(bytes));
                }
                output.write('\n');
                output.flush();
            } catch (IOException e) {
                LOG.error("Error writing MCP output", e);
            }
        }
    }

    private JsonRpcResponse parseError() {
        return JsonRpcResponse.builder()
                .jsonrpc("2.0")
                .error(JsonRpcErrorResponse.builder()
                        .code(-32700)
                        .message("Parse error")
                        .build())
                .build();
    }

    @Override
    public void start() {
        engine.bindTransport(this::write, this::write);
        session.bindServerRequestSender(this::sendServerRequest);
        session.bindNotificationWriter(this::write);
        listener.start();
    }

    @Override
    public CompletableFuture<Void> shutdown() {
        if (shuttingDown.compareAndSet(false, true)) {
            requests.shutdownNow();
            failPendingServerRequests();
            engine.close();
            try {
                input.close();
            } catch (IOException e) {
                LOG.debug("Error closing MCP input during shutdown", e);
            }
            listener.interrupt();
            if (listener.getState() == Thread.State.NEW) {
                done.countDown();
            }
        }
        return CompletableFuture.runAsync(() -> {
            try {
                done.await();
                requests.awaitTermination(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new McpRemoteException("Interrupted while shutting down MCP server", e);
            }
        });
    }

    public void awaitCompletion() throws InterruptedException {
        done.await();
        requests.awaitTermination(30, TimeUnit.SECONDS);
    }

    public static StdioMcpServerBuilder builder() {
        return new StdioMcpServerBuilder();
    }
}
