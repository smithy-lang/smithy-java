/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.mcp.server;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableShape;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.mcp.model.CallToolResult;
import software.amazon.smithy.java.mcp.model.TextContent;
import software.amazon.smithy.java.server.ConnectionInfo;
import software.amazon.smithy.java.server.RequestContext;

/**
 * Executes local and remote tool targets behind one blocking interface.
 */
final class McpToolExecutor {
    private final McpSources sources;
    private final McpWireCodec wireCodec;
    private final McpInterceptor interceptor;
    private final McpProtocolRegistry protocols;
    private final ToolFilter toolFilter;

    McpToolExecutor(
            McpSources sources,
            McpWireCodec wireCodec,
            McpInterceptor interceptor,
            McpProtocolRegistry protocols,
            ToolFilter toolFilter
    ) {
        this.sources = sources;
        this.wireCodec = wireCodec;
        this.interceptor = interceptor;
        this.protocols = protocols;
        this.toolFilter = toolFilter;
    }

    McpOutcome execute(McpCall.CallTool call, McpRequestContext requestContext) {
        var descriptor = sources.tool(call.name());
        if (descriptor == null
                || !toolFilter.allowTool(descriptor.serverId(), descriptor.info().getName())) {
            return new McpOutcome.Failure(
                    call.id(),
                    new McpError(-32602, "No such tool: " + call.name(), null));
        }

        var toolContext = new McpToolExecutionContext(
                call,
                requestContext,
                descriptor.serverId(),
                descriptor.target() instanceof McpToolDescriptor.RemoteTarget);
        McpOutcome outcome = null;
        RuntimeException error = null;
        try {
            interceptor.readBeforeToolCall(toolContext);
            call = interceptor.modifyBeforeToolCall(toolContext);
            toolContext = toolContext.withCall(call);
            outcome = invoke(descriptor, call, requestContext);
        } catch (RuntimeException e) {
            error = e;
        }

        try {
            interceptor.readAfterToolCall(toolContext, outcome, error);
        } catch (RuntimeException e) {
            if (error == null) {
                error = e;
            } else if (error != e) {
                error.addSuppressed(e);
            }
        }
        return interceptor.modifyAfterToolCall(toolContext, outcome, error);
    }

    private McpOutcome invoke(
            McpToolDescriptor descriptor,
            McpCall.CallTool call,
            McpRequestContext requestContext
    ) {
        return switch (descriptor.target()) {
            case McpToolDescriptor.LocalTarget local -> invokeLocal(descriptor, local, call, requestContext);
            case McpToolDescriptor.RemoteTarget remote -> invokeRemote(remote, call, requestContext);
        };
    }

    private McpOutcome invokeLocal(
            McpToolDescriptor descriptor,
            McpToolDescriptor.LocalTarget target,
            McpCall.CallTool call,
            McpRequestContext requestContext
    ) {
        var operation = target.operation();
        var adapter = sources.snapshot().documentAdapter();
        final SerializableShape input;
        try {
            var inputDocument = adapter.toSmithy(
                    call.arguments(),
                    operation.getApiOperation().inputSchema());
            input = inputDocument.asShape(operation.getApiOperation().inputBuilder());
        } catch (RuntimeException e) {
            var cause = unwrap(e);
            var message = cause.getMessage();
            if (message == null || message.isBlank()) {
                message = cause.getClass().getSimpleName();
            }
            throw new McpProtocolException(
                    -32602,
                    "Invalid arguments for tool " + call.name() + ": " + message);
        }

        final SerializableShape output;
        try {
            output = (SerializableShape) operation.handler()
                    .handle((SerializableStruct) input,
                            new ToolRequestContext(operation.getApiOperation(), requestContext.attributes()));
        } catch (RuntimeException e) {
            return toolFailure(call, e);
        }

        var outputDocument = adapter.fromSmithy(
                Document.of(output),
                operation.getApiOperation().outputSchema());
        var result = CallToolResult.builder()
                .content(List.of(TextContent.builder()
                        .text(McpJson.CODEC.serializeToString(outputDocument))
                        .build()));
        var protocol = protocols.require(requestContext.protocolVersion());
        if (protocol.supportsOutputSchema()) {
            result.structuredContent(outputDocument);
        }
        return new McpOutcome.Success(call.id(), Document.of(result.build()));
    }

    private McpOutcome invokeRemote(
            McpToolDescriptor.RemoteTarget target,
            McpCall.CallTool call,
            McpRequestContext requestContext
    ) {
        // Forward in the protocol the remote was set up with, not the caller's: a caller on a
        // newer or stateless revision must not push its version onto a remote that negotiated another.
        var protocol = sources.remoteProtocol(
                target.client(),
                protocols.require(requestContext.protocolVersion()));
        var forwarded = new McpCall.CallTool(
                call.id(),
                call.name(),
                call.arguments(),
                call.metadata().forwardedTo(protocol));
        return target.client()
                .forwarding(
                        protocol,
                        () -> wireCodec.decode(target.client().exchangeForwarded(wireCodec.encode(forwarded))));
    }

    private McpOutcome toolFailure(McpCall.CallTool call, RuntimeException exception) {
        var cause = unwrap(exception);
        var message = cause.getMessage();
        if (message == null || message.isBlank()) {
            message = cause.getClass().getSimpleName();
        }
        var result = CallToolResult.builder()
                .content(List.of(TextContent.builder().text(message).build()))
                .isError(true)
                .build();
        return new McpOutcome.Success(call.id(), Document.of(result));
    }

    private Throwable unwrap(Throwable exception) {
        return switch (exception) {
            case CompletionException completion when completion.getCause() != null ->
                completion.getCause();
            case ExecutionException execution when execution.getCause() != null ->
                execution.getCause();
            default -> exception;
        };
    }

    /**
     * The context given to a local operation handler: MCP tool calls have no connection, deadline or
     * authenticated identity of their own.
     */
    private static final class ToolRequestContext implements RequestContext {
        private final ApiOperation<?, ?> operation;
        private final Context attributes;
        private String requestId;

        ToolRequestContext(ApiOperation<?, ?> operation, Context attributes) {
            this.operation = operation;
            this.attributes = attributes;
        }

        @Override
        public String requestId() {
            if (requestId == null) {
                requestId = UUID.randomUUID().toString();
            }
            return requestId;
        }

        @Override
        public ApiOperation<?, ?> operation() {
            return operation;
        }

        @Override
        public Identity identity() {
            return null;
        }

        @Override
        public Duration remainingTime() {
            return null;
        }

        @Override
        public boolean isCancelled() {
            return Thread.currentThread().isInterrupted();
        }

        @Override
        public ConnectionInfo connection() {
            return ConnectionInfo.UNKNOWN;
        }

        @Override
        public Context attributes() {
            return attributes;
        }
    }
}
