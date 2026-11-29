/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.http.mock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.ServiceLoader;
import java.util.function.Function;
import java.util.stream.Collectors;
import software.amazon.smithy.java.client.core.ClientConfig;
import software.amazon.smithy.java.client.core.ClientPlugin;
import software.amazon.smithy.java.client.core.ClientProtocol;
import software.amazon.smithy.java.client.core.ClientTransport;
import software.amazon.smithy.java.client.core.MessageExchange;
import software.amazon.smithy.java.client.http.HttpClientProtocol;
import software.amazon.smithy.java.client.http.HttpMessageExchange;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SchemaIndex;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.ShapeBuilder;
import software.amazon.smithy.java.core.serde.Codec;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.java.endpoints.Endpoint;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.io.datastream.PooledDataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.OperationPlan;
import software.amazon.smithy.java.server.core.ServerCall;
import software.amazon.smithy.java.server.core.ServerPipeline;
import software.amazon.smithy.java.server.core.ServerProtocol;
import software.amazon.smithy.java.server.core.ServerProtocolProvider;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Provides mocking support for clients by overriding the transport entirely and wrapping and delegating to the
 * underlying protocol of the client.
 *
 * <p>The client must use an HTTP protocol that uses {@link HttpMessageExchange}.
 *
 * <p>The client is mocked at both the protocol and transport layer to allow for mocking HTTP responses and to
 * translate pre-made output shapes into HTTP responses using a {@link ServerProtocol} found on the classpath.
 * To use this automatic translation feature, each ServerProtocol must be on the classpath.
 *
 * <p>The requests that were sent and their corresponding inputs can be queried using {@link #getRequests()}, and
 * later cleared using {@link #clearRequests()}.
 */
public final class MockPlugin implements ClientPlugin {

    // Used to pass the required context from the wrapped protocol to the wrapped transport.
    private static final Context.Key<CurrentRequest> CURRENT_REQUEST = Context.key("CURRENT_REQUEST");

    private static final Map<ShapeId, ServerProtocolProvider> SERVER_PROTOCOL_PROVIDERS = ServiceLoader.load(
            ServerProtocolProvider.class,
            ServerProtocolProvider.class.getClassLoader())
            .stream()
            .map(ServiceLoader.Provider::get)
            .collect(Collectors.toMap(ServerProtocolProvider::protocolId, Function.identity()));

    private final List<Function<MatcherRequest, MockedResult>> matchers = new ArrayList<>();
    private final List<MockedRequest> requests = Collections.synchronizedList(new ArrayList<>());
    private final boolean trackRequests;

    private MockPlugin(Builder builder) {
        this.matchers.addAll(builder.matchers);
        this.trackRequests = builder.trackRequests;
    }

    /**
     * Create a new MockPlugin using a builder.
     *
     * @return the builder.
     */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    @SuppressWarnings("unchecked")
    public void configureClient(ClientConfig.Builder config) {
        config.protocol(new MockProtocol((ClientProtocol<HttpRequest, HttpResponse>) config.protocol()));
        config.transport(new MockTransport());
    }

    /**
     * Get the requests that have been intercepted by the plugin.
     *
     * @return the intercepted requests.
     */
    public List<MockedRequest> getRequests() {
        return List.copyOf(requests);
    }

    /**
     * Clear the received request list.
     */
    public void clearRequests() {
        requests.clear();
    }

    /**
     * Creates a MockPlugin.
     */
    public static final class Builder {
        private final List<Function<MatcherRequest, MockedResult>> matchers = new ArrayList<>();
        private boolean trackRequests = true;

        private Builder() {}

        /**
         * Create the plugin.
         *
         * @return the created MockPlugin.
         */
        public MockPlugin build() {
            return new MockPlugin(this);
        }

        /**
         * Set whether to track requests for later retrieval via {@link MockPlugin#getRequests()}.
         *
         * <p>Defaults to {@code true}. Set to {@code false} to avoid accumulating requests in
         * memory, which is useful for benchmarks or long-running tests.
         *
         * @param trackRequests whether to track requests.
         * @return the builder.
         */
        public Builder trackRequests(boolean trackRequests) {
            this.trackRequests = trackRequests;
            return this;
        }

        /**
         * Add a matcher that mocks the response if the matcher returns a non-null value.
         *
         * <p>If null is returned, then subsequent matchers will attempt to match and intercept the request. If no
         * matcher intercepts the request, {@link NoSuchElementException} is thrown.
         *
         * @param matcher Matcher that returns a result or null based on the request.
         * @return the builder.
         */
        public Builder addMatcher(Function<MatcherRequest, MockedResult> matcher) {
            matchers.add(matcher);
            return this;
        }

        /**
         * Add a queue of mocked results to the plugin.
         *
         * <p>This will add a matcher that unconditionally attempts to return a result from the queue. It is added in
         * order relative to other matchers, meaning it can be used after more specific matchers, or even used one
         * queue after the other to drain multiple queues.
         *
         * @param resultQueue Queue to add.
         * @return the builder.
         */
        public Builder addQueue(MockQueue resultQueue) {
            matchers.add(request -> resultQueue.poll());
            return this;
        }
    }

    private final class MockProtocol implements ClientProtocol<HttpRequest, HttpResponse> {
        private final ClientProtocol<HttpRequest, HttpResponse> delegate;

        MockProtocol(ClientProtocol<HttpRequest, HttpResponse> delegate) {
            this.delegate = delegate;
        }

        @Override
        public ShapeId id() {
            return delegate.id();
        }

        @Override
        public MessageExchange<HttpRequest, HttpResponse> messageExchange() {
            return delegate.messageExchange();
        }

        @Override
        public Codec payloadCodec() {
            return delegate.payloadCodec();
        }

        @Override
        public <I extends SerializableStruct, O extends SerializableStruct> HttpRequest createRequest(
                ApiOperation<I, O> operation,
                I input,
                Context context,
                SmithyUri endpoint
        ) {
            var currentRequest = new CurrentRequest(operation, new MockedRequest(input, null), delegate);
            context.put(CURRENT_REQUEST, currentRequest);
            return delegate.createRequest(operation, input, context, endpoint);
        }

        @Override
        public HttpRequest setServiceEndpoint(HttpRequest request, Endpoint endpoint) {
            return delegate.setServiceEndpoint(request, endpoint);
        }

        @Override
        public PooledDataStream pooledRequestBody(HttpRequest request) {
            return delegate.pooledRequestBody(request);
        }

        @Override
        public <I extends SerializableStruct, O extends SerializableStruct> O deserializeResponse(
                ApiOperation<I, O> operation,
                Context context,
                TypeRegistry typeRegistry,
                HttpRequest request,
                HttpResponse response
        ) {
            return delegate.deserializeResponse(operation, context, typeRegistry, request, response);
        }
    }

    private final class MockTransport implements ClientTransport<HttpRequest, HttpResponse> {
        @Override
        public MessageExchange<HttpRequest, HttpResponse> messageExchange() {
            return HttpMessageExchange.INSTANCE;
        }

        @Override
        public HttpResponse send(Context context, HttpRequest request) {
            var currentRequest = context.expect(CURRENT_REQUEST);

            // Update the current context value with the potentially changed request.
            currentRequest = currentRequest.withMessage(request);
            context.put(CURRENT_REQUEST, currentRequest);

            // Track the request here rather than when the request is created because this method is called
            // more often than the request creation method when retries happen.
            if (trackRequests) {
                requests.add(currentRequest.request().withRequest(HttpClientProtocol.retainRequest(request)));
            }

            MockedResult result = null;
            var matcherRequest = new MatcherRequest(
                    context,
                    currentRequest.operation(),
                    currentRequest.request().input(),
                    request);
            for (var matcher : matchers) {
                result = matcher.apply(matcherRequest);
                if (result != null) {
                    break;
                }
            }

            if (result == null) {
                throw new NoSuchElementException("No matcher matched input: " + currentRequest.request().input());
            }

            if (result instanceof MockedResult.Response res) {
                return res.response();
            } else if (result instanceof MockedResult.Error err) {
                var e = err.e();
                if (e instanceof RuntimeException re) {
                    throw re;
                } else {
                    sneakyThrows(e);
                } // ^ guaranteed to throw
            }

            if (result instanceof MockedResult.Output o) {
                return replyWithMockOutput(currentRequest, o);
            }

            throw new IllegalStateException("Unknown result type: " + result.getClass().getName());
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> E sneakyThrows(Throwable e) throws E {
        Throwable cause = e.getCause();
        if (cause != null) {
            throw (E) cause;
        }
        throw (E) e;
    }

    private HttpResponse replyWithMockOutput(CurrentRequest currentRequest, MockedResult.Output output) {
        // Use the explicitly provided protocol if set, otherwise use the server side of the client's protocol.
        var protocolId = output.protocol() != null ? output.protocol() : currentRequest.protocol().id();
        var provider = SERVER_PROTOCOL_PROVIDERS.get(protocolId);
        if (provider == null) {
            throw new IllegalArgumentException("No server protocol could be found for " + protocolId);
        }
        return reply(currentRequest.operation(), currentRequest.request(), protocolId, provider, output.output());
    }

    @SuppressWarnings("unchecked")
    private static <I extends SerializableStruct, O extends SerializableStruct> HttpResponse reply(
            ApiOperation<I, O> operation,
            MockedRequest request,
            ShapeId protocolId,
            ServerProtocolProvider provider,
            SerializableStruct output
    ) {
        // A one-operation service whose handler replies with the mocked output, or throws the mocked error.
        var service = Service.builder(operation.service().schema(), ANY_ERROR, SchemaIndex.compose())
                .protocols(protocolId)
                .operation(operation, (input, context) -> {
                    if (output instanceof RuntimeException e) {
                        throw e;
                    }
                    return (O) output;
                })
                .build();
        var config = Server.builder().addService(service).disableAuthentication().toConfig();
        var pipeline = ServerPipeline.create(config, List.of(new MockProtocolProvider(provider, request.input())));
        return InProcessExchange.call(pipeline, request.request());
    }

    /**
     * A service type registry that claims to contain every error, so that any mocked modeled error is serialized
     * rather than replaced with an internal failure.
     */
    private static final TypeRegistry ANY_ERROR = new TypeRegistry() {
        @Override
        public Class<? extends SerializableStruct> getShapeClass(ShapeId shapeId) {
            return null;
        }

        @Override
        public ShapeBuilder<?> createBuilder(ShapeId shapeId) {
            return null;
        }

        @Override
        public boolean contains(ShapeId shapeId) {
            return true;
        }
    };

    /**
     * Wraps a real server protocol so that the client's request is always routed to the mocked operation and the
     * input the client sent is used as-is; only the response is serialized by the real protocol.
     */
    private record MockProtocolProvider(ServerProtocolProvider delegate, SerializableStruct input)
            implements ServerProtocolProvider {
        @Override
        public ShapeId protocolId() {
            return delegate.protocolId();
        }

        @Override
        public int precedence() {
            return delegate.precedence();
        }

        @Override
        public ServerProtocol create(List<OperationPlan<?, ?>> plans) {
            var protocol = delegate.create(plans);
            var plan = plans.get(0);
            return new ServerProtocol() {
                @Override
                public ShapeId id() {
                    return protocol.id();
                }

                @Override
                public boolean claim(ServerCall call) {
                    return true;
                }

                @Override
                public OperationPlan<?, ?> route(ServerCall call) {
                    return plan;
                }

                @Override
                @SuppressWarnings("unchecked")
                public <I extends SerializableStruct> I deserializeInput(OperationPlan<I, ?> plan, ServerCall call) {
                    return (I) input;
                }

                @Override
                public <O extends SerializableStruct> void serializeOutput(
                        OperationPlan<?, O> plan,
                        ServerCall call,
                        O output
                ) {
                    protocol.serializeOutput(plan, call, output);
                }

                @Override
                public void serializeError(OperationPlan<?, ?> plan, ServerCall call, ModeledException error) {
                    protocol.serializeError(plan, call, error);
                }
            };
        }
    }
}
