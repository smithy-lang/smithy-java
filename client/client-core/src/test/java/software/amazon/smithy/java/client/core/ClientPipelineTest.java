/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.core;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.FieldSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.smithy.java.auth.api.SignResult;
import software.amazon.smithy.java.auth.api.Signer;
import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.java.auth.api.identity.IdentityResolver;
import software.amazon.smithy.java.auth.api.identity.IdentityResult;
import software.amazon.smithy.java.auth.api.identity.TokenIdentity;
import software.amazon.smithy.java.aws.client.restjson.RestJsonClientProtocol;
import software.amazon.smithy.java.client.core.auth.scheme.AuthScheme;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeOption;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeResolver;
import software.amazon.smithy.java.client.core.error.ConnectTimeoutException;
import software.amazon.smithy.java.client.core.error.TransportSocketTimeout;
import software.amazon.smithy.java.client.core.interceptors.ClientInterceptor;
import software.amazon.smithy.java.client.core.interceptors.InputHook;
import software.amazon.smithy.java.client.core.interceptors.OutputHook;
import software.amazon.smithy.java.client.core.interceptors.RequestHook;
import software.amazon.smithy.java.client.core.interceptors.ResponseHook;
import software.amazon.smithy.java.client.http.JavaHttpClientTransport;
import software.amazon.smithy.java.client.http.mock.MockPlugin;
import software.amazon.smithy.java.client.http.mock.MockQueue;
import software.amazon.smithy.java.client.http.mock.MockedResult;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.error.CallException;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.Codec;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.core.serde.event.EventStream;
import software.amazon.smithy.java.core.serde.event.Frame;
import software.amazon.smithy.java.core.serde.event.FrameProcessor;
import software.amazon.smithy.java.dynamicclient.DynamicClient;
import software.amazon.smithy.java.endpoints.Endpoint;
import software.amazon.smithy.java.endpoints.EndpointAuthScheme;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.datastream.PooledDataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.retries.StandardRetryStrategy;
import software.amazon.smithy.java.retries.api.AcquireInitialTokenRequest;
import software.amazon.smithy.java.retries.api.AcquireInitialTokenResponse;
import software.amazon.smithy.java.retries.api.RecordSuccessRequest;
import software.amazon.smithy.java.retries.api.RecordSuccessResponse;
import software.amazon.smithy.java.retries.api.RefreshRetryTokenRequest;
import software.amazon.smithy.java.retries.api.RefreshRetryTokenResponse;
import software.amazon.smithy.java.retries.api.RetryInfo;
import software.amazon.smithy.java.retries.api.RetrySafety;
import software.amazon.smithy.java.retries.api.RetryStrategy;
import software.amazon.smithy.java.retries.api.RetryToken;
import software.amazon.smithy.java.retries.api.TokenAcquisitionFailedException;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.shapes.ShapeId;

public class ClientPipelineTest {

    private static final Model MODEL = Model.assembler()
            .addUnparsedModel("test.smithy", """
                    $version: "2"
                    namespace smithy.example

                    @aws.protocols#restJson1
                    service Sprockets {
                        operations: [GetSprocket]
                        errors: [ServiceFooError]
                    }

                    @http(method: "POST", uri: "/s")
                    operation GetSprocket {
                        input := {
                            id: String
                        }
                        output := {
                            id: String
                        }
                        errors: [InvalidSprocketId]
                    }

                    @error("client")
                    @httpError(429)
                    @retryable
                    structure InvalidSprocketId {}

                    @error("server")
                    @httpError(500)
                    structure ServiceFooError {}
                    """)
            .discoverModels()
            .assemble()
            .unwrap();

    // These cases use the same expectations on the merge base and the PR head. The control cases
    // pin existing behavior, and the failure cases pin the intended behavior on the changed paths.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void differentialFirstAttemptPreservesHeaders(boolean removeContentType) throws IOException {
        var trace = new ArrayList<String>();
        var queue = new MockQueue().enqueue(differentialSuccessResponse());
        var mock = MockPlugin.builder().addQueue(queue).build();
        var payload = "{\"id\":\"1\"}";
        var client = differentialClient(mock, "/")
                .addInterceptor(new ClientInterceptor() {
                    @Override
                    public <RequestT> RequestT modifyBeforeRetryLoop(RequestHook<?, ?, RequestT> hook) {
                        var request = ((HttpRequest) hook.request()).toModifiable();
                        request.setBody(DataStream.ofString(payload, "application/json"));
                        if (removeContentType) {
                            request.headers().removeHeader("content-type");
                        }
                        return hook.asRequestType(request);
                    }
                })
                .addInterceptor(recordingInterceptor(trace))
                .retryStrategy(RetryStrategy.noRetries())
                .build();

