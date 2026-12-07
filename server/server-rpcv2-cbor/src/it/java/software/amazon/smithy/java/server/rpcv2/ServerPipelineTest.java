/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import smithy.protocoltests.rpcv2Cbor.model.GeneratedSchemaIndex;
import smithy.protocoltests.rpcv2Cbor.model.GreetingWithErrors;
import smithy.protocoltests.rpcv2Cbor.model.GreetingWithErrorsInput;
import smithy.protocoltests.rpcv2Cbor.model.GreetingWithErrorsOutput;
import smithy.protocoltests.rpcv2Cbor.model.InvalidGreeting;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarProperties;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesInput;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesOutput;
import smithy.protocoltests.rpcv2Cbor.service.RpcV2Protocol;
import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.java.cbor.Rpcv2CborCodec;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.ApiService;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.ShapeBuilder;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsWriterFactory;
import software.amazon.smithy.java.server.ConnectionInfo;
import software.amazon.smithy.java.server.OperationHandler;
import software.amazon.smithy.java.server.RequestContext;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerBuilder;
import software.amazon.smithy.java.server.ServerMetrics;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.auth.AuthenticationRequest;
import software.amazon.smithy.java.server.auth.Authenticator;
import software.amazon.smithy.java.server.auth.Authorizer;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.ServerExchange;
import software.amazon.smithy.java.server.core.ServerPipeline;
import software.amazon.smithy.java.server.interceptors.CompletionHook;
import software.amazon.smithy.java.server.interceptors.InputHook;
import software.amazon.smithy.java.server.interceptors.InterceptorScope;
import software.amazon.smithy.java.server.interceptors.NextCall;
import software.amazon.smithy.java.server.interceptors.OperationRequestHook;
import software.amazon.smithy.java.server.interceptors.Outcome;
import software.amazon.smithy.java.server.interceptors.OutputHook;
import software.amazon.smithy.java.server.interceptors.RequestHook;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.Band;
import software.amazon.smithy.java.server.plugins.OperationScope;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.traits.OptionalAuthTrait;
import software.amazon.smithy.protocol.traits.Rpcv2CborTrait;

/**
 * The request pipeline end to end over the in-process transport, with the real rpcv2Cbor protocol and generated
 * shapes: hook order, error paths, scoping, authentication and admission.
 */
class ServerPipelineTest {

    private static final Rpcv2CborCodec CODEC = Rpcv2CborCodec.builder().build();
    private static final ShapeId BEARER = ShapeId.from("smithy.api#httpBearerAuth");

    private static final OperationHandler<SimpleScalarPropertiesInput, SimpleScalarPropertiesOutput> ECHO =
            (input, context) -> SimpleScalarPropertiesOutput.builder().stringValue(input.getStringValue()).build();

    /** A generated service where only two operations are implemented. */
    static Service service(
            OperationHandler<SimpleScalarPropertiesInput, SimpleScalarPropertiesOutput> scalars,
            OperationHandler<GreetingWithErrorsInput, GreetingWithErrorsOutput> greeting
    ) {
        var implementation = (RpcV2Protocol) Proxy.newProxyInstance(
                RpcV2Protocol.class.getClassLoader(),
                new Class<?>[] {RpcV2Protocol.class},
                (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                });
        return wrap(RpcV2Protocol.create(implementation), scalars, greeting);
    }

    /** Replaces two handlers of a generated service by rebuilding it with the same model. */
    private static Service wrap(
            Service generated,
            OperationHandler<SimpleScalarPropertiesInput, SimpleScalarPropertiesOutput> scalars,
            OperationHandler<GreetingWithErrorsInput, GreetingWithErrorsOutput> greeting
    ) {
        return Service.builder(generated.schema(), generated.typeRegistry(), generated.schemaIndex())
                .protocols(Rpcv2CborTrait.ID)
                .operation(SimpleScalarProperties.instance(), scalars)
                .operation(GreetingWithErrors.instance(), greeting)
                .build();
    }

    static Service service() {
        return service(ECHO, (input, context) -> {
            throw InvalidGreeting.builder().message("bad greeting").build();
        });
    }

    static ServerPipeline pipeline(Service service, Function<ServerBuilder, ServerBuilder> configure) {
        return ServerPipeline.create(configure.apply(Server.builder().addService(service)).toConfig());
    }