        var output = client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        assertThat(output.getMember("id").asString(), equalTo("1"));
        assertThat(trace, equalTo(SUCCESSFUL_COMPLETION_TRACE));
        assertThat(mock.getRequests(), hasSize(1));
        var request = mock.getRequests().getFirst().request();
        assertThat(request.method(), equalTo("POST"));
        assertThat(request.uri().getPath(), equalTo("/s"));
        try (var body = request.body().asInputStream()) {
            assertThat(new String(body.readAllBytes(), StandardCharsets.UTF_8), equalTo(payload));
        }
        Assertions.assertEquals(removeContentType ? null : "application/json", request.headers().contentType());
    }

    @ParameterizedTest
    @CsvSource({
            "/, false, /s",
            "/prefix, false, /prefix/s",
            "/prefix, true, /prefix/s"
    })
    public void differentialTransportRetryUsesOriginalPath(
            String endpointPath,
            boolean wrapProtocol,
            String expectedPath
    ) {
        var service = ShapeId.from("smithy.example#Sprockets");
        ClientProtocol<HttpRequest, HttpResponse> protocol = new RestJsonClientProtocol(service);
        if (wrapProtocol) {
            protocol = new CapturingProtocol(protocol, new ArrayList<>(), new ArrayList<>());
        }
        var trace = new ArrayList<String>();
        var queue = new MockQueue()
                .enqueueError(new ConnectException("first send"))
                .enqueue(differentialSuccessResponse());
        var mock = MockPlugin.builder().addQueue(queue).build();
        var client = differentialClient(mock, endpointPath)
                .protocol(protocol)
                .addInterceptor(recordingInterceptor(trace))
                .retryStrategy(differentialRetryStrategy(trace))
                .build();

        var output = client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        assertThat(output.getMember("id").asString(), equalTo("1"));
        var expected = new ArrayList<>(List.of(
                "modifyBeforeAttemptCompletion:ConnectTimeoutException",
                "readAfterAttempt:ConnectTimeoutException",
                "refreshRetryToken:ConnectTimeoutException"));
        expected.addAll(SUCCESSFUL_COMPLETION_TRACE);
        assertThat(trace, equalTo(expected));
        var paths = mock.getRequests().stream().map(request -> request.request().uri().getPath()).toList();
        assertThat(paths, contains(expectedPath, expectedPath));
    }

    @Test
    public void differentialPostResponseRetryReleasesFirstBody() {
        var closed = new AtomicBoolean();
        var closedBeforeAttempt = new ArrayList<Boolean>();
        var closedInCompletion = new ArrayList<Boolean>();
        var trace = new ArrayList<String>();
        var stream = new ByteArrayInputStream(new byte[] {1}) {
            @Override
            public void close() {
                closed.set(true);
            }
        };
        var queue = new MockQueue()
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofInputStream(stream))
                        .toUnmodifiable())
                .enqueue(differentialSuccessResponse());
        var mock = MockPlugin.builder().addQueue(queue).build();
        var client = differentialClient(mock, "/")
                .addInterceptor(recordingInterceptor(trace))
                .addInterceptor(new ClientInterceptor() {
                    @Override
                    public void readBeforeAttempt(RequestHook<?, ?, ?> hook) {
                        closedBeforeAttempt.add(closed.get());
                    }

                    @Override
                    public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {
                        if (closedBeforeAttempt.size() == 1) {
                            throw new CallException("first response rejected");
                        }
                    }

                    @Override
                    public void readAfterAttempt(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {
                        if (error != null) {
                            closedInCompletion.add(closed.get());
                        }
                    }
                })
                .retryStrategy(differentialRetryStrategy(trace))
                .build();

        var output = client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        assertThat(output.getMember("id").asString(), equalTo("1"));
        assertThat(mock.getRequests(), hasSize(2));
        var expected = new ArrayList<>(List.of(
                "readAfterTransmit",
                "modifyBeforeAttemptCompletion:CallException",
                "readAfterAttempt:CallException",
                "refreshRetryToken:CallException"));
        expected.addAll(SUCCESSFUL_COMPLETION_TRACE);
        assertThat(trace, equalTo(expected));
        assertThat("Response body still open during failed attempt completion", closedInCompletion, contains(false));
        assertThat("Response body closed before each attempt", closedBeforeAttempt, contains(false, true));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void differentialPostResponseRetryRespectsReplacementBodyReplayability(boolean replayable) {
        var payload = "{\"id\":\"1\"}";
        var bytes = payload.getBytes(StandardCharsets.UTF_8);
        var requestBody = replayable
                ? DataStream.ofBytes(bytes, "application/json")
                : DataStream.ofInputStream(new ByteArrayInputStream(bytes), "application/json", bytes.length);
        var sentBodies = new ArrayList<String>();
        var retryTrace = new ArrayList<String>();
        var mock = MockPlugin.builder()
                .addMatcher(exchange -> {
                    try (var body = exchange.request().body().asInputStream()) {
                        sentBodies.add(new String(body.readAllBytes(), StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    return new MockedResult.Response(differentialSuccessResponse());
                })
                .build();
        var failure = new CallException("first response rejected");
        var client = differentialClient(mock, "/")
                .addInterceptor(new ClientInterceptor() {
                    @Override
                    public <RequestT> RequestT modifyBeforeRetryLoop(RequestHook<?, ?, RequestT> hook) {
                        var request = ((HttpRequest) hook.request()).toModifiable();
                        return hook.asRequestType(request.setBody(requestBody));
                    }

                    @Override
                    public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {
                        if (sentBodies.size() == 1) {
                            throw failure;
                        }
                    }
                })
                .retryStrategy(differentialRetryStrategy(retryTrace))
                .build();
        var input = Document.ofObject(Map.of("id", "1"));

        if (replayable) {
            var output = client.call("GetSprocket", input);

            assertThat(output.getMember("id").asString(), equalTo("1"));
            assertThat(sentBodies, contains(payload, payload));
            assertThat(retryTrace, contains("refreshRetryToken:CallException"));
        } else {
            var thrown = Assertions.assertThrows(RuntimeException.class,
                    () -> client.call("GetSprocket", input));

            Assertions.assertAll(
                    () -> Assertions.assertSame(failure, thrown),
                    () -> assertThat(mock.getRequests(), hasSize(1)),
                    () -> assertThat(sentBodies, contains(payload)),
                    () -> assertThat(retryTrace, hasSize(0)));
        }
    }

    @Test
    public void differentialCompletionHooksSeeReplacementResponse() {
        var transportClosed = new AtomicBoolean();
        var replacementClosed = new AtomicBoolean();
        var original = HttpResponse.create()
                .setStatusCode(200)
                .setBody(closeTrackingBody(transportClosed))
                .toUnmodifiable();
        var replacement = HttpResponse.create()
                .setStatusCode(202)
                .setBody(closeTrackingBody(replacementClosed))
                .toUnmodifiable();
        var statusCodes = new ArrayList<Integer>();
        var failure = new CallException("failed before deserialization");
        var queue = new MockQueue().enqueue(original);
        var mock = MockPlugin.builder().addQueue(queue).build();
        var client = differentialClient(mock, "/")
                .addInterceptor(new ClientInterceptor() {
                    @Override
                    public <ResponseT> ResponseT modifyBeforeDeserialization(ResponseHook<?, ?, ?, ResponseT> hook) {
                        return hook.asResponseType(replacement);
                    }

                    @Override
                    public void readBeforeDeserialization(ResponseHook<?, ?, ?, ?> hook) {
                        statusCodes.add(((HttpResponse) hook.response()).statusCode());
                        throw failure;
                    }

                    @Override
                    public void readAfterAttempt(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {
                        statusCodes.add(((HttpResponse) hook.response()).statusCode());
                    }

                    @Override
                    public void readAfterExecution(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {
                        statusCodes.add(((HttpResponse) hook.response()).statusCode());
                        Assertions.assertFalse(transportClosed.get());
                        Assertions.assertFalse(replacementClosed.get());
                    }
                })
                .retryStrategy(RetryStrategy.noRetries())
                .build();

        var thrown = Assertions.assertThrows(CallException.class,
                () -> client.call("GetSprocket", Document.ofObject(Map.of("id", "1"))));

        Assertions.assertSame(failure, thrown);
        assertThat(statusCodes, contains(202, 202, 202));
        Assertions.assertTrue(transportClosed.get());
        Assertions.assertTrue(replacementClosed.get());
    }

    private static DataStream closeTrackingBody(AtomicBoolean closed) {
        return DataStream.ofInputStream(new ByteArrayInputStream(new byte[] {1}) {
            @Override
            public void close() {
                closed.set(true);
            }
        });
    }

    private static final List<String> SUCCESSFUL_COMPLETION_TRACE = List.of(
            "readAfterTransmit",
            "modifyBeforeAttemptCompletion:null",
            "readAfterAttempt:null",
            "modifyBeforeCompletion:null",
            "readAfterExecution:null");

    private static DynamicClient.Builder differentialClient(MockPlugin mock, String endpointPath) {
        var service = ShapeId.from("smithy.example#Sprockets");
        return DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .protocol(new RestJsonClientProtocol(service))
                .addPlugin(mock)
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081" + endpointPath))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH);
    }

    private static HttpResponse differentialSuccessResponse() {
        return HttpResponse.create()
                .setStatusCode(200)
                .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                .toUnmodifiable();
    }

    private static RetryStrategy differentialRetryStrategy(List<String> trace) {
        return new DelegatingRetryStrategy(retryingStrategy(2)) {
            @Override
            public RefreshRetryTokenResponse refreshRetryToken(RefreshRetryTokenRequest request) {
                trace.add("refreshRetryToken:" + request.failure().getClass().getSimpleName());
                return super.refreshRetryToken(request);
            }
        };
    }

    @Test
    public void canShortCircuitRequests() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .protocol(new RestJsonClientProtocol(service))
                .transport(new JavaHttpClientTransport())
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .retryStrategy(new RetryStrategy() {
                    @Override
                    public AcquireInitialTokenResponse acquireInitialToken(AcquireInitialTokenRequest request) {
                        throw new TokenAcquisitionFailedException("Short circuit");
                    }

                    @Override
                    public RefreshRetryTokenResponse refreshRetryToken(RefreshRetryTokenRequest request) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public RecordSuccessResponse recordSuccess(RecordSuccessRequest request) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public int maxAttempts() {
                        return 1;
                    }

                    @Override
                    public Builder toBuilder() {
                        throw new UnsupportedOperationException();
                    }
                })
                .build();

        var e = Assertions.assertThrows(TokenAcquisitionFailedException.class, () -> client.call("GetSprocket"));

        assertThat(e.getMessage(), equalTo("Short circuit"));
    }

    @Test
    public void canRetryRequests() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var calls = new ArrayList<>();
        var responseErrorCodes = new ArrayList<String>();

        var mockQueue = new MockQueue()
                .enqueue(
                        HttpResponse.create()
                                .setStatusCode(429)
                                .setBody(DataStream.ofString("{\"__type\":\"ExpiredToken\"}"))
                                .toUnmodifiable())
                .enqueue(
                        HttpResponse.create()
                                .setStatusCode(200)
                                .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                                .toUnmodifiable());
        var mock = MockPlugin.builder().addQueue(mockQueue).build();

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(mock)
                .addInterceptor(new ClientInterceptor() {
                    @Override
                    public void readAfterAttempt(
                            OutputHook<?, ?, ?, ?> hook,
                            RuntimeException error
                    ) {
                        responseErrorCodes.add(hook.context().get(CallContext.RESPONSE_ERROR_CODE));
                    }
                })
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .retryStrategy(new RetryStrategy() {
                    @Override
                    public AcquireInitialTokenResponse acquireInitialToken(AcquireInitialTokenRequest request) {
                        calls.add("Acquire");
                        return new AcquireInitialTokenResponse(new Token(0), Duration.ZERO);
                    }

                    @Override
                    public RefreshRetryTokenResponse refreshRetryToken(RefreshRetryTokenRequest request) {
                        calls.add("Refresh");
                        if (request.token() instanceof Token t) {
                            return new RefreshRetryTokenResponse(new Token(t.retry + 1), Duration.ZERO);
                        }
                        throw new IllegalArgumentException();
                    }

                    @Override
                    public RecordSuccessResponse recordSuccess(RecordSuccessRequest request) {
                        if (request.token() instanceof Token t) {
                            calls.add("Success: " + t.retry);
                            return new RecordSuccessResponse(request.token());
                        } else {
                            throw new IllegalArgumentException();
                        }
                    }

                    @Override
                    public int maxAttempts() {
                        return 3;
                    }

                    @Override
                    public Builder toBuilder() {
                        throw new UnsupportedOperationException();
                    }
                })
                .build();

        var response = client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        assertThat(mockQueue.remaining(), is(0));
        assertThat(response.getMember("id").asString(), equalTo("1"));
        assertThat(response, instanceOf(Document.class));
        assertThat(calls, contains("Acquire", "Refresh", "Success: 1"));
        assertThat(responseErrorCodes.size(), equalTo(2));
        assertThat(responseErrorCodes.get(0), equalTo("ExpiredToken"));
        Assertions.assertNull(responseErrorCodes.get(1));
    }

    @Test
    public void skipsAuthSchemePropertyResolutionWhenIdentityResolverIsUnavailable() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var unavailableSchemeId = ShapeId.from("smithy.test#unavailableAuth");
        var fallbackSchemeId = ShapeId.from("smithy.test#fallbackAuth");
        var fallbackSigned = new AtomicReference<Boolean>(false);

        var fallbackScheme = AuthScheme.of(
                fallbackSchemeId,
                HttpRequest.class,
                Identity.class,
                (request, identity, properties) -> {
                    fallbackSigned.set(true);
                    return new SignResult<>(request);
                });

        var mockQueue = new MockQueue()
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                        .toUnmodifiable());
        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(MockPlugin.builder().addQueue(mockQueue).build())
                .endpointResolver(EndpointResolver.staticEndpoint("https://example.com"))
                .authSchemeResolver(params -> List.of(
                        new AuthSchemeOption(unavailableSchemeId),
                        new AuthSchemeOption(fallbackSchemeId)))
                .putSupportedAuthSchemes(
                        new PropertiesFailingAuthScheme(unavailableSchemeId),
                        fallbackScheme)
                .addIdentityResolver(identityResolver(new Identity() {}))
                .build();

        client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        assertThat(fallbackSigned.get(), is(true));
    }

    @Test
    public void authSchemeOptionOverridesAreMergedOverSchemeProperties() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var schemeId = ShapeId.from("smithy.test#propertiesAuth");
        var BASE_KEY = Context.<String>key("scheme-only");
        var SHARED_KEY = Context.<String>key("scheme-and-option");
        var IDENTITY_KEY = Context.<String>key("identity-option-only");
        var SIGNER_KEY = Context.<String>key("signer-option-only");

        var capturedIdentityProperties = new AtomicReference<Context>();
        var capturedSignerProperties = new AtomicReference<Context>();
        var scheme = new PropertiesAuthScheme(schemeId, BASE_KEY, SHARED_KEY, capturedSignerProperties);

        var identityOverrides = Context.create()
                .put(SHARED_KEY, "identity-override")
                .put(IDENTITY_KEY, "identity-only");
        var signerOverrides = Context.create()
                .put(SHARED_KEY, "signer-override")
                .put(SIGNER_KEY, "signer-only");

        var mockQueue = new MockQueue()
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                        .toUnmodifiable());
        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(MockPlugin.builder().addQueue(mockQueue).build())
                .endpointResolver(EndpointResolver.staticEndpoint("https://example.com"))
                .authSchemeResolver(
                        params -> List.of(new AuthSchemeOption(schemeId, identityOverrides, signerOverrides)))
                .putSupportedAuthSchemes(scheme)
                .addIdentityResolver(capturingIdentityResolver(capturedIdentityProperties))
                .build();

        client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        var identityProperties = capturedIdentityProperties.get();
        assertThat(identityProperties.get(BASE_KEY), equalTo("scheme"));
        assertThat(identityProperties.get(SHARED_KEY), equalTo("identity-override"));
        assertThat(identityProperties.get(IDENTITY_KEY), equalTo("identity-only"));
        Assertions.assertNull(identityProperties.get(SIGNER_KEY));

        var signerProperties = capturedSignerProperties.get();
        assertThat(signerProperties.get(BASE_KEY), equalTo("scheme"));
        assertThat(signerProperties.get(SHARED_KEY), equalTo("signer-override"));
        assertThat(signerProperties.get(SIGNER_KEY), equalTo("signer-only"));
        Assertions.assertNull(signerProperties.get(IDENTITY_KEY));
    }

    @Test
    public void authSchemeOptionWithoutOverridesPassesSchemePropertiesThrough() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var schemeId = ShapeId.from("smithy.test#propertiesAuth");
        var BASE_KEY = Context.<String>key("scheme-only");
        var SHARED_KEY = Context.<String>key("scheme-and-option");

        var capturedIdentityProperties = new AtomicReference<Context>();
        var capturedSignerProperties = new AtomicReference<Context>();
        var scheme = new PropertiesAuthScheme(schemeId, BASE_KEY, SHARED_KEY, capturedSignerProperties);

        var mockQueue = new MockQueue()
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                        .toUnmodifiable());
        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(MockPlugin.builder().addQueue(mockQueue).build())
                .endpointResolver(EndpointResolver.staticEndpoint("https://example.com"))
                .authSchemeResolver(params -> List.of(new AuthSchemeOption(schemeId)))
                .putSupportedAuthSchemes(scheme)
                .addIdentityResolver(capturingIdentityResolver(capturedIdentityProperties))
                .build();

        client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        Assertions.assertSame(scheme.lastIdentityProperties, capturedIdentityProperties.get());
        Assertions.assertSame(scheme.lastSignerProperties, capturedSignerProperties.get());
        assertThat(capturedIdentityProperties.get().get(BASE_KEY), equalTo("scheme"));
        assertThat(capturedIdentityProperties.get().get(SHARED_KEY), equalTo("scheme"));
        assertThat(capturedSignerProperties.get().get(BASE_KEY), equalTo("scheme"));
        assertThat(capturedSignerProperties.get().get(SHARED_KEY), equalTo("scheme"));
    }

    @Test
    public void laterAuthSchemeRegistrationReplacesEarlierRegistration() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var schemeId = ShapeId.from("smithy.test#replaceableAuth");
        var first = AuthScheme.of(
                schemeId,
                HttpRequest.class,
                Identity.class,
                (request, identity, properties) -> new SignResult<>(request));
        var replacement = AuthScheme.of(
                schemeId,
                HttpRequest.class,
                Identity.class,
                (request, identity, properties) -> new SignResult<>(request));

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(MockPlugin.builder().addQueue(new MockQueue()).build())
                .endpointResolver(EndpointResolver.staticEndpoint("https://example.com"))
                .putSupportedAuthSchemes(first)
                .putSupportedAuthSchemes(replacement)
                .build();

        Assertions.assertSame(replacement, client.config().supportedAuthSchemesById().get(schemeId));
        assertThat(
                client.config()
                        .supportedAuthSchemes()
                        .stream()
                        .filter(scheme -> scheme.schemeId().equals(schemeId))
                        .count(),
                equalTo(1L));
    }

    @Test
    public void endpointAuthSchemeOverridesAugmentSignerProperties() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var testSchemeId = ShapeId.from("smithy.test#testAuth");
        var TEST_KEY = Context.<String>key("test-signing-override");
        var capturedProperties = new AtomicReference<Context>();
        var capturedIdentity = new AtomicReference<Identity>();
        var capturedResolver = new AtomicReference<IdentityResolver<?>>();
        var defaultIdentity = new Identity() {};
        var overrideIdentity = new Identity() {};
        var defaultResolver = identityResolver(defaultIdentity);
        var overrideResolver = identityResolver(overrideIdentity);

        // Auth scheme with a signer that captures the properties it receives.
        var testScheme = AuthScheme.of(
                testSchemeId,
                HttpRequest.class,
                Identity.class,
                (request, identity, properties) -> {
                    capturedProperties.set(properties);
                    return new SignResult<>(request);
                });

        // Endpoint resolver that returns an endpoint with an auth scheme override.
        EndpointResolver endpointResolver = params -> Endpoint.builder()
                .uri("https://example.com")
                .addAuthScheme(
                        EndpointAuthScheme.builder()
                                .authSchemeId(testSchemeId.toString())
                                .putProperty(TEST_KEY, "overridden-value")
                                .build())
                .build();

        var mockQueue = new MockQueue()
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                        .toUnmodifiable());
        var mock = MockPlugin.builder().addQueue(mockQueue).build();

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(mock)
                .endpointResolver(endpointResolver)
                .authSchemeResolver(params -> List.of(new AuthSchemeOption(testSchemeId)))
                .putSupportedAuthSchemes(testScheme)
                .addIdentityResolver(defaultResolver)
                .addInterceptor(new ClientInterceptor() {
                    @Override
                    public void readAfterSigning(RequestHook<?, ?, ?> hook) {
                        capturedIdentity.set(hook.context().get(CallContext.IDENTITY));
                        capturedResolver.set(hook.context().get(CallContext.IDENTITY_RESOLVER));
                    }
                })
                .build();

        client.call(
                "GetSprocket",
                Document.ofObject(Map.of("id", "1")),
                RequestOverrideConfig.builder().addIdentityResolver(overrideResolver).build());

        assertThat(capturedProperties.get().get(TEST_KEY), equalTo("overridden-value"));
        assertThat(capturedIdentity.get(), is(overrideIdentity));
        assertThat(capturedResolver.get(), is(overrideResolver));
    }

    @Test
    public void endpointAuthSchemeSwapsToDifferentScheme() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var resolverChosenId = ShapeId.from("smithy.test#chosenAuth");
        var endpointTargetId = ShapeId.from("smithy.test#targetAuth");
        var TEST_KEY = Context.<String>key("test-signing-override");

        var resolverScheme = AuthScheme.of(
                resolverChosenId,
                HttpRequest.class,
                Identity.class,
                (request, identity, properties) -> {
                    throw new AssertionError(
                            "Resolver-chosen scheme should not have signed: endpoint asked for "
                                    + endpointTargetId);
                });

        var capturedProperties = new AtomicReference<Context>();
        var capturedIdentity = new AtomicReference<Identity>();
        var capturedResolver = new AtomicReference<IdentityResolver<?>>();
        var targetIdentity = TokenIdentity.create("target");
        IdentityResolver<TokenIdentity> targetResolver = new IdentityResolver<>() {
            @Override
            public IdentityResult<TokenIdentity> resolveIdentity(Context requestProperties) {
                return IdentityResult.of(targetIdentity);
            }

            @Override
            public Class<TokenIdentity> identityType() {
                return TokenIdentity.class;
            }
        };
        var targetScheme = AuthScheme.of(
                endpointTargetId,
                HttpRequest.class,
                TokenIdentity.class,
                (request, identity, properties) -> {
                    capturedProperties.set(properties);
                    return new SignResult<>(request);
                });

        EndpointResolver endpointResolver = params -> Endpoint.builder()
                .uri("https://example.com")
                .addAuthScheme(
                        EndpointAuthScheme.builder()
                                .authSchemeId(endpointTargetId.toString())
                                .putProperty(TEST_KEY, "from-endpoint")
                                .build())
                .build();

        var mockQueue = new MockQueue()
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                        .toUnmodifiable());
        var mock = MockPlugin.builder().addQueue(mockQueue).build();

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(mock)
                .endpointResolver(endpointResolver)
                .authSchemeResolver(params -> List.of(new AuthSchemeOption(resolverChosenId)))
                .putSupportedAuthSchemes(resolverScheme, targetScheme)
                .addIdentityResolver(new IdentityResolver<>() {
                    @Override
                    public IdentityResult<Identity> resolveIdentity(Context requestProperties) {
                        return IdentityResult.of(new Identity() {});
                    }

                    @Override
                    public Class<Identity> identityType() {
                        return Identity.class;
                    }
                }, targetResolver)
                .addInterceptor(new ClientInterceptor() {
                    @Override
                    public void readAfterSigning(RequestHook<?, ?, ?> hook) {
                        capturedIdentity.set(hook.context().get(CallContext.IDENTITY));
                        capturedResolver.set(hook.context().get(CallContext.IDENTITY_RESOLVER));
                    }
                })
                .build();

        client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        assertThat(capturedProperties.get().get(TEST_KEY), equalTo("from-endpoint"));
        assertThat(capturedIdentity.get(), is(targetIdentity));
        assertThat(capturedResolver.get(), is(targetResolver));
    }

    @Test
    public void endpointAuthSchemeSwapSkipsIncompatibleRequestTypes() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var resolverChosenId = ShapeId.from("smithy.test#chosenAuth");
        var incompatibleId = ShapeId.from("smithy.test#incompatibleAuth");
        var compatibleId = ShapeId.from("smithy.test#compatibleAuth");
        var compatibleSigned = new AtomicReference<Boolean>(false);

        var resolverScheme = AuthScheme.of(
                resolverChosenId,
                HttpRequest.class,
                Identity.class,
                (request, identity, properties) -> {
                    throw new AssertionError("Endpoint auth scheme should replace the resolver-chosen scheme");
                });
        var incompatibleScheme = AuthScheme.of(
                incompatibleId,
                String.class,
                Identity.class,
                (request, identity, properties) -> {
                    throw new AssertionError("Incompatible auth scheme should not be selected");
                });
        var compatibleScheme = AuthScheme.of(
                compatibleId,
                HttpRequest.class,
                Identity.class,
                (request, identity, properties) -> {
                    compatibleSigned.set(true);
                    return new SignResult<>(request);
                });

        EndpointResolver endpointResolver = params -> Endpoint.builder()
                .uri("https://example.com")
                .addAuthScheme(EndpointAuthScheme.builder()
                        .authSchemeId(incompatibleId.toString())
                        .build())
                .addAuthScheme(EndpointAuthScheme.builder()
                        .authSchemeId(compatibleId.toString())
                        .build())
                .build();

        var mockQueue = new MockQueue()
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                        .toUnmodifiable());
        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(MockPlugin.builder().addQueue(mockQueue).build())
                .endpointResolver(endpointResolver)
                .authSchemeResolver(params -> List.of(new AuthSchemeOption(resolverChosenId)))
                .putSupportedAuthSchemes(resolverScheme, incompatibleScheme, compatibleScheme)
                .addIdentityResolver(identityResolver(new Identity() {}))
                .build();

        client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        assertThat(compatibleSigned.get(), is(true));
    }

    @Test
    public void endpointAuthSchemeUnsupportedNameFails() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var resolverChosenId = ShapeId.from("smithy.test#chosenAuth");
        var endpointTargetId = ShapeId.from("smithy.test#unknownAuth");

        var resolverScheme = AuthScheme.of(
                resolverChosenId,
                HttpRequest.class,
                Identity.class,
                (request, identity, properties) -> new SignResult<>(request));

        EndpointResolver endpointResolver = params -> Endpoint.builder()
                .uri("https://example.com")
                .addAuthScheme(
                        EndpointAuthScheme.builder()
                                .authSchemeId(endpointTargetId.toString())
                                .build())
                .build();

        var mockQueue = new MockQueue()
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                        .toUnmodifiable());
        var mock = MockPlugin.builder().addQueue(mockQueue).build();

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(mock)
                .endpointResolver(endpointResolver)
                .authSchemeResolver(params -> List.of(new AuthSchemeOption(resolverChosenId)))
                .putSupportedAuthSchemes(resolverScheme)
                .addIdentityResolver(new IdentityResolver<>() {
                    @Override
                    public IdentityResult<Identity> resolveIdentity(Context requestProperties) {
                        return IdentityResult.of(new Identity() {});
                    }

                    @Override
                    public Class<Identity> identityType() {
                        return Identity.class;
                    }
                })
                .build();

        var ex = Assertions.assertThrows(
                Exception.class,
                () -> client.call("GetSprocket", Document.ofObject(Map.of("id", "1"))));
        assertThat(ex.getMessage(), Matchers.containsString(endpointTargetId.toString()));
    }

    private static IdentityResolver<Identity> identityResolver(Identity identity) {
        return new IdentityResolver<>() {
            @Override
            public IdentityResult<Identity> resolveIdentity(Context requestProperties) {
                return IdentityResult.of(identity);
            }

            @Override
            public Class<Identity> identityType() {
                return Identity.class;
            }
        };
    }

    private static IdentityResolver<Identity> capturingIdentityResolver(AtomicReference<Context> captured) {
        return new IdentityResolver<>() {
            @Override
            public IdentityResult<Identity> resolveIdentity(Context requestProperties) {
                captured.set(requestProperties);
                return IdentityResult.of(new Identity() {});
            }

            @Override
            public Class<Identity> identityType() {
                return Identity.class;
            }
        };
    }

    @Test
    public void releasesThePooledBodyAfterRetriesEvenWhenAnInterceptorReplacesItInPlace() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var created = new ArrayList<HttpRequest>();
        var pooledBodies = new ArrayList<PooledDataStream>();
        var mockQueue = new MockQueue()
                .enqueue(HttpResponse.create()
                        .setStatusCode(429)
                        .setBody(DataStream.ofString("{\"__type\":\"ExpiredToken\"}"))
                        .toUnmodifiable())
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                        .toUnmodifiable());
        var mock = MockPlugin.builder().addQueue(mockQueue).build();

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .protocol(new CapturingProtocol(new RestJsonClientProtocol(service), created, pooledBodies))
                .addPlugin(mock)
                .addInterceptor(new ClientInterceptor() {
                    @Override
                    public <RequestT> RequestT modifyBeforeRetryLoop(RequestHook<?, ?, RequestT> hook) {
                        var req = (HttpRequest) hook.request();
                        return hook.asRequestType(
                                req.toModifiable().setBody(DataStream.ofString("{\"id\":\"swapped\"}")));
                    }
                })
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .retryStrategy(retryingStrategy(3))
                .build();

        var response = client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        assertThat(response.getMember("id").asString(), equalTo("1"));
        assertThat(mockQueue.remaining(), is(0));
        assertThat(mock.getRequests(), Matchers.hasSize(2));

        assertThat(created, Matchers.hasSize(1));
        assertThat(pooledBodies, Matchers.hasSize(1));
        assertThat(created.get(0).body(), Matchers.not(instanceOf(PooledDataStream.class)));

        var pooled = pooledBodies.get(0);
        assertThat(pooled.isReleased(), is(true));
        assertThat(pooled.escaped(), is(false));
        Assertions.assertThrows(IllegalStateException.class, pooled::asByteBuffer);
    }

    @Test
    public void releasesThePooledBodyWhenTheCallFails() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var created = new ArrayList<HttpRequest>();
        var pooledBodies = new ArrayList<PooledDataStream>();
        var mockQueue = new MockQueue()
                .enqueue(HttpResponse.create()
                        .setStatusCode(500)
                        .setBody(DataStream.ofString("{\"__type\":\"ServiceFooError\"}"))
                        .toUnmodifiable());
        var mock = MockPlugin.builder().addQueue(mockQueue).build();

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .protocol(new CapturingProtocol(new RestJsonClientProtocol(service), created, pooledBodies))
                .addPlugin(mock)
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .retryStrategy(retryingStrategy(1))
                .build();

        Assertions.assertThrows(CallException.class,
                () -> client.call("GetSprocket", Document.ofObject(Map.of("id", "1"))));

        assertThat(pooledBodies, Matchers.hasSize(1));
        assertThat(pooledBodies.get(0).isReleased(), is(true));
    }

    @Test
    public void transportFailuresCompleteTheAttemptAndCanBeRetried() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var hooks = new ArrayList<String>();
        var refreshErrors = new ArrayList<Throwable>();
        var mockQueue = new MockQueue()
                .enqueueError(new SocketTimeoutException("read timed out"))
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                        .toUnmodifiable());
        var mock = MockPlugin.builder().addQueue(mockQueue).build();
        var retries = retryingStrategy(3);

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(mock)
                .addInterceptor(recordingInterceptor(hooks))
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .retryStrategy(new DelegatingRetryStrategy(retries) {
                    @Override
                    public RefreshRetryTokenResponse refreshRetryToken(RefreshRetryTokenRequest request) {
                        refreshErrors.add(request.failure());
                        return super.refreshRetryToken(request);
                    }
                })
                .build();

        var response = client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        assertThat(response.getMember("id").asString(), equalTo("1"));
        assertThat(mockQueue.remaining(), is(0));
        assertThat(refreshErrors, Matchers.hasSize(1));
        assertThat(refreshErrors.get(0), instanceOf(TransportSocketTimeout.class));
        assertThat(hooks,
                contains(
                        // Failed attempt: no response hooks, but the attempt completes.
                        "modifyBeforeAttemptCompletion:TransportSocketTimeout",
                        "readAfterAttempt:TransportSocketTimeout",
                        // Successful retry.
                        "readAfterTransmit",
                        "modifyBeforeAttemptCompletion:null",
                        "readAfterAttempt:null",
                        "modifyBeforeCompletion:null",
                        "readAfterExecution:null"));
    }

    @Test
    public void transportFailuresThatAreNotRetriedRunCompletionHooks() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var hooks = new ArrayList<String>();
        var mockQueue = new MockQueue().enqueueError(new ConnectException("connection refused"));
        var mock = MockPlugin.builder().addQueue(mockQueue).build();

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(mock)
                .addInterceptor(recordingInterceptor(hooks))
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .retryStrategy(retryingStrategy(1))
                .build();

        var e = Assertions.assertThrows(ConnectTimeoutException.class,
                () -> client.call("GetSprocket", Document.ofObject(Map.of("id", "1"))));

        assertThat(e.getCause(), instanceOf(ConnectException.class));
        assertThat(hooks,
                contains(
                        "modifyBeforeAttemptCompletion:ConnectTimeoutException",
                        "readAfterAttempt:ConnectTimeoutException",
                        "modifyBeforeCompletion:ConnectTimeoutException",
                        "readAfterExecution:ConnectTimeoutException"));
    }

    @Test
    public void standardRetryStrategyRetriesConnectFailures() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var mockQueue = new MockQueue()
                .enqueueError(new ConnectException("connection refused"))
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                        .toUnmodifiable());
        var mock = MockPlugin.builder().addQueue(mockQueue).build();

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(mock)
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .retryStrategy(StandardRetryStrategy.builder()
                        .backoffBaseDelay(Duration.ZERO)
                        .backoffMaxBackoff(Duration.ZERO)
                        .build())
                .build();

        // GetSprocket is neither @readonly nor @idempotent, so this retry relies only on the connect failure.
        var response = client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        assertThat(response.getMember("id").asString(), equalTo("1"));
        assertThat(mockQueue.remaining(), is(0));
    }

    // Steps before the retry loop, in the order they run.
    private static final List<String> BEFORE_RETRY_LOOP = List.of(
            "readBeforeExecution",
            "modifyBeforeSerialization",
            "readBeforeSerialization",
            "readAfterSerialization",
            "modifyBeforeRetryLoop");

    // Steps in an attempt before deserialization, in the order they run.
    private static final List<String> ATTEMPT = List.of(
            "readBeforeAttempt",
            "modifyBeforeSigning",
            "readBeforeSigning",
            "resolveIdentity",
            "resolveEndpoint",
            "sign",
            "readAfterSigning",
            "modifyBeforeTransmit",
            "readBeforeTransmit",
            "readAfterTransmit",
            "modifyBeforeDeserialization",
            "readBeforeDeserialization");

    private static final class StepFailure extends RuntimeException {
        StepFailure(String step) {
            super(step);
        }
    }

    private static final class RetrySafeStepFailure extends RuntimeException implements RetryInfo {
        RetrySafeStepFailure(String step) {
            super(step);
        }

        @Override
        public RetrySafety isRetrySafe() {
            return RetrySafety.YES;
        }

        @Override
        public boolean isThrottle() {
            return false;
        }

        @Override
        public Duration retryAfter() {
            return null;
        }
    }

    @ParameterizedTest
    @FieldSource("BEFORE_RETRY_LOOP")
    public void errorsBeforeTheRetryLoopRunExecutionCompletionHooks(String failingStep) {
        var steps = new ArrayList<String>();
        var error = new StepFailure(failingStep);
        var client = stepClient(steps, failingStep, () -> error, retryingStrategy(3));

        var thrown = Assertions.assertThrows(StepFailure.class,
                () -> client.call("GetSprocket", Document.ofObject(Map.of("id", "1"))));

        Assertions.assertSame(error, thrown);
        var expected = new ArrayList<>(BEFORE_RETRY_LOOP.subList(0, BEFORE_RETRY_LOOP.indexOf(failingStep) + 1));
        expected.add("modifyBeforeCompletion:" + failingStep);
        expected.add("readAfterExecution:" + failingStep);
        assertThat(steps, equalTo(expected));
    }

    @ParameterizedTest
    @FieldSource("ATTEMPT")
    public void errorsInAnAttemptRunAttemptAndExecutionCompletionHooks(String failingStep) {
        var steps = new ArrayList<String>();
        var error = new StepFailure(failingStep);
        var client = stepClient(steps, failingStep, () -> error, retryingStrategy(1));

        var thrown = Assertions.assertThrows(StepFailure.class,
                () -> client.call("GetSprocket", Document.ofObject(Map.of("id", "1"))));

        Assertions.assertSame(error, thrown);
        var expected = new ArrayList<>(BEFORE_RETRY_LOOP);
        expected.addAll(ATTEMPT.subList(0, ATTEMPT.indexOf(failingStep) + 1));
        expected.add("modifyBeforeAttemptCompletion:" + failingStep);
        expected.add("readAfterAttempt:" + failingStep);
        expected.add("modifyBeforeCompletion:" + failingStep);
        expected.add("readAfterExecution:" + failingStep);
        assertThat(steps, equalTo(expected));
    }

    @Test
    public void attemptErrorsAreNotRetriedWhenTheStrategySaysTheyAreNotRetrySafe() {
        var steps = new ArrayList<String>();
        var refreshErrors = new ArrayList<Throwable>();
        var client = stepClient(steps,
                "readBeforeTransmit",
                () -> new StepFailure("readBeforeTransmit"),
                recordingRefreshes(standardRetryStrategy(), refreshErrors));

        Assertions.assertThrows(StepFailure.class,
                () -> client.call("GetSprocket", Document.ofObject(Map.of("id", "1"))));

        assertThat(refreshErrors, Matchers.hasSize(1));
        assertThat(refreshErrors.get(0), instanceOf(StepFailure.class));
        assertThat(Collections.frequency(steps, "readBeforeAttempt"), is(1));
    }

    @Test
    public void attemptErrorsAreRetriedWhenTheStrategySaysTheyAreRetrySafe() {
        var steps = new ArrayList<String>();
        var refreshErrors = new ArrayList<Throwable>();
        var failures = new ArrayList<RuntimeException>(List.of(new RetrySafeStepFailure("readBeforeTransmit")));
        var client = stepClient(steps,
                "readBeforeTransmit",
                () -> failures.isEmpty() ? null : failures.remove(0),
                recordingRefreshes(standardRetryStrategy(), refreshErrors));

        var response = client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        assertThat(response.getMember("id").asString(), equalTo("1"));
        assertThat(refreshErrors, Matchers.hasSize(1));
        assertThat(refreshErrors.get(0), instanceOf(RetrySafeStepFailure.class));
        assertThat(Collections.frequency(steps, "readBeforeAttempt"), is(2));
        assertThat(steps.get(steps.size() - 1), equalTo("readAfterExecution:null"));
    }

    @Test
    public void malformedResponsePayloadSurfacesSerializationException() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var hooks = new ArrayList<String>();
        var mockQueue = new MockQueue()
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofString("{\"id\":"))
                        .toUnmodifiable());

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(MockPlugin.builder().addQueue(mockQueue).build())
                .addInterceptor(recordingInterceptor(hooks))
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .retryStrategy(retryingStrategy(1))
                .build();

        var e = Assertions.assertThrows(RuntimeException.class,
                () -> client.call("GetSprocket", Document.ofObject(Map.of("id", "1"))));

        // The decode failure isn't wrapped, so callers can tell it from a transport failure.
        assertThat(e, instanceOf(SerializationException.class));
        assertThat(hooks,
                contains(
                        "readAfterTransmit",
                        "modifyBeforeAttemptCompletion:SerializationException",
                        "readAfterAttempt:SerializationException",
                        "modifyBeforeCompletion:SerializationException",
                        "readAfterExecution:SerializationException"));
    }

    @Test
    public void initialRetryTokenFailureRunsExecutionCompletionHooksOnce() {
        var steps = new ArrayList<String>();
        var error = new StepFailure("acquireInitialToken");
        var mockQueue = okResponses(1);
        var client = stepClient(MODEL,
                ShapeId.from("smithy.example#Sprockets"),
                mockQueue,
                steps,
                "none",
                () -> null,
                new DelegatingRetryStrategy(retryingStrategy(3)) {
                    @Override
                    public AcquireInitialTokenResponse acquireInitialToken(AcquireInitialTokenRequest request) {
                        throw error;
                    }
                });

        var thrown = Assertions.assertThrows(StepFailure.class,
                () -> client.call("GetSprocket", Document.ofObject(Map.of("id", "1"))));

        Assertions.assertSame(error, thrown);
        var expected = new ArrayList<>(BEFORE_RETRY_LOOP);
        expected.add("modifyBeforeCompletion:acquireInitialToken");
        expected.add("readAfterExecution:acquireInitialToken");
        assertThat(steps, equalTo(expected));
        assertThat(mockQueue.remaining(), is(1));
    }

    private static final Model EVENT_MODEL = Model.assembler()
            .addUnparsedModel("events.smithy", """
                    $version: "2"
                    namespace smithy.example

                    @aws.protocols#restJson1
                    service EventSprockets {
                        operations: [PutSprockets]
                    }

                    @http(method: "POST", uri: "/e")
                    operation PutSprockets {
                        input := {
                            @httpPayload
                            stream: SprocketEvents
                        }
                        output := {
                            id: String
                        }
                    }

                    @streaming
                    union SprocketEvents {
                        sprocket: Sprocket
                    }

                    structure Sprocket {
                        id: String
                    }
                    """)
            .discoverModels()
            .assemble()
            .unwrap();

    private static DynamicClient eventStepClient(
            MockQueue mockQueue,
            List<String> steps,
            String failingStep,
            Supplier<RuntimeException> failure,
            RetryStrategy retryStrategy
    ) {
        return stepClient(EVENT_MODEL,
                ShapeId.from("smithy.example#EventSprockets"),
                mockQueue,
                steps,
                failingStep,
                failure,
                retryStrategy);
    }

    private static Document eventStreamInput(DynamicClient client) {
        var member = client.getOperation("PutSprockets").inputSchema().member("stream");
        return Document.of(Map.of("stream", Document.of(member, EventStream.newWriter())));
    }

    @Test
    public void eventStreamAttemptErrorsAreNotRetriedOnceTheWriterIsActivated() {
        var steps = new ArrayList<String>();
        var refreshErrors = new ArrayList<Throwable>();
        var error = new RetrySafeStepFailure("readAfterSigning");
        var mockQueue = okResponses(1);
        var client = eventStepClient(mockQueue,
                steps,
                "readAfterSigning",
                () -> error,
                recordingRefreshes(retryingStrategy(3), refreshErrors));

        var thrown = Assertions.assertThrows(RetrySafeStepFailure.class,
                () -> client.call("PutSprockets", eventStreamInput(client)));

        Assertions.assertSame(error, thrown);
        assertThat(refreshErrors, Matchers.empty());
        assertThat(Collections.frequency(steps, "readBeforeAttempt"), is(1));
        assertThat(mockQueue.remaining(), is(1));
        assertThat(steps.subList(steps.size() - 4, steps.size()),
                contains(
                        "modifyBeforeAttemptCompletion:readAfterSigning",
                        "readAfterAttempt:readAfterSigning",
                        "modifyBeforeCompletion:readAfterSigning",
                        "readAfterExecution:readAfterSigning"));
    }

    @Test
    public void eventStreamTransportFailuresAreNotRetriedOnceTheWriterIsActivated() {
        var steps = new ArrayList<String>();
        var refreshErrors = new ArrayList<Throwable>();
        var mockQueue = new MockQueue()
                .enqueueError(new ConnectException("connection refused"))
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                        .toUnmodifiable());
        var client = eventStepClient(mockQueue,
                steps,
                "none",
                () -> null,
                recordingRefreshes(retryingStrategy(3), refreshErrors));

        var thrown = Assertions.assertThrows(ConnectTimeoutException.class,
                () -> client.call("PutSprockets", eventStreamInput(client)));

        assertThat(thrown.getCause(), instanceOf(ConnectException.class));
        assertThat(refreshErrors, Matchers.empty());
        assertThat(Collections.frequency(steps, "readBeforeAttempt"), is(1));
        assertThat(mockQueue.remaining(), is(1));
    }

    @Test
    public void eventStreamErrorsBeforeTheWriterIsActivatedAreRetried() {
        var steps = new ArrayList<String>();
        var refreshErrors = new ArrayList<Throwable>();
        var failures = new ArrayList<RuntimeException>(List.of(new RetrySafeStepFailure("sign")));
        var client = eventStepClient(okResponses(1),
                steps,
                "sign",
                () -> failures.isEmpty() ? null : failures.remove(0),
                recordingRefreshes(retryingStrategy(3), refreshErrors));

        var response = client.call("PutSprockets", eventStreamInput(client));

        assertThat(response.getMember("id").asString(), equalTo("1"));
        assertThat(refreshErrors, Matchers.hasSize(1));
        assertThat(refreshErrors.get(0), instanceOf(RetrySafeStepFailure.class));
        assertThat(Collections.frequency(steps, "readBeforeAttempt"), is(2));
        assertThat(steps.get(steps.size() - 1), equalTo("readAfterExecution:null"));
    }

    @Test
    public void eventStreamFrameProcessorFailuresBeforeActivationAreRetried() {
        var signerCalls = new ArrayList<String>();
        var refreshErrors = new ArrayList<Throwable>();
        var mockQueue = okResponses(1);
        var schemeId = ShapeId.from("smithy.test#eventAuth");
        var client = DynamicClient.builder()
                .serviceId(ShapeId.from("smithy.example#EventSprockets"))
                .model(EVENT_MODEL)
                .addPlugin(MockPlugin.builder().addQueue(mockQueue).build())
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081"))
                .authSchemeResolver(params -> List.of(new AuthSchemeOption(schemeId)))
                .putSupportedAuthSchemes(new AuthScheme<HttpRequest, Identity>() {
                    @Override
                    public ShapeId schemeId() {
                        return schemeId;
                    }

                    @Override
                    public Class<HttpRequest> requestClass() {
                        return HttpRequest.class;
                    }

                    @Override
                    public Class<Identity> identityClass() {
                        return Identity.class;
                    }

                    @Override
                    public Signer<HttpRequest, Identity> signer() {
                        return (request, identity, properties) -> new SignResult<>(request);
                    }

                    @Override
                    public <F extends Frame<?>> FrameProcessor<F> eventSigner(
                            Identity identity,
                            Context context,
                            String seedSignature
                    ) {
                        signerCalls.add("eventSigner");
                        // A null processor makes addFrameProcessor() fail on the first attempt, before activate().
                        return signerCalls.size() == 1 ? null : FrameProcessor.identity();
                    }
                })
                .addIdentityResolver(new IdentityResolver<>() {
                    @Override
                    public IdentityResult<Identity> resolveIdentity(Context requestProperties) {
                        return IdentityResult.of(new Identity() {});
                    }

                    @Override
                    public Class<Identity> identityType() {
                        return Identity.class;
                    }
                })
                .retryStrategy(recordingRefreshes(retryingStrategy(3), refreshErrors))
                .build();

        var response = client.call("PutSprockets", eventStreamInput(client));

        assertThat(response.getMember("id").asString(), equalTo("1"));
        assertThat(signerCalls, Matchers.hasSize(2));
        assertThat(refreshErrors, Matchers.hasSize(1));
        assertThat(refreshErrors.get(0), instanceOf(NullPointerException.class));
        assertThat(mockQueue.remaining(), is(0));
    }

    @Test
    public void completionHookTokenFailureAfterARetryCompletesTheExecutionOnce() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var hooks = new ArrayList<String>();
        var error = new TokenAcquisitionFailedException("thrown by a completion hook");
        var mockQueue = new MockQueue()
                .enqueueError(new ConnectException("connection refused"))
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                        .toUnmodifiable());

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(MockPlugin.builder().addQueue(mockQueue).build())
                .addInterceptor(new ClientInterceptor() {
                    @Override
                    public <O extends SerializableStruct> O modifyBeforeCompletion(
                            OutputHook<?, O, ?, ?> hook,
                            RuntimeException e
                    ) {
                        hooks.add("modifyBeforeCompletion:" + (e == null ? "null" : e.getClass().getSimpleName()));
                        if (hooks.size() == 1) {
                            throw error;
                        }
                        return hook.forward(e);
                    }

                    @Override
                    public void readAfterExecution(OutputHook<?, ?, ?, ?> hook, RuntimeException e) {
                        hooks.add("readAfterExecution:" + (e == null ? "null" : e.getClass().getSimpleName()));
                    }
                })
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .retryStrategy(retryingStrategy(3))
                .build();

        var thrown = Assertions.assertThrows(TokenAcquisitionFailedException.class,
                () -> client.call("GetSprocket", Document.ofObject(Map.of("id", "1"))));

        Assertions.assertSame(error, thrown);
        assertThat(mockQueue.remaining(), is(0));
        assertThat(hooks,
                contains(
                        "modifyBeforeCompletion:null",
                        "readAfterExecution:TokenAcquisitionFailedException"));
    }

    @Test
    public void retriesStartFromTheRequestTheAttemptStartedWith() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var headersAtAttemptStart = new ArrayList<List<String>>();
        var failures = new ArrayList<RuntimeException>(List.of(new RetrySafeStepFailure("readAfterTransmit")));

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(MockPlugin.builder().addQueue(okResponses(2)).build())
                .addInterceptor(new ClientInterceptor() {
                    @Override
                    public void readBeforeAttempt(RequestHook<?, ?, ?> hook) {
                        headersAtAttemptStart.add(((HttpRequest) hook.request()).headers().allValues("x-attempt"));
                    }

                    @Override
                    @SuppressWarnings("unchecked")
                    public <RequestT> RequestT modifyBeforeTransmit(RequestHook<?, ?, RequestT> hook) {
                        var request = ((HttpRequest) hook.request()).toModifiableCopy();
                        request.addHeader("x-attempt", "sent");
                        return (RequestT) request;
                    }

                    @Override
                    public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {
                        if (!failures.isEmpty()) {
                            throw failures.remove(0);
                        }
                    }
                })
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .retryStrategy(retryingStrategy(3))
                .build();

        var response = client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        assertThat(response.getMember("id").asString(), equalTo("1"));
        assertThat(headersAtAttemptStart, contains(List.of(), List.of()));
    }

    @Test
    public void retriesSendTheSameUriWhenTheEndpointHasAPath() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var sentPaths = new ArrayList<String>();
        var failures = new ArrayList<RuntimeException>(List.of(new RetrySafeStepFailure("readAfterTransmit")));

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .protocol(new RestJsonClientProtocol(service))
                .addPlugin(MockPlugin.builder().addQueue(okResponses(2)).build())
                .addInterceptor(new ClientInterceptor() {
                    @Override
                    public void readBeforeTransmit(RequestHook<?, ?, ?> hook) {
                        sentPaths.add(((HttpRequest) hook.request()).uri().getPath());
                    }

                    @Override
                    public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {
                        if (!failures.isEmpty()) {
                            throw failures.remove(0);
                        }
                    }
                })
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081/prefix"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .retryStrategy(retryingStrategy(3))
                .build();

        client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        assertThat(sentPaths, contains("/prefix/s", "/prefix/s"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"modifyBeforeSigning", "modifyBeforeTransmit"})
    public void retriesStartFromTheRequestBeforeInPlaceChanges(String changingHook) {
        var service = ShapeId.from("smithy.example#Sprockets");
        var sent = new ArrayList<List<String>>();
        var failures = new ArrayList<RuntimeException>(List.of(new RetrySafeStepFailure("readAfterTransmit")));

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .protocol(new RestJsonClientProtocol(service))
                .addPlugin(MockPlugin.builder().addQueue(okResponses(2)).build())
                .addInterceptor(new ClientInterceptor() {
                    @Override
                    public <RequestT> RequestT modifyBeforeSigning(RequestHook<?, ?, RequestT> hook) {
                        return changeInPlace(hook, "modifyBeforeSigning");
                    }

                    @Override
                    public <RequestT> RequestT modifyBeforeTransmit(RequestHook<?, ?, RequestT> hook) {
                        return changeInPlace(hook, "modifyBeforeTransmit");
                    }

                    @SuppressWarnings("unchecked")
                    private <RequestT> RequestT changeInPlace(RequestHook<?, ?, RequestT> hook, String step) {
                        if (!step.equals(changingHook)) {
                            return hook.request();
                        }
                        // Changes the request it was given instead of a copy.
                        var request = ((HttpRequest) hook.request()).toModifiable();
                        request.addHeader("x-changed", step);
                        request.setUri(request.uri().withPath(request.uri().getPath() + "/x"));
                        return (RequestT) request;
                    }

                    @Override
                    public void readBeforeTransmit(RequestHook<?, ?, ?> hook) {
                        var request = (HttpRequest) hook.request();
                        var seen = new ArrayList<>(request.headers().allValues("x-changed"));
                        seen.add(request.uri().getPath());
                        sent.add(seen);
                    }

                    @Override
                    public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {
                        if (!failures.isEmpty()) {
                            throw failures.remove(0);
                        }
                    }
                })
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081/prefix"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .retryStrategy(retryingStrategy(3))
                .build();

        client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        var once = List.of(changingHook, "/prefix/s/x");
        assertThat(sent, contains(once, once));
    }

    @Test
    public void attemptsShareTheStartingRequestUntilAStepChangesIt() {
        var service = ShapeId.from("smithy.example#Sprockets");
        var seen = new ArrayList<Object>();
        var failures = new ArrayList<RuntimeException>(List.of(new RetrySafeStepFailure("readAfterTransmit")));

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .protocol(new RestJsonClientProtocol(service))
                .addPlugin(MockPlugin.builder().addQueue(okResponses(2)).build())
                .addInterceptor(new ClientInterceptor() {
                    @Override
                    public void readBeforeAttempt(RequestHook<?, ?, ?> hook) {
                        seen.add(hook.request());
                    }

                    @Override
                    public void readBeforeSigning(RequestHook<?, ?, ?> hook) {
                        seen.add(hook.request());
                    }

                    @Override
                    public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {
                        if (!failures.isEmpty()) {
                            throw failures.remove(0);
                        }
                    }
                })
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081/prefix"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .retryStrategy(retryingStrategy(3))
                .build();

        client.call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        // No hook changes the request before signing, so both attempts see the same instance: nothing was copied.
        assertThat(seen, hasSize(4));
        for (var request : seen) {
            assertThat(request, sameInstance(seen.get(0)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"readBeforeSigning", "readAfterSigning", "readBeforeTransmit"})
    public void attemptCompletionHooksSeeTheLatestRequest(String failingStep) {
        var service = ShapeId.from("smithy.example#Sprockets");
        var lastSeen = new ArrayList<Object>();
        var completed = new ArrayList<Object>();

        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .addPlugin(MockPlugin.builder().addQueue(okResponses(1)).build())
                .addInterceptor(new ClientInterceptor() {
                    @Override
                    @SuppressWarnings("unchecked")
                    public <RequestT> RequestT modifyBeforeSigning(RequestHook<?, ?, RequestT> hook) {
                        return (RequestT) ((HttpRequest) hook.request()).toModifiableCopy()
                                .addHeader("x-modified", "signing");
                    }

                    @Override
                    @SuppressWarnings("unchecked")
                    public <RequestT> RequestT modifyBeforeTransmit(RequestHook<?, ?, RequestT> hook) {
                        return (RequestT) ((HttpRequest) hook.request()).toModifiableCopy()
                                .addHeader("x-modified", "transmit");
                    }

                    @Override
                    public void readBeforeSigning(RequestHook<?, ?, ?> hook) {
                        seen("readBeforeSigning", hook.request());
                    }

                    @Override
                    public void readAfterSigning(RequestHook<?, ?, ?> hook) {
                        seen("readAfterSigning", hook.request());
                    }

                    @Override
                    public void readBeforeTransmit(RequestHook<?, ?, ?> hook) {
                        seen("readBeforeTransmit", hook.request());
                    }

                    private void seen(String step, Object request) {
                        lastSeen.add(request);
                        if (step.equals(failingStep)) {
                            throw new CallException("failed in " + step);
                        }
                    }

                    @Override
                    public void readAfterAttempt(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {
                        completed.add(hook.request());
                    }

                    @Override
                    public void readAfterExecution(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {
                        completed.add(hook.request());
                    }
                })
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081/prefix"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .retryStrategy(retryingStrategy(1))
                .build();

        Assertions.assertThrows(CallException.class,
                () -> client.call("GetSprocket", Document.ofObject(Map.of("id", "1"))));

        var latest = lastSeen.get(lastSeen.size() - 1);
        assertThat(completed, contains(sameInstance(latest), sameInstance(latest)));
    }

    private static RetryStrategy standardRetryStrategy() {
        return StandardRetryStrategy.builder()
                .backoffBaseDelay(Duration.ZERO)
                .backoffMaxBackoff(Duration.ZERO)
                .build();
    }

    private static RetryStrategy recordingRefreshes(RetryStrategy delegate, List<Throwable> refreshErrors) {
        return new DelegatingRetryStrategy(delegate) {
            @Override
            public RefreshRetryTokenResponse refreshRetryToken(RefreshRetryTokenRequest request) {
                refreshErrors.add(request.failure());
                return super.refreshRetryToken(request);
            }
        };
    }

    /**
     * Creates a client that records each step it runs in {@code steps}. When {@code failingStep} runs, it throws
     * the error from {@code failure}, if any.
     */
    private static DynamicClient stepClient(
            List<String> steps,
            String failingStep,
            Supplier<RuntimeException> failure,
            RetryStrategy retryStrategy
    ) {
        return stepClient(MODEL,
                ShapeId.from("smithy.example#Sprockets"),
                okResponses(2),
                steps,
                failingStep,
                failure,
                retryStrategy);
    }

    private static MockQueue okResponses(int count) {
        var mockQueue = new MockQueue();
        for (var i = 0; i < count; i++) {
            mockQueue.enqueue(HttpResponse.create()
                    .setStatusCode(200)
                    .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                    .toUnmodifiable());
        }
        return mockQueue;
    }

    private static DynamicClient stepClient(
            Model model,
            ShapeId service,
            MockQueue mockQueue,
            List<String> steps,
            String failingStep,
            Supplier<RuntimeException> failure,
            RetryStrategy retryStrategy
    ) {
        Consumer<String> step = name -> {
            steps.add(name);
            if (name.equals(failingStep)) {
                var error = failure.get();
                if (error != null) {
                    throw error;
                }
            }
        };
        var schemeId = ShapeId.from("smithy.test#stepAuth");
        var staticEndpoint = EndpointResolver.staticEndpoint("https://localhost:8081");

        return DynamicClient.builder()
                .serviceId(service)
                .model(model)
                .addPlugin(MockPlugin.builder().addQueue(mockQueue).build())
                .addInterceptor(stepInterceptor(step))
                .endpointResolver(params -> {
                    step.accept("resolveEndpoint");
                    return staticEndpoint.resolveEndpoint(params);
                })
                .authSchemeResolver(params -> List.of(new AuthSchemeOption(schemeId)))
                .putSupportedAuthSchemes(new AuthScheme<HttpRequest, Identity>() {
                    @Override
                    public ShapeId schemeId() {
                        return schemeId;
                    }

                    @Override
                    public Class<HttpRequest> requestClass() {
                        return HttpRequest.class;
                    }

                    @Override
                    public Class<Identity> identityClass() {
                        return Identity.class;
                    }

                    @Override
                    public Signer<HttpRequest, Identity> signer() {
                        return (request, identity, properties) -> {
                            step.accept("sign");
                            return new SignResult<>(request);
                        };
                    }
                })
                .addIdentityResolver(new IdentityResolver<>() {
                    @Override
                    public IdentityResult<Identity> resolveIdentity(Context requestProperties) {
                        step.accept("resolveIdentity");
                        return IdentityResult.of(new Identity() {});
                    }

                    @Override
                    public Class<Identity> identityType() {
                        return Identity.class;
                    }
                })
                .retryStrategy(retryStrategy)
                .build();
    }

    private static ClientInterceptor stepInterceptor(Consumer<String> step) {
        return new ClientInterceptor() {
            private static String name(RuntimeException e) {
                return e == null ? "null" : e.getMessage();
            }

            @Override
            public void readBeforeExecution(InputHook<?, ?> hook) {
                step.accept("readBeforeExecution");
            }

            @Override
            public <I extends SerializableStruct> I modifyBeforeSerialization(InputHook<I, ?> hook) {
                step.accept("modifyBeforeSerialization");
                return hook.input();
            }

            @Override
            public void readBeforeSerialization(InputHook<?, ?> hook) {
                step.accept("readBeforeSerialization");
            }

            @Override
            public void readAfterSerialization(RequestHook<?, ?, ?> hook) {
                step.accept("readAfterSerialization");
            }

            @Override
            public <RequestT> RequestT modifyBeforeRetryLoop(RequestHook<?, ?, RequestT> hook) {
                step.accept("modifyBeforeRetryLoop");
                return hook.request();
            }

            @Override
            public void readBeforeAttempt(RequestHook<?, ?, ?> hook) {
                step.accept("readBeforeAttempt");
            }

            @Override
            public <RequestT> RequestT modifyBeforeSigning(RequestHook<?, ?, RequestT> hook) {
                step.accept("modifyBeforeSigning");
                return hook.request();
            }

            @Override
            public void readBeforeSigning(RequestHook<?, ?, ?> hook) {
                step.accept("readBeforeSigning");
            }

            @Override
            public void readAfterSigning(RequestHook<?, ?, ?> hook) {
                step.accept("readAfterSigning");
            }

            @Override
            public <RequestT> RequestT modifyBeforeTransmit(RequestHook<?, ?, RequestT> hook) {
                step.accept("modifyBeforeTransmit");
                return hook.request();
            }

            @Override
            public void readBeforeTransmit(RequestHook<?, ?, ?> hook) {
                step.accept("readBeforeTransmit");
            }

            @Override
            public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {
                step.accept("readAfterTransmit");
            }

            @Override
            public <ResponseT> ResponseT modifyBeforeDeserialization(ResponseHook<?, ?, ?, ResponseT> hook) {
                step.accept("modifyBeforeDeserialization");
                return hook.response();
            }

            @Override
            public void readBeforeDeserialization(ResponseHook<?, ?, ?, ?> hook) {
                step.accept("readBeforeDeserialization");
            }

            @Override
            public <O extends SerializableStruct> O modifyBeforeAttemptCompletion(
                    OutputHook<?, O, ?, ?> hook,
                    RuntimeException error
            ) {
                step.accept("modifyBeforeAttemptCompletion:" + name(error));
                return hook.forward(error);
            }

            @Override
            public void readAfterAttempt(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {
                step.accept("readAfterAttempt:" + name(error));
            }

            @Override
            public <O extends SerializableStruct> O modifyBeforeCompletion(
                    OutputHook<?, O, ?, ?> hook,
                    RuntimeException error
            ) {
                step.accept("modifyBeforeCompletion:" + name(error));
                return hook.forward(error);
            }

            @Override
            public void readAfterExecution(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {
                step.accept("readAfterExecution:" + name(error));
            }
        };
    }

    private static ClientInterceptor recordingInterceptor(List<String> hooks) {
        return new ClientInterceptor() {
            private static String name(RuntimeException e) {
                return e == null ? "null" : e.getClass().getSimpleName();
            }

            @Override
            public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {
                hooks.add("readAfterTransmit");
            }

            @Override
            public <O extends SerializableStruct> O modifyBeforeAttemptCompletion(
                    OutputHook<?, O, ?, ?> hook,
                    RuntimeException error
            ) {
                hooks.add("modifyBeforeAttemptCompletion:" + name(error));
                return hook.forward(error);
            }

            @Override
            public void readAfterAttempt(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {
                hooks.add("readAfterAttempt:" + name(error));
            }

            @Override
            public <O extends SerializableStruct> O modifyBeforeCompletion(
                    OutputHook<?, O, ?, ?> hook,
                    RuntimeException error
            ) {
                hooks.add("modifyBeforeCompletion:" + name(error));
                return hook.forward(error);
            }

            @Override
            public void readAfterExecution(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {
                hooks.add("readAfterExecution:" + name(error));
            }
        };
    }

    private static class DelegatingRetryStrategy implements RetryStrategy {
        private final RetryStrategy delegate;

        DelegatingRetryStrategy(RetryStrategy delegate) {
            this.delegate = delegate;
        }

        @Override
        public AcquireInitialTokenResponse acquireInitialToken(AcquireInitialTokenRequest request) {
            return delegate.acquireInitialToken(request);
        }

        @Override
        public RefreshRetryTokenResponse refreshRetryToken(RefreshRetryTokenRequest request) {
            return delegate.refreshRetryToken(request);
        }

        @Override
        public RecordSuccessResponse recordSuccess(RecordSuccessRequest request) {
            return delegate.recordSuccess(request);
        }

        @Override
        public int maxAttempts() {
            return delegate.maxAttempts();
        }

        @Override
        public Builder toBuilder() {
            throw new UnsupportedOperationException();
        }
    }

    private static RetryStrategy retryingStrategy(int maxAttempts) {
        return new RetryStrategy() {
            @Override
            public AcquireInitialTokenResponse acquireInitialToken(AcquireInitialTokenRequest request) {
                return new AcquireInitialTokenResponse(new Token(0), Duration.ZERO);
            }

            @Override
            public RefreshRetryTokenResponse refreshRetryToken(RefreshRetryTokenRequest request) {
                if (request.token() instanceof Token t && t.retry + 1 < maxAttempts) {
                    return new RefreshRetryTokenResponse(new Token(t.retry + 1), Duration.ZERO);
                }
                throw new TokenAcquisitionFailedException("No more retries");
            }

            @Override
            public RecordSuccessResponse recordSuccess(RecordSuccessRequest request) {
                return new RecordSuccessResponse(request.token());
            }

            @Override
            public int maxAttempts() {
                return maxAttempts;
            }

            @Override
            public Builder toBuilder() {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static final class PropertiesAuthScheme implements AuthScheme<HttpRequest, Identity> {
        private final ShapeId schemeId;
        private final Context.Key<String> baseKey;
        private final Context.Key<String> sharedKey;
        private final AtomicReference<Context> capturedSignerProperties;
        volatile Context lastIdentityProperties;
        volatile Context lastSignerProperties;

        PropertiesAuthScheme(
                ShapeId schemeId,
                Context.Key<String> baseKey,
                Context.Key<String> sharedKey,
                AtomicReference<Context> capturedSignerProperties
        ) {
            this.schemeId = schemeId;
            this.baseKey = baseKey;
            this.sharedKey = sharedKey;
            this.capturedSignerProperties = capturedSignerProperties;
        }

        @Override
        public ShapeId schemeId() {
            return schemeId;
        }

        @Override
        public Class<HttpRequest> requestClass() {
            return HttpRequest.class;
        }

        @Override
        public Class<Identity> identityClass() {
            return Identity.class;
        }

        @Override
        public Context getIdentityProperties(Context context) {
            lastIdentityProperties = Context.unmodifiableView(
                    Context.create().put(baseKey, "scheme").put(sharedKey, "scheme"));
            return lastIdentityProperties;
        }

        @Override
        public Context getSignerProperties(Context context) {
            lastSignerProperties = Context.unmodifiableView(
                    Context.create().put(baseKey, "scheme").put(sharedKey, "scheme"));
            return lastSignerProperties;
        }

        @Override
        public Signer<HttpRequest, Identity> signer() {
            return (request, identity, properties) -> {
                capturedSignerProperties.set(properties);
                return new SignResult<>(request);
            };
        }
    }

    private static final class CapturingProtocol implements ClientProtocol<HttpRequest, HttpResponse> {
        private final ClientProtocol<HttpRequest, HttpResponse> delegate;
        private final List<HttpRequest> created;
        private final List<PooledDataStream> pooledBodies;

        CapturingProtocol(
                ClientProtocol<HttpRequest, HttpResponse> delegate,
                List<HttpRequest> created,
                List<PooledDataStream> pooledBodies
        ) {
            this.delegate = delegate;
            this.created = created;
            this.pooledBodies = pooledBodies;
        }

        @Override
        public ShapeId id() {
            return delegate.id();
        }

        @Override
        public Codec payloadCodec() {
            return delegate.payloadCodec();
        }

        @Override
        public MessageExchange<HttpRequest, HttpResponse> messageExchange() {
            return delegate.messageExchange();
        }

        @Override
        public <I extends SerializableStruct, O extends SerializableStruct> HttpRequest createRequest(
                ApiOperation<I, O> operation,
                I input,
                Context context,
                SmithyUri endpoint
        ) {
            var request = delegate.createRequest(operation, input, context, endpoint);
            created.add(request);
            return request;
        }

        @Override
        public PooledDataStream pooledRequestBody(HttpRequest request) {
            var pooled = delegate.pooledRequestBody(request);
            if (pooled != null) {
                pooledBodies.add(pooled);
            }
            return pooled;
        }

        @Override
        public HttpRequest setServiceEndpoint(HttpRequest request, Endpoint endpoint) {
            return delegate.setServiceEndpoint(request, endpoint);
        }

        @Override
        public <I extends SerializableStruct, O extends SerializableStruct> O deserializeResponse(
                ApiOperation<I, O> operation,
                Context context,
                TypeRegistry errorRegistry,
                HttpRequest request,
                HttpResponse response
        ) {
            return delegate.deserializeResponse(operation, context, errorRegistry, request, response);
        }
    }

    private static final class PropertiesFailingAuthScheme implements AuthScheme<HttpRequest, TokenIdentity> {
        private final ShapeId schemeId;

        private PropertiesFailingAuthScheme(ShapeId schemeId) {
            this.schemeId = schemeId;
        }

        @Override
        public ShapeId schemeId() {
            return schemeId;
        }

        @Override
        public Class<HttpRequest> requestClass() {
            return HttpRequest.class;
        }

        @Override
        public Class<TokenIdentity> identityClass() {
            return TokenIdentity.class;
        }

        @Override
        public Context getSignerProperties(Context context) {
            throw new AssertionError("Signer properties must not be resolved without an identity resolver");
        }

        @Override
        public Context getIdentityProperties(Context context) {
            throw new AssertionError("Identity properties must not be resolved without an identity resolver");
        }

        @Override
        public Signer<HttpRequest, TokenIdentity> signer() {
            throw new AssertionError("Unavailable auth scheme must not be used");
        }
    }

    private static final class Token implements RetryToken {
        int retry;

        Token(int retry) {
            this.retry = retry;
        }
    }
}