    static HttpRequest request(String operation, ByteBuffer body) {
        return HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("http://localhost/service/RpcV2Protocol/operation/" + operation))
                .setHeaders(HttpHeaders.of(Map.of(
                        "smithy-protocol",
                        List.of("rpc-v2-cbor"),
                        "content-type",
                        List.of("application/cbor"))))
                .setBody(DataStream.ofByteBuffer(body, "application/cbor"));
    }

    static HttpRequest scalars(String value) {
        return request("SimpleScalarProperties",
                CODEC.serialize(SimpleScalarPropertiesInput.builder().stringValue(value).build()));
    }

    static HttpRequest greeting() {
        return request("GreetingWithErrors", CODEC.serialize(GreetingWithErrorsInput.builder().build()));
    }

    static String stringValue(HttpResponse response) {
        return CODEC.deserializeShape(response.body().asByteBuffer(), SimpleScalarPropertiesOutput.builder())
                .getStringValue();
    }

    /** Records the name of every hook it is given. */
    /** Records every hook. */
    static class Recorder extends RoutedRecorder {
        @Override
        public void readBeforeExecution(RequestHook<?> hook) {
            calls.add("readBeforeExecution");
        }

        @Override
        public <RequestT> RequestT modifyBeforeRouting(RequestHook<RequestT> hook) {
            calls.add("modifyBeforeRouting");
            return hook.request();
        }
    }

    /** Records every hook from routing on, and overrides neither hook before routing, as a scope requires. */
    static class RoutedRecorder implements ServerInterceptor {
        final List<String> calls = new ArrayList<>();
        CompletionHook completion;

        @Override
        public void readAfterRouting(OperationRequestHook<?, ?, ?> hook) {
            calls.add("readAfterRouting");
        }

        @Override
        public void readBeforeAuthentication(OperationRequestHook<?, ?, ?> hook) {
            calls.add("readBeforeAuthentication");
        }

        @Override
        public void readAfterAuthentication(OperationRequestHook<?, ?, ?> hook) {
            calls.add("readAfterAuthentication");
        }

        @Override
        public void readBeforeDeserialization(OperationRequestHook<?, ?, ?> hook) {
            calls.add("readBeforeDeserialization");
        }

        @Override
        public void readAfterDeserialization(InputHook<?, ?, ?> hook) {
            calls.add("readAfterDeserialization");
        }

        @Override
        public <I extends SerializableStruct> I modifyBeforeValidation(InputHook<I, ?, ?> hook) {
            calls.add("modifyBeforeValidation");
            return hook.input();
        }

        @Override
        public void readAfterValidation(InputHook<?, ?, ?> hook) {
            calls.add("readAfterValidation");
        }

        @Override
        public void readBeforeAuthorization(InputHook<?, ?, ?> hook) {
            calls.add("readBeforeAuthorization");
        }

        @Override
        public void readAfterAuthorization(InputHook<?, ?, ?> hook) {
            calls.add("readAfterAuthorization");
        }

        @Override
        public boolean interceptCalls() {
            return true;
        }

        @Override
        public <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
                InputHook<I, O, ?> hook,
                NextCall<I, O> next
        ) {
            calls.add("interceptCall");
            return next.proceed(hook.input());
        }

        @Override
        public void readAfterInvocation(OutputHook<?, ?, ?> hook) {
            calls.add("readAfterInvocation");
        }

        @Override
        public <O extends SerializableStruct> Outcome<O> modifyBeforeSerialization(OutputHook<?, O, ?> hook) {
            calls.add("modifyBeforeSerialization");
            return hook.outcome();
        }

        @Override
        public void readBeforeSerialization(OutputHook<?, ?, ?> hook) {
            calls.add("readBeforeSerialization");
        }

        @Override
        public void readAfterSerialization(ResponseHook<?, ?, ?, ?> hook) {
            calls.add("readAfterSerialization");
        }

        @Override
        public <ResponseT> ResponseT modifyBeforeTransmit(ResponseHook<?, ?, ?, ResponseT> hook) {
            calls.add("modifyBeforeTransmit");
            return hook.response();
        }

        @Override
        public void readBeforeTransmit(ResponseHook<?, ?, ?, ?> hook) {
            calls.add("readBeforeTransmit");
        }

        @Override
        public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {
            calls.add("readAfterTransmit");
        }

        @Override
        public void readAfterExecution(CompletionHook hook) {
            calls.add("readAfterExecution");
            completion = hook;
        }
    }

    private static final List<String> ALL_HOOKS = List.of(
            "readBeforeExecution",
            "modifyBeforeRouting",
            "readAfterRouting",
            "readBeforeAuthentication",
            "readAfterAuthentication",
            "readBeforeDeserialization",
            "readAfterDeserialization",
            "modifyBeforeValidation",
            "readAfterValidation",
            "readBeforeAuthorization",
            "readAfterAuthorization",
            "interceptCall",
            "readAfterInvocation",
            "modifyBeforeSerialization",
            "readBeforeSerialization",
            "readAfterSerialization",
            "modifyBeforeTransmit",
            "readBeforeTransmit",
            "readAfterTransmit",
            "readAfterExecution");

    @Test
    void servesARequestWithNoInterceptors() {
        var pipeline = pipeline(service(), b -> b);
        var response = InProcessExchange.call(pipeline, scalars("hello"));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("smithy-protocol")).isEqualTo("rpc-v2-cbor");
        assertThat(stringValue(response)).isEqualTo("hello");
    }

    @Test
    void runsEveryHookInOrder() {
        var recorder = new Recorder();
        var pipeline = pipeline(service(), b -> b.interceptors(recorder));
        assertThat(InProcessExchange.call(pipeline, scalars("x")).statusCode()).isEqualTo(200);
        assertThat(recorder.calls).containsExactlyElementsOf(ALL_HOOKS);
        assertThat(recorder.completion.operation()).isSameAs(SimpleScalarProperties.instance());
        assertThat(recorder.completion.protocol()).isEqualTo(Rpcv2CborTrait.ID);
        assertThat(recorder.completion.statusCode()).isEqualTo(200);
        assertThat(recorder.completion.error()).isNull();
        assertThat(recorder.completion.responseComplete()).isTrue();
    }

    @Test
    void aModeledErrorFromTheHandlerIsRenderedByTheProtocol() {
        var recorder = new Recorder();
        var pipeline = pipeline(service(), b -> b.interceptors(recorder));
        var response = InProcessExchange.call(pipeline, greeting());
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.headers().firstValue("content-type")).isEqualTo("application/cbor");
        // The handler was reached, so every hook runs.
        assertThat(recorder.calls).containsExactlyElementsOf(ALL_HOOKS);
        assertThat(recorder.completion.error()).isInstanceOf(InvalidGreeting.class);
    }

    @Test
    void anUnmodeledErrorBecomesAnInternalFailureWithoutDetail() {
        var pipeline = pipeline(service((input, context) -> {
            throw new IllegalStateException("secret detail");
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()), b -> b);
        var response = InProcessExchange.call(pipeline, scalars("x"));
        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(new String(response.body().asByteBuffer().array(), StandardCharsets.ISO_8859_1))
                .doesNotContain("secret");
    }

    @Test
    void aFailureBeforeTheHandlerSkipsReadAfterInvocation() {
        var recorder = new Recorder();
        var pipeline = pipeline(service(), b -> b.interceptors(recorder));
        var response = InProcessExchange.call(pipeline,
                request("SimpleScalarProperties", ByteBuffer.wrap(new byte[] {(byte) 0xFF, 0x01})));
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(recorder.calls).containsExactly(
                "readBeforeExecution",
                "modifyBeforeRouting",
                "readAfterRouting",
                "readBeforeAuthentication",
                "readAfterAuthentication",
                "readBeforeDeserialization",
                "modifyBeforeSerialization",
                "readBeforeSerialization",
                "readAfterSerialization",
                "modifyBeforeTransmit",
                "readBeforeTransmit",
                "readAfterTransmit",
                "readAfterExecution");
    }

    @Test
    void modifyBeforeSerializationCanRecoverFromAnError() {
        var recover = new ServerInterceptor() {
            @Override
            @SuppressWarnings("unchecked")
            public <O extends SerializableStruct> Outcome<O> modifyBeforeSerialization(OutputHook<?, O, ?> hook) {
                return hook.error() instanceof InvalidGreeting
                        ? Outcome.success((O) GreetingWithErrorsOutput.builder().greeting("recovered").build())
                        : hook.outcome();
            }
        };
        var pipeline = pipeline(service(), b -> b.interceptors(recover));
        var response = InProcessExchange.call(pipeline, greeting());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(CODEC.deserializeShape(response.body().asByteBuffer(), GreetingWithErrorsOutput.builder())
                .getGreeting()).isEqualTo("recovered");
    }

    @Test
    void aReadHookThatThrowsDoesNotReplaceTheRequestsError() {
        var noisy = new ServerInterceptor() {
            @Override
            public void readBeforeSerialization(OutputHook<?, ?, ?> hook) {
                throw new IllegalStateException("hook failed");
            }
        };
        var recorder = new Recorder();
        var pipeline = pipeline(service(), b -> b.interceptors(noisy, recorder));
        // Without a prior error, the hook's failure is the request's failure.
        assertThat(InProcessExchange.call(pipeline, scalars("x")).statusCode()).isEqualTo(500);
        // With one, the modeled error is still what the caller sees.
        assertThat(InProcessExchange.call(pipeline, greeting()).statusCode()).isEqualTo(400);
        assertThat(recorder.completion.error()).isInstanceOf(InvalidGreeting.class);
    }

    @Test
    void anUnknownOperationIsRenderedByTheClaimingProtocolAndSkipsOperationHooks() {
        var recorder = new Recorder();
        var pipeline = pipeline(service(), b -> b.interceptors(recorder));
        var response = InProcessExchange.call(pipeline, request("Nope", ByteBuffer.allocate(0)));
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("content-type")).isEqualTo("application/cbor");
        assertThat(recorder.calls).containsExactly(
                "readBeforeExecution",
                "modifyBeforeRouting",
                "readAfterSerialization",
                "modifyBeforeTransmit",
                "readBeforeTransmit",
                "readAfterTransmit",
                "readAfterExecution");
        assertThat(recorder.completion.operation()).isNull();
        assertThat(recorder.completion.protocol()).isEqualTo(Rpcv2CborTrait.ID);
    }

    @Test
    void aRequestNoProtocolClaimsGetsAPlainResponse() {
        var pipeline = pipeline(service(), b -> b);
        var response = InProcessExchange.call(pipeline,
                HttpRequest.create().setMethod("GET").setUri(SmithyUri.of("http://localhost/whatever")));
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("content-type")).isEqualTo("text/plain");
    }

    private static final List<String> EARLY_HOOKS = List.of("readBeforeExecution", "modifyBeforeRouting");
    private static final List<String> UNROUTED_HOOKS = List.of(
            "readAfterSerialization",
            "modifyBeforeTransmit",
            "readBeforeTransmit",
            "readAfterTransmit",
            "readAfterExecution");

    private static HttpRequest unroutable() {
        return HttpRequest.create().setMethod("GET").setUri(SmithyUri.of("http://localhost/whatever"));
    }

    @Test
    void aScopedInterceptorRunsOnlyForRequestsRoutedToItsOperations() {
        var scoped = new RoutedRecorder();
        var pipeline = pipeline(service(),
                b -> b.addInterceptor(scoped, InterceptorScope.forOperations("GreetingWithErrors")));
        InProcessExchange.call(pipeline, scalars("x"));
        assertThat(scoped.calls).isEmpty();
        // A request that is never routed is not one of its operation's either.
        assertThat(InProcessExchange.call(pipeline, unroutable()).statusCode()).isEqualTo(404);
        assertThat(scoped.calls).isEmpty();
        InProcessExchange.call(pipeline, greeting());
        assertThat(scoped.calls).containsExactlyElementsOf(ALL_HOOKS.subList(2, ALL_HOOKS.size()));
    }

    @Test
    void aScopedInterceptorThatOverridesAHookBeforeRoutingIsRefused() {
        assertThatThrownBy(() -> pipeline(service(),
                b -> b.addInterceptor(new Recorder(), InterceptorScope.forOperations("GreetingWithErrors"))))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: app/interceptor-2 is scoped and overrides readBeforeExecution
                                  app/interceptor-2   ServerBuilder.addInterceptor (declaration 2), %s
                                  readBeforeExecution and modifyBeforeRouting run for every request, before its operation is known, so a scope
                                  cannot choose the requests they run for. Say alsoBeforeRouting() in the interceptor's placement to run them for
                                  every request, or register the interceptor without a scope."""
                                .formatted(Recorder.class.getName()));
    }

    @Test
    void aScopedInterceptorTakesPartBeforeRoutingOnlyIfItSaysSo() {
        var scoped = new Recorder();
        var pipeline = pipeline(service(),
                b -> b.addInterceptor("scoped",
                        scoped,
                        binding -> binding
                                .scope(InterceptorScope.forOperations("GreetingWithErrors").toOperationScope())
                                .alsoBeforeRouting()));
        InProcessExchange.call(pipeline, scalars("x"));
        // Before routing there is no operation: it sees the start of every request.
        assertThat(scoped.calls).containsExactlyElementsOf(EARLY_HOOKS);
        scoped.calls.clear();
        // It did not ask for requests that are never routed, so it sees their start and not their end.
        InProcessExchange.call(pipeline, unroutable());
        assertThat(scoped.calls).containsExactlyElementsOf(EARLY_HOOKS);
        scoped.calls.clear();
        InProcessExchange.call(pipeline, greeting());
        assertThat(scoped.calls).containsExactlyElementsOf(ALL_HOOKS);
    }

    @Test
    void aScopedInterceptorTakesPartInUnroutedRequestsOnlyIfItSaysSo() {
        var scoped = new RoutedRecorder();
        var pipeline = pipeline(service(),
                b -> b.addInterceptor("scoped",
                        scoped,
                        binding -> binding.scope(OperationScope.operations(GreetingWithErrors.instance().schema().id()))
                                .alsoUnrouted()));
        InProcessExchange.call(pipeline, unroutable());
        assertThat(scoped.calls).containsExactlyElementsOf(UNROUTED_HOOKS);
        scoped.calls.clear();
        InProcessExchange.call(pipeline, scalars("x"));
        assertThat(scoped.calls).isEmpty();
    }

    @Test
    void anUnscopedInterceptorTakesPartEverywhereWhateverScopeAllIsCalled() {
        for (Function<ServerBuilder, ServerBuilder> register : List.<Function<ServerBuilder, ServerBuilder>>of(
                b -> b.addInterceptor(new Recorder()),
                b -> b.addInterceptor(new Recorder(), InterceptorScope.ALL),
                b -> b.addInterceptor(new Recorder(), OperationScope.ALL),
                b -> b.addInterceptor("named", new Recorder(), binding -> binding.scope(OperationScope.ALL)))) {
            var config = register.apply(Server.builder().addService(service())).toConfig();
            var recorder = (Recorder) config.interceptorOrder().at(Point.READ_BEFORE_EXECUTION).get(0).interceptor();
            var pipeline = ServerPipeline.create(config);
            InProcessExchange.call(pipeline, unroutable());
            var expected = new ArrayList<>(EARLY_HOOKS);
            expected.addAll(UNROUTED_HOOKS);
            assertThat(recorder.calls).containsExactlyElementsOf(expected);
        }
        // A predicate that happens to select every operation is still a scope.
        assertThatThrownBy(() -> pipeline(service(), b -> b.addInterceptor(new Recorder(), operation -> true)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("is scoped and overrides readBeforeExecution");
    }

    @Test
    void bandsOrderInterceptorsAtAPointAndTheRegistrationOrderDecidesInsideABand() {
        var order = new ArrayList<String>();
        class Named implements ServerInterceptor {
            private final String name;

            Named(String name) {
                this.name = name;
            }

            @Override
            public void readAfterRouting(OperationRequestHook<?, ?, ?> hook) {
                order.add("routing:" + name);
            }

            @Override
            public void readAfterExecution(CompletionHook hook) {
                order.add("end:" + name);
            }
        }
        var pipeline = pipeline(service(),
                b -> b.addInterceptor("a", new Named("a"), binding -> binding.at(Point.READ_AFTER_EXECUTION, Band.LATE))
                        .addInterceptor(new Named("b"))
                        .addInterceptor("c", new Named("c"), binding -> binding.band(Band.EARLY))
                        .addInterceptor("d",
                                new Named("d"),
                                binding -> binding.band(Band.LATE).at(Point.READ_AFTER_EXECUTION, Band.EARLY))
                        .addInterceptor("e", new Named("e"), binding -> binding.band(Band.EARLY)));
        InProcessExchange.call(pipeline, scalars("x"));
        assertThat(order).containsExactly(
                "routing:c",
                "routing:e",
                "routing:a",
                "routing:b",
                "routing:d",
                "end:c",
                "end:d",
                "end:e",
                "end:b",
                "end:a");
    }

    @Test
    void aPlacementThatNamesAPointTheInterceptorDoesNotTakePartInIsRefused() {
        var interceptor = new ServerInterceptor() {
            @Override
            public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {}
        };
        assertThatThrownBy(() -> pipeline(service(),
                b -> b.addInterceptor("report",
                        interceptor,
                        binding -> binding.at(Point.READ_AFTER_EXECUTION, Band.LATE))))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: app/report names a point it does not take part in
                          app/report   ServerBuilder.addInterceptor (declaration 2), %s
                          at(READ_AFTER_EXECUTION, LATE): the interceptor does not override readAfterExecution
                          It takes part in: [READ_AFTER_TRANSMIT].""".formatted(interceptor.getClass().getName()));
    }

    @Test
    void twoInterceptorsCannotHaveOneName() {
        assertThatThrownBy(() -> pipeline(service(),
                b -> b.addInterceptor("audit", new Recorder(), binding -> {})
                        .addInterceptor("audit", new RoutedRecorder(), binding -> {})))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage("""
                        Cannot build server: 2 contributions have the id app/audit
                          ServerBuilder.addInterceptor (declaration 2), %s
                          ServerBuilder.addInterceptor (declaration 3), %s
                          A contribution id names exactly one contribution. Give one of them another name."""
                        .formatted(Recorder.class.getName(), RoutedRecorder.class.getName()));
        // A name can also collide with one the server gives: the third declaration is app/interceptor-3.
        assertThatThrownBy(() -> pipeline(service(),
                b -> b.addInterceptor("interceptor-3", new Recorder(), binding -> {}).addInterceptor(new Recorder())))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("2 contributions have the id app/interceptor-3");
    }

    // ---- one authorizer, one metrics factory, one authenticator per scheme

    /**
     * How a message names the class of a lambda written in this class: without the number and the address the
     * virtual machine gives it, which differ from one run to the next.
     */
    private static final String LAMBDA = ServerPipelineTest.class.getName() + "$$Lambda";

    @Test
    void aSecondDifferentAuthorizerIsRefused() {
        Authorizer first = hook -> {};
        Authorizer second = hook -> {};
        assertThatThrownBy(() -> pipeline(service(), b -> b.authorizer(first).authorizer(second)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: 2 different authorizers were given
                                  app/authorizer-2   ServerBuilder.authorizer (declaration 2), %s
                                  app/authorizer-3   ServerBuilder.authorizer (declaration 3), %s
                                  A server has one authorizer, and a second call does not replace the first. Remove one of the calls."""
                                .formatted(LAMBDA, LAMBDA));
    }

    @Test
    void theSameAuthorizerTwiceIsOneAndNullMeansNoneButTakesNothingBack() {
        Authorizer authorizer = hook -> {};
        assertThat(Server.builder()
                .addService(service())
                .authorizer(authorizer)
                .authorizer(authorizer)
                .toConfig()
                .authorizer()).isSameAs(authorizer);
        assertThat(Server.builder().addService(service()).authorizer(null).toConfig().authorizer()).isNull();
        assertThat(Server.builder()
                .addService(service())
                .authorizer(null)
                .authorizer(authorizer)
                .toConfig()
                .authorizer()).isSameAs(authorizer);
        assertThatThrownBy(
                () -> Server.builder().addService(service()).authorizer(authorizer).authorizer(null).toConfig())
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: the authorizer was given and then cleared
                                  app/authorizer-2   ServerBuilder.authorizer (declaration 2), %s
                                  ServerBuilder.authorizer(null) (declaration 3)
                                  A second call does not replace the first, and null does not take a value back. Remove one of the calls."""
                                .formatted(LAMBDA));
    }

    @Test
    void aSecondDifferentMetricsFactoryIsRefused() {
        MetricsWriterFactory first = () -> null;
        MetricsWriterFactory second = () -> null;
        assertThat(Server.builder()
                .addService(service())
                .metricsFactory(first)
                .metricsFactory(first)
                .toConfig()
                .metricsFactory()).isSameAs(first);
        assertThatThrownBy(() -> pipeline(service(), b -> b.metricsFactory(first).metricsFactory(second)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: 2 different metrics factories were given
                                  app/metrics-factory-2   ServerBuilder.metricsFactory (declaration 2), %s
                                  app/metrics-factory-3   ServerBuilder.metricsFactory (declaration 3), %s
                                  A server has one metrics factory, and a second call does not replace the first. Remove one of the calls."""
                                .formatted(LAMBDA, LAMBDA));
    }

    @Test
    void aSecondDifferentAuthenticatorForASchemeIsRefused() {
        var first = bearer();
        var second = bearer();
        var apiKey = new Authenticator() {
            @Override
            public ShapeId schemeId() {
                return ShapeId.from("smithy.api#httpApiKeyAuth");
            }

            @Override
            public Identity authenticate(AuthenticationRequest request) {
                return null;
            }
        };
        // The same one twice is one, and another scheme's adds up.
        assertThat(Server.builder()
                .addService(service())
                .addAuthenticator(first)
                .addAuthenticator(apiKey)
                .addAuthenticator(first)
                .toConfig()
                .authenticators()).containsExactly(first, apiKey);
        assertThatThrownBy(() -> pipeline(service(),
                b -> b.addAuthenticator(first).addAuthenticator(apiKey).addAuthenticator(second)))
                .isInstanceOf(ServerAssemblyException.class)
                .hasMessage(
                        """
                                Cannot build server: 2 different authenticators for scheme smithy.api#httpBearerAuth were given
                                  app/authenticator-2   ServerBuilder.addAuthenticator (declaration 2), %s
                                  app/authenticator-4   ServerBuilder.addAuthenticator (declaration 4), %s
                                  A scheme has one authenticator, and a second call does not replace the first. Remove one of the calls."""
                                .formatted(first.getClass().getName(), second.getClass().getName()));
    }

    @Test
    void interceptCallNestsInRegistrationOrderAndProceedsOnce() {
        var order = new ArrayList<String>();
        class Wrapper implements ServerInterceptor {
            private final String name;
            private final boolean twice;

            Wrapper(String name, boolean twice) {
                this.name = name;
                this.twice = twice;
            }

            @Override
            public boolean interceptCalls() {
                return true;
            }

            @Override
            public <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
                    InputHook<I, O, ?> hook,
                    NextCall<I, O> next
            ) {
                order.add(name + ":in");
                O output = next.proceed(hook.input());
                if (twice) {
                    next.proceed(hook.input());
                }
                order.add(name + ":out");
                return output;
            }
        }
        var pipeline = pipeline(service(), b -> b.interceptors(new Wrapper("a", false), new Wrapper("b", false)));
        assertThat(InProcessExchange.call(pipeline, scalars("x")).statusCode()).isEqualTo(200);
        assertThat(order).containsExactly("a:in", "b:in", "b:out", "a:out");

        var twice = pipeline(service(), b -> b.interceptors(new Wrapper("c", true)));
        assertThat(InProcessExchange.call(twice, scalars("x")).statusCode()).isEqualTo(500);
    }

    @Test
    void modifyBeforeRoutingCanRewriteTheRequestAndModifyBeforeTransmitTheResponse() {
        var rewrite = new ServerInterceptor() {
            @Override
            public <RequestT> RequestT modifyBeforeRouting(RequestHook<RequestT> hook) {
                var http = hook.mapRequest(HttpRequest.class);
                return hook.asRequestType(http.toModifiableCopy()
                        .setUri(SmithyUri
                                .of("http://localhost/service/RpcV2Protocol/operation/SimpleScalarProperties")));
            }

            @Override
            public <ResponseT> ResponseT modifyBeforeTransmit(ResponseHook<?, ?, ?, ResponseT> hook) {
                var http = hook.mapResponse(HttpResponse.class);
                return hook.asResponseType(http.toModifiableCopy().setHeader("x-added", "yes"));
            }
        };
        var pipeline = pipeline(service(), b -> b.interceptors(rewrite));
        var request = request("DoesNotExist",
                CODEC.serialize(SimpleScalarPropertiesInput.builder().stringValue("rewritten").build()));
        var response = InProcessExchange.call(pipeline, request);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(stringValue(response)).isEqualTo("rewritten");
        assertThat(response.headers().firstValue("x-added")).isEqualTo("yes");
    }

    @Test
    void modifyBeforeValidationReplacesTheInput() {
        var replace = new ServerInterceptor() {
            @Override
            public <I extends SerializableStruct> I modifyBeforeValidation(InputHook<I, ?, ?> hook) {
                return hook.asInputType(SimpleScalarPropertiesInput.builder().stringValue("replaced").build());
            }
        };
        var pipeline = pipeline(service(),
                b -> b.addInterceptor(replace, InterceptorScope.forOperations("SimpleScalarProperties")));
        assertThat(stringValue(InProcessExchange.call(pipeline, scalars("original")))).isEqualTo("replaced");
    }

    // ---- review findings

    @Test
    void aSerializationExceptionFromTheHandlerIsAnInternalFailureNotAClientError() {
        var pipeline = pipeline(service((input, context) -> {
            throw new SerializationException("secret detail");
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()), b -> b);
        var response = InProcessExchange.call(pipeline, scalars("x"));
        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(StandardCharsets.ISO_8859_1.decode(response.body().asByteBuffer()).toString())
                .doesNotContain("secret");
    }

    @Test
    void aResponseReadHookThatThrowsKeepsTheErrorResponseAlreadyRendered() {
        var noisy = new ServerInterceptor() {
            @Override
            public void readAfterSerialization(ResponseHook<?, ?, ?, ?> hook) {
                throw new IllegalStateException("after serialization");
            }

            @Override
            public void readBeforeTransmit(ResponseHook<?, ?, ?, ?> hook) {
                throw new IllegalStateException("before transmit");
            }
        };
        var pipeline = pipeline(service(),
                b -> b.addInterceptor(noisy, InterceptorScope.forOperations("GreetingWithErrors")));
        // The modeled 400 is what the caller gets, not a 500 from the hook.
        assertThat(InProcessExchange.call(pipeline, greeting()).statusCode()).isEqualTo(400);

        var always = pipeline(service(), b -> b.interceptors(noisy));
        // With no earlier failure, the hook's failure fails the request.
        assertThat(InProcessExchange.call(always, scalars("x")).statusCode()).isEqualTo(500);
    }

    @Test
    void readAfterInvocationRunsOnlyIfTheHandlerWasEntered() {
        var shortCircuit = new ServerInterceptor() {
            @Override
            public boolean interceptCalls() {
                return true;
            }

            @Override
            @SuppressWarnings("unchecked")
            public <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
                    InputHook<I, O, ?> hook,
                    NextCall<I, O> next
            ) {
                // A cache hit: the handler is never called.
                return (O) SimpleScalarPropertiesOutput.builder().stringValue("cached").build();
            }
        };
        var recorder = new Recorder();
        var pipeline = pipeline(service(), b -> b.interceptors(shortCircuit, recorder));
        assertThat(stringValue(InProcessExchange.call(pipeline, scalars("x")))).isEqualTo("cached");
        assertThat(recorder.calls).doesNotContain("readAfterInvocation", "interceptCall")
                .contains("modifyBeforeSerialization");
    }

    @Test
    void aRequestRejectedAtAdmissionFailsThroughItsOperationsHooks() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var scoped = new Recorder();
        var other = new Recorder();
        var pipeline = pipeline(service((input, context) -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.maxConcurrentRequests(1)
                        .addInterceptor("scoped",
                                scoped,
                                binding -> binding
                                        .scope(InterceptorScope.forOperations("GreetingWithErrors").toOperationScope())
                                        .alsoBeforeRouting())
                        .addInterceptor("other",
                                other,
                                binding -> binding
                                        .scope(InterceptorScope.forOperations("RecursiveShapes").toOperationScope())
                                        .alsoBeforeRouting()));
        var thread = Thread.ofVirtual().start(() -> InProcessExchange.call(pipeline, scalars("x")));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        scoped.calls.clear();
        other.calls.clear();
        assertThat(InProcessExchange.call(pipeline, greeting()).statusCode()).isEqualTo(429);
        release.countDown();
        thread.join();
        assertThat(scoped.calls).containsExactly(
                "readBeforeExecution",
                "modifyBeforeRouting",
                "modifyBeforeSerialization",
                "readBeforeSerialization",
                "readAfterSerialization",
                "modifyBeforeTransmit",
                "readBeforeTransmit",
                "readAfterTransmit",
                "readAfterExecution");
        // An interceptor scoped to another operation that asked for the hooks before routing sees only those.
        assertThat(other.calls).containsExactly("readBeforeExecution", "modifyBeforeRouting");
    }

    @Test
    void theRequestIsFrozenAfterRouting() {
        var seen = new ArrayList<Object>();
        var rewrite = new ServerInterceptor() {
            @Override
            public <RequestT> RequestT modifyBeforeRouting(RequestHook<RequestT> hook) {
                return hook.asRequestType(hook.mapRequest(HttpRequest.class).toModifiableCopy().setHeader("x-a", "1"));
            }

            @Override
            public void readAfterAuthentication(OperationRequestHook<?, ?, ?> hook) {
                seen.add(hook.request());
            }
        };
        var pipeline = pipeline(service(), b -> b.interceptors(rewrite));
        assertThat(InProcessExchange.call(pipeline, scalars("x")).statusCode()).isEqualTo(200);
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0)).isNotInstanceOf(software.amazon.smithy.java.http.api.ModifiableHttpRequest.class);
        var request = (HttpRequest) seen.get(0);
        assertThat(request.headers().firstValue("x-a")).isEqualTo("1");
        assertThat(request.headers()).isNotInstanceOf(software.amazon.smithy.java.http.api.ModifiableHttpHeaders.class);
        assertThat(request.body().asByteBuffer().isReadOnly()).isTrue();
    }

    @Test
    void theProtocolMarkerClaimsARequestWhateverItsMethod() {
        var pipeline = pipeline(service(), b -> b);
        var get = scalars("x").toModifiableCopy().setMethod("GET");
        var response = InProcessExchange.call(pipeline, get);
        // Claimed by rpcv2Cbor on the header, then rejected by it: not left for another protocol.
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("content-type")).isEqualTo("application/cbor");
    }

    @Test
    void theCompletionSnapshotHoldsNoLiveRequestState() {
        var recorder = new Recorder();
        var pipeline = pipeline(service(), b -> b.interceptors(recorder));
        InProcessExchange.call(pipeline, scalars("x"));
        var context = recorder.completion.context();
        assertThat(context).isNotInstanceOf(software.amazon.smithy.java.server.core.ServerCall.class);
        assertThat(context.requestId()).hasSize(32);
        assertThat(context.operation()).isSameAs(SimpleScalarProperties.instance());
    }

    // ---- second review round

    /** An exchange whose termination result and arguments the test controls and records. */
    static class ObservedExchange implements ServerExchange {
        private final InProcessExchange delegate;
        private final boolean terminateResult;
        final List<String> events = new ArrayList<>();

        ObservedExchange(HttpRequest request, boolean terminateResult) {
            this.delegate = new InProcessExchange(request);
            this.terminateResult = terminateResult;
        }

        /** The response the pipeline committed, or null. */
        HttpResponse delegateResponse() {
            return delegate.response();
        }

        @Override
        public String method() {
            return delegate.method();
        }

        @Override
        public String path() {
            return delegate.path();
        }

        @Override
        public String rawQuery() {
            return delegate.rawQuery();
        }

        @Override
        public HttpHeaders headers() {
            return delegate.headers();
        }

        @Override
        public HttpVersion version() {
            return delegate.version();
        }

        @Override
        public ConnectionInfo connection() {
            return delegate.connection();
        }

        @Override
        public long contentLength() {
            return delegate.contentLength();
        }

        @Override
        public ByteBuffer readBody(long maxBytes) {
            return delegate.readBody(maxBytes);
        }

        @Override
        public InputStream bodyStream() {
            return delegate.bodyStream();
        }

        @Override
        public void respond(int status, HttpHeaders headers, ByteBuffer body) {
            events.add("respond");
            delegate.respond(status, headers, body);
        }

        @Override
        public void respond(int status, HttpHeaders headers, DataStream body) {
            events.add("respond");
            delegate.respond(status, headers, body);
        }

        @Override
        public boolean isCommitted() {
            return delegate.isCommitted();
        }

        @Override
        public boolean terminate(boolean awaitTransmission) {
            events.add("terminate:" + awaitTransmission);
            return terminateResult;
        }
    }

    @Test
    void aResponseThatWasNotWrittenIsReportedAsAFailure() {
        var records = new ArrayList<MetricsRecord>();
        var recorder = new Recorder();
        var pipeline = pipeline(service(), b -> b.interceptors(recorder).addMetricsSink(records::add));
        var exchange = new ObservedExchange(scalars("x"), false);
        pipeline.handle(exchange);
        assertThat(records).hasSize(1);
        assertThat(records.get(0).property(ServerMetrics.OUTCOME)).isEqualTo(ServerMetrics.OUTCOME_FRAMEWORK_FAILURE);
        assertThat(records.get(0).property(ServerMetrics.ERROR_TYPE)).isEqualTo("java.io.IOException");
        assertThat(records.get(0).count(ServerMetrics.TRANSMIT_FAILURE)).isEqualTo(1);
        assertThat(recorder.completion.error()).isInstanceOf(java.io.IOException.class);
        assertThat(recorder.completion.responseComplete()).isFalse();
        // Completion is reported after termination, and the transport was asked to wait for the write.
        assertThat(exchange.events).containsExactly("respond", "terminate:true");
    }

    @Test
    void terminationWaitsForTheWriteOnlyWhenObservedOrLimited() {
        var unobserved = new ObservedExchange(scalars("x"), true);
        pipeline(service(), b -> b).handle(unobserved);
        assertThat(unobserved.events).containsExactly("respond", "terminate:false");

        // A metrics sink is told how the request ended, so the end has to be known.
        var metered = new ObservedExchange(scalars("x"), true);
        pipeline(service(), b -> b.addMetricsSink(record -> {})).handle(metered);
        assertThat(metered.events).containsExactly("respond", "terminate:true");

        // A concurrency limit counts a response that is still being written.
        var limited = new ObservedExchange(scalars("x"), true);
        pipeline(service(), b -> b.maxConcurrentRequests(4)).handle(limited);
        assertThat(limited.events).containsExactly("respond", "terminate:true");
    }

    @Test
    void theCompletionSnapshotDoesNotChangeAfterwards() {
        var key = Context.<String>key("test-attribute");
        var live = new ArrayList<RequestContext>();
        var recorder = new Recorder();
        var pipeline = pipeline(service((input, context) -> {
            context.attributes().put(key, "during");
            live.add(context);
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()), b -> b.interceptors(recorder));
        InProcessExchange.call(pipeline, scalars("x"));
        var snapshot = recorder.completion.context();
        assertThat(snapshot.attributes().get(key)).isEqualTo("during");
        // The handler kept its context and changes it later: the report is unaffected, and cannot be changed.
        live.get(0).attributes().put(key, "after");
        assertThat(snapshot.attributes().get(key)).isEqualTo("during");
        assertThatThrownBy(() -> snapshot.attributes().put(key, "tampered"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void aValueInTheAttributesIsSetOnlyWithItsKey() {
        var key = Context.<String>key("owner-attribute");
        var readOnly = key.readOnly();
        var seen = new ArrayList<String>();
        var refused = new ArrayList<Throwable>();
        var recorder = new Recorder();
        var pipeline = pipeline(service((input, context) -> {
            var attributes = context.attributes();
            // Nobody has written to the attributes yet: a context from elsewhere cannot be copied in.
            try {
                Context.create().put(key, "replayed").copyTo(attributes);
            } catch (UnsupportedOperationException e) {
                refused.add(e);
            }
            attributes.put(key, "first");
            // A reader has the read-only key and the attributes, and tries to put an older value back.
            var snapshot = Context.modifiableCopy(attributes);
            attributes.put(key, "second");
            try {
                snapshot.copyTo(attributes);
            } catch (UnsupportedOperationException e) {
                refused.add(e);
            }
            seen.add(attributes.get(readOnly));
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()), b -> b.interceptors(recorder));
        InProcessExchange.call(pipeline, scalars("x"));

        assertThat(refused).hasSize(2);
        assertThat(seen).containsExactly("second");
        // The completion snapshot is still a copy of the attributes, readable with either key, and copies out.
        var completed = recorder.completion.context().attributes();
        assertThat(completed.get(readOnly)).isEqualTo("second");
        assertThat(completed.get(key)).isEqualTo("second");
        assertThat(Context.modifiableCopy(completed).get(key)).isEqualTo("second");
    }

    /** Replaces the body, reads it as an authenticator would, then scribbles on the bytes it supplied. */
    private static ServerInterceptor replaceThenScribble(byte[] supplied, DataStream body, List<ByteBuffer> seen) {
        return new ServerInterceptor() {
            @Override
            public <RequestT> RequestT modifyBeforeRouting(RequestHook<RequestT> hook) {
                return hook.asRequestType(hook.mapRequest(HttpRequest.class).toModifiableCopy().setBody(body));
            }

            @Override
            public void readAfterAuthentication(OperationRequestHook<?, ?, ?> hook) {
                // Reading the body buffers it, as verifying a signature would.
                seen.add(hook.mapRequest(HttpRequest.class).body().asByteBuffer());
                // The interceptor kept the array it supplied and changes it after the body was verified.
                Arrays.fill(supplied, (byte) 0);
            }
        };
    }

    @Test
    void aReplacedRequestBodyIsOwnedAndReadOnly() {
        for (boolean honest : new boolean[] {true, false}) {
            byte[] supplied =
                    toBytes(CODEC.serialize(SimpleScalarPropertiesInput.builder().stringValue("good").build()));
            // The second stream wraps the same array but claims an unknown length and no replay: ownership must
            // not depend on what the stream says about itself.
            DataStream body = honest
                    ? DataStream.ofBytes(supplied, "application/cbor")
                    : DataStream.withMetadata(DataStream.ofBytes(supplied), "application/cbor", -1L, false);
            var seen = new ArrayList<ByteBuffer>();
            var pipeline = pipeline(service(), b -> b.interceptors(replaceThenScribble(supplied, body, seen)));
            var response = InProcessExchange.call(pipeline, scalars("original"));
            assertThat(response.statusCode()).as("honest=" + honest).isEqualTo(200);
            assertThat(stringValue(response)).isEqualTo("good");
            assertThat(seen.get(0).isReadOnly()).isTrue();
        }
    }

    @Test
    void aReplacedRequestBodyIsHeldToTheBodyLimitAndItsHeadIsConsistent() {
        byte[] big = new byte[4096];
        var lengths = new ArrayList<String>();
        var replace = new ServerInterceptor() {
            @Override
            public <RequestT> RequestT modifyBeforeRouting(RequestHook<RequestT> hook) {
                return hook.asRequestType(hook.mapRequest(HttpRequest.class)
                        .toModifiableCopy()
                        .setBody(DataStream.ofBytes(big, "application/cbor")));
            }

            @Override
            public void readAfterRouting(OperationRequestHook<?, ?, ?> hook) {
                lengths.add(hook.mapRequest(HttpRequest.class).headers().firstValue("content-length"));
            }
        };
        var pipeline = pipeline(service(), b -> b.interceptors(replace).maxRequestBodyBytes(1024));
        assertThat(InProcessExchange.call(pipeline, scalars("x")).statusCode()).isEqualTo(413);
        // The head later hooks see describes the replaced body, not the one from the wire.
        assertThat(lengths).containsExactly("4096");
    }

    @Test
    void aReplacedBodyThatIsNeverReadIsStillReleased() {
        var closed = new AtomicInteger();
        var source = new ByteArrayInputStream(new byte[16]) {
            @Override
            public void close() {
                closed.incrementAndGet();
            }
        };
        var replace = new ServerInterceptor() {
            @Override
            public <RequestT> RequestT modifyBeforeRouting(RequestHook<RequestT> hook) {
                return hook.asRequestType(hook.mapRequest(HttpRequest.class)
                        .toModifiableCopy()
                        .setBody(DataStream.ofInputStream(source)));
            }
        };
        // Authentication rejects the request before anything reads the body.
        var pipeline = pipeline(authenticatedService(new ArrayList<>()),
                b -> b.interceptors(replace).addAuthenticator(bearer()));
        assertThat(InProcessExchange.call(pipeline, scalars("x")).statusCode()).isEqualTo(401);
        assertThat(closed.get()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void anAttributeThatCannotBeCopiedDoesNotStopTerminationOrReporting() {
        var key = Context.<String>key("uncopyable", value -> {
            throw new IllegalStateException("cannot copy");
        });
        var records = new ArrayList<MetricsRecord>();
        var recorder = new Recorder();
        var pipeline = pipeline(service((input, context) -> {
            context.attributes().put(key, "value");
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.interceptors(recorder).addMetricsSink(records::add));
        var exchange = new ObservedExchange(scalars("x"), true);
        pipeline.handle(exchange);
        assertThat(exchange.events).containsExactly("respond", "terminate:true");
        assertThat(recorder.completion.context().requestId()).isNotEmpty();
        assertThat(recorder.completion.context().attributes().get(key)).isNull();
        assertThat(records).hasSize(1);
        assertThat(records.get(0).property(ServerMetrics.OUTCOME)).isEqualTo(ServerMetrics.OUTCOME_SUCCESS);
        assertThat(records.get(0).property(ServerMetrics.REQUEST_ID))
                .isEqualTo(recorder.completion.context().requestId());
    }

    private static byte[] toBytes(ByteBuffer buffer) {
        byte[] bytes = new byte[buffer.remaining()];
        buffer.duplicate().get(bytes);
        return bytes;
    }

    @Test
    void optionalAuthNeedsAnAuthenticatorForEverySchemeItAdvertises() {
        var apiKey = ShapeId.from("smithy.api#httpApiKeyAuth");
        var operation = new Authenticated<>(SimpleScalarProperties.instance(), List.of(BEARER, apiKey), true);
        var service = Service.builder(RpcV2Protocol.$SCHEMA, TypeRegistry.empty(), new GeneratedSchemaIndex())
                .protocols(Rpcv2CborTrait.ID)
                .operation(operation, ECHO)
                .build();
        // Only bearer is covered: an invalid API key would otherwise be ignored and the request run as anonymous.
        assertThatThrownBy(() -> pipeline(service, b -> b.addAuthenticator(bearer())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("httpApiKeyAuth");

        var bearerOnly = new Authenticated<>(SimpleScalarProperties.instance(), List.of(BEARER), true);
        var covered = Service.builder(RpcV2Protocol.$SCHEMA, TypeRegistry.empty(), new GeneratedSchemaIndex())
                .protocols(Rpcv2CborTrait.ID)
                .operation(bearerOnly, ECHO)
                .build();
        var pipeline = pipeline(covered, b -> b.addAuthenticator(bearer()));
        // No credentials: anonymous is allowed. Bad credentials: rejected, not downgraded to anonymous.
        assertThat(InProcessExchange.call(pipeline, scalars("x")).statusCode()).isEqualTo(200);
        assertThat(InProcessExchange.call(pipeline, withAuthorization(scalars("x"), "Bearer bad")).statusCode())
                .isEqualTo(401);
    }

    // ---- authentication

    private record Caller(String name) implements Identity {}

    /** The generated operation, but with an auth scheme, as a model with {@code @httpBearerAuth} would have. */
    private record Authenticated<I extends SerializableStruct, O extends SerializableStruct>(
            ApiOperation<I, O> delegate,
            List<ShapeId> schemes,
            boolean optional) implements ApiOperation<I, O> {

        Authenticated(ApiOperation<I, O> delegate) {
            this(delegate, List.of(BEARER), false);
        }

        @Override
        public ShapeBuilder<I> inputBuilder() {
            return delegate.inputBuilder();
        }

        @Override
        public ShapeBuilder<O> outputBuilder() {
            return delegate.outputBuilder();
        }

        @Override
        public Schema schema() {
            return optional
                    ? Schema.createOperation(
                            delegate.schema().id(),
                            new OptionalAuthTrait())
                    : delegate.schema();
        }

        @Override
        public Schema inputSchema() {
            return delegate.inputSchema();
        }

        @Override
        public Schema outputSchema() {
            return delegate.outputSchema();
        }

        @Override
        public TypeRegistry errorRegistry() {
            return delegate.errorRegistry();
        }

        @Override
        public List<ShapeId> effectiveAuthSchemes() {
            return schemes;
        }

        @Override
        public List<Schema> errorSchemas() {
            return delegate.errorSchemas();
        }

        @Override
        public ApiService service() {
            return delegate.service();
        }
    }

    static Service authenticatedService(List<String> seenIdentities) {
        return Service.builder(RpcV2Protocol.$SCHEMA, TypeRegistry.empty(), new GeneratedSchemaIndex())
                .protocols(Rpcv2CborTrait.ID)
                .operation(new Authenticated<>(SimpleScalarProperties.instance()), (input, context) -> {
                    seenIdentities.add(String.valueOf(context.identity()));
                    return SimpleScalarPropertiesOutput.builder().stringValue(input.getStringValue()).build();
                })
                .build();
    }

    static Authenticator bearer() {
        return new Authenticator() {
            @Override
            public ShapeId schemeId() {
                return BEARER;
            }

            @Override
            public Identity authenticate(AuthenticationRequest request) {
                var header = ((HttpRequest) request.request()).headers().firstValue("authorization");
                if (header == null) {
                    return null;
                }
                if (!header.equals("Bearer good")) {
                    throw new IllegalArgumentException("bad token");
                }
                return new Caller("alice");
            }
        };
    }

    static HttpRequest withAuthorization(HttpRequest request, String value) {
        return request.toModifiableCopy().setHeader("authorization", value);
    }

    @Test
    void buildFailsWhenAnOperationRequiresAuthAndNoAuthenticatorIsRegistered() {
        var service = authenticatedService(new ArrayList<>());
        assertThatThrownBy(() -> pipeline(service, b -> b))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SimpleScalarProperties")
                .hasMessageContaining("disableAuthentication");
        // Explicitly disabled: served without authentication.
        assertThat(InProcessExchange.call(pipeline(service, ServerBuilder::disableAuthentication), scalars("x"))
                .statusCode()).isEqualTo(200);
    }

    @Test
    void authenticatesBeforeDeserialization() {
        var seen = new ArrayList<String>();
        var pipeline = pipeline(authenticatedService(seen), b -> b.addAuthenticator(bearer()));

        assertThat(InProcessExchange.call(pipeline, withAuthorization(scalars("x"), "Bearer good")).statusCode())
                .isEqualTo(200);
        assertThat(seen).containsExactly("Caller[name=alice]");

        // No credentials: unauthenticated.
        assertThat(InProcessExchange.call(pipeline, scalars("x")).statusCode()).isEqualTo(401);
        // The body an authenticator sees cannot be modified.
        var bodies = new ArrayList<ByteBuffer>();
        var inspecting = pipeline(authenticatedService(new ArrayList<>()), b -> b.addAuthenticator(new Authenticator() {
            @Override
            public ShapeId schemeId() {
                return BEARER;
            }

            @Override
            public Identity authenticate(AuthenticationRequest request) {
                bodies.add(request.body());
                return new Caller("bob");
            }
        }));
        assertThat(InProcessExchange.call(inspecting, scalars("x")).statusCode()).isEqualTo(200);
        assertThat(bodies.get(0).isReadOnly()).isTrue();
        assertThat(bodies.get(0).hasRemaining()).isTrue();

        // Invalid credentials: unauthenticated, and the body is never parsed.
        var garbage = request("SimpleScalarProperties", ByteBuffer.wrap(new byte[] {(byte) 0xFF}));
        assertThat(InProcessExchange.call(pipeline, withAuthorization(garbage, "Bearer bad")).statusCode())
                .isEqualTo(401);
        assertThat(seen).hasSize(1);
    }

    // ---- admission and observation

    @Test
    void rejectsRequestsOverTheConcurrencyLimitAsThrottled() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pipeline = pipeline(service((input, context) -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()), b -> b.maxConcurrentRequests(1));

        Supplier<HttpResponse> call = () -> InProcessExchange.call(pipeline, scalars("x"));
        var first = new HttpResponse[1];
        var thread = Thread.ofVirtual().start(() -> first[0] = call.get());
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(call.get().statusCode()).isEqualTo(429);
        release.countDown();
        thread.join();
        assertThat(first[0].statusCode()).isEqualTo(200);
        // The permit was released.
        assertThat(InProcessExchange.call(pipeline, greeting()).statusCode()).isEqualTo(200);
    }

    /** A stream that counts what is read from it and never ends within the test. */
    private static final class CountingStream extends InputStream {
        private final byte[] prefix;
        long read;

        CountingStream(byte[] prefix) {
            this.prefix = prefix;
        }

        @Override
        public int read() {
            long at = read++;
            return at < prefix.length ? prefix[(int) at] & 0xFF : 0;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            for (int i = 0; i < len; i++) {
                b[off + i] = (byte) read();
            }
            return len;
        }
    }

    @Test
    void theInProcessExchangeReadsNoMoreOfAStreamedBodyThanTheLimit() {
        var pipeline = pipeline(service(), b -> b.maxRequestBodyBytes(1024));
        var endless = new CountingStream(new byte[0]);
        var request = scalars("x").toModifiableCopy()
                .setBody(DataStream.ofInputStream(endless, "application/cbor", -1));

        var response = InProcessExchange.call(pipeline, request);

        assertThat(response.statusCode()).isEqualTo(413);
        // The limit and the byte that shows it was passed: not the stream to its end, which it does not have.
        assertThat(endless.read).isEqualTo(1025);
    }

    @Test
    void theInProcessExchangeReadsAStreamedBodyWithinTheLimit() {
        var pipeline = pipeline(service(), b -> b.maxRequestBodyBytes(Long.MAX_VALUE));
        var body = CODEC.serialize(SimpleScalarPropertiesInput.builder().stringValue("streamed").build());
        byte[] bytes = new byte[body.remaining()];
        body.get(bytes);
        var request = scalars("x").toModifiableCopy()
                .setBody(DataStream.ofInputStream(new ByteArrayInputStream(bytes), "application/cbor", -1));

        var response = InProcessExchange.call(pipeline, request);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(stringValue(response)).isEqualTo("streamed");
    }

    @Test
    void theInProcessExchangeRefusesADeclaredLengthNoArrayCanHold() {
        var pipeline = pipeline(service(), b -> b.maxRequestBodyBytes(Long.MAX_VALUE));
        var endless = new CountingStream(new byte[0]);
        var request = scalars("x").toModifiableCopy()
                .setBody(DataStream.ofInputStream(endless, "application/cbor", 1L << 32));

        var response = InProcessExchange.call(pipeline, request);

        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(endless.read).isZero();
    }

    @Test
    void aReplacedBodyThatDeclaresMoreThanAnArrayHoldsIsRefusedUnread() {
        for (long limit : new long[] {Long.MAX_VALUE, 1L << 33}) {
            var endless = new CountingStream(new byte[0]);
            var replace = new ServerInterceptor() {
                @Override
                public <RequestT> RequestT modifyBeforeRouting(RequestHook<RequestT> hook) {
                    return hook.asRequestType(hook.mapRequest(HttpRequest.class)
                            .toModifiableCopy()
                            .setBody(DataStream.ofInputStream(endless, "application/cbor", 1L << 32)));
                }
            };
            var pipeline = pipeline(service(), b -> b.interceptors(replace).maxRequestBodyBytes(limit));

            assertThat(InProcessExchange.call(pipeline, scalars("x")).statusCode()).isEqualTo(413);
            assertThat(endless.read).isZero();
        }
    }
}
