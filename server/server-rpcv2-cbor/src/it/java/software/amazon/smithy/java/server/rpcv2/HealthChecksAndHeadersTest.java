/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.greeting;
import static software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.pipeline;
import static software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.scalars;
import static software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.service;
import static software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.stringValue;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import smithy.protocoltests.rpcv2Cbor.model.InvalidGreeting;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarProperties;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesInput;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesOutput;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.ShapeBuilder;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.core.serde.ShapeDeserializer;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.io.ByteBufferUtils;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.server.HealthCheck;
import software.amazon.smithy.java.server.HealthStatus;
import software.amazon.smithy.java.server.RequestContext;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerBuilder;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.interceptors.OperationRequestHook;
import software.amazon.smithy.java.server.interceptors.RequestHook;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.Contributions;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
import software.amazon.smithy.protocol.traits.Rpcv2CborTrait;

/** What a server answers without an operation, and the response headers that do not depend on the result. */
class HealthChecksAndHeadersTest {

    private static HttpRequest get(String method, String target) {
        return HttpRequest.create().setMethod(method).setUri(SmithyUri.of("http://localhost" + target));
    }

    private static String text(HttpResponse response) {
        return new String(ByteBufferUtils.getBytes(response.body().asByteBuffer()), StandardCharsets.UTF_8);
    }

    // ---- health checks

    @Test
    void aHealthCheckAnswersItsExactPathAndNothingElse() {
        var pipeline = pipeline(service(), b -> b.addHealthCheck("/ping", HealthStatus::healthy));
        var response = InProcessExchange.call(pipeline, get("GET", "/ping"));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().contentType()).isEqualTo("text/plain");
        assertThat(text(response)).isEqualTo("healthy");
        for (var other : List.of("/ping/", "/ping?deep=true", "/ping?", "/Ping", "/x/ping", "/")) {
            assertThat(InProcessExchange.call(pipeline, get("GET", other)).statusCode()).as(other).isEqualTo(404);
        }
        assertThat(InProcessExchange.call(pipeline, get("POST", "/ping")).statusCode()).isEqualTo(404);
        assertThat(InProcessExchange.call(pipeline, get("HEAD", "/ping")).statusCode()).isEqualTo(404);
    }

    @Test
    void aHealthCheckThatThrowsOrReturnsNullIsUnhealthy() {
        var pipeline = pipeline(service(),
                b -> b.addHealthCheck("/throws", () -> {
                    throw new IllegalStateException("database password is hunter2");
                }).addHealthCheck("/null", () -> null).addHealthCheck("/own", () -> new HealthStatus(500, "failure")));
        for (var path : List.of("/throws", "/null")) {
            var response = InProcessExchange.call(pipeline, get("GET", path));
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(text(response)).isEqualTo("unhealthy");
        }
        var own = InProcessExchange.call(pipeline, get("GET", "/own"));
        assertThat(own.statusCode()).isEqualTo(500);
        assertThat(text(own)).isEqualTo("failure");
    }

    @Test
    void aHealthCheckRunsTheFirstAndTheLastHookAndHasAMetricsRecord() {
        var recorder = new ServerPipelineTest.Recorder();
        List<MetricsRecord> records = new ArrayList<>();
        var pipeline = pipeline(service(),
                b -> b.addHealthCheck("/ping", HealthStatus::healthy)
                        .addInterceptor(recorder)
                        .addMetricsSink(records::add));
        assertThat(InProcessExchange.call(pipeline, get("GET", "/ping")).statusCode()).isEqualTo(200);
        assertThat(recorder.calls).containsExactly("readBeforeExecution", "readAfterExecution");
        assertThat(recorder.completion.error()).isNull();
        assertThat(records).hasSize(1);
        assertThat(records.get(0).toString()).contains("/ping");
    }

    @Test
    void anInterceptorCannotTurnAnotherRequestIntoAHealthCheckOrAHealthCheckIntoAnother() {
        var checks = new AtomicInteger();
        var pipeline = pipeline(service(), b -> b.addHealthCheck("/ping", () -> {
            checks.incrementAndGet();
            return HealthStatus.healthy();
        }).addInterceptor(new ServerInterceptor() {
            @Override
            @SuppressWarnings("unchecked")
            public <RequestT> RequestT modifyBeforeRouting(RequestHook<RequestT> hook) {
                var request = (HttpRequest) hook.request();
                return (RequestT) request.toModifiableCopy().setUri(SmithyUri.of("http://localhost/ping"));
            }
        }));
        assertThat(InProcessExchange.call(pipeline, get("GET", "/other")).statusCode()).isEqualTo(404);
        assertThat(checks).hasValue(0);
    }

    @Test
    void aPathHasOneHealthCheckWhoeverGivesIt() {
        var plugin = new ServerPlugin() {
            @Override
            public PluginDescriptor descriptor() {
                return PluginDescriptor.builder("example.health").build();
            }

            @Override
            public void assemble(PluginContext context, Contributions out) {
                out.healthCheck("/ping", HealthStatus::healthy);
            }
        };
        var alone = Server.builder().addService(service()).addPlugin(plugin).toConfig();
        assertThat(alone.healthChecks()).containsOnlyKeys("/ping");
        assertThat(alone.assembly().healthChecks()).containsExactly("/ping");
        assertThat(alone.assembly().toString()).contains("Health checks, unauthenticated: /ping");
        ServerBuilder two = Server.builder()
                .addService(service())
                .addPlugin(plugin)
                .addHealthCheck("/ping", HealthStatus::healthy);
        assertThatThrownBy(two::toConfig).isInstanceOf(ServerAssemblyException.class)
                .hasMessageContaining("2 health checks answer /ping")
                .hasMessageContaining("ServerBuilder.addHealthCheck (call 1)")
                .hasMessageContaining("plugin example.health");
        HealthCheck check = HealthStatus::healthy;
        assertThatThrownBy(() -> Server.builder().addHealthCheck("ping", check))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Server.builder().addHealthCheck("/ping?a", check))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- the request id

    @Test
    void theRequestIdIsTakenFromTheHeaderAndEveryResponseHasItOnce() {
        var seen = new ArrayList<String>();
        var pipeline = pipeline(service((input, context) -> {
            seen.add(context.requestId());
            // A handler that sets the header itself does not make it two.
            context.addResponseHeader("X-Request-Id", "another");
            return SimpleScalarPropertiesOutput.builder().stringValue("ok").build();
        }, (input, context) -> {
            throw InvalidGreeting.builder().message("bad").build();
        }), b -> b.requestIdHeader("x-request-id").addHealthCheck("/ping", HealthStatus::healthy));

        var ok = InProcessExchange.call(pipeline, withId(scalars("a"), "abc-123"));
        assertThat(ok.headers().allValues("x-request-id")).startsWith("abc-123");
        assertThat(seen).containsExactly("abc-123");
        for (var request : List.of(greeting(), get("GET", "/nothing"), get("GET", "/ping"))) {
            var response = InProcessExchange.call(pipeline, withId(request, "abc-123"));
            assertThat(response.headers().allValues("x-request-id")).containsExactly("abc-123");
        }
        var generated = InProcessExchange.call(pipeline, greeting()).headers().allValues("x-request-id");
        assertThat(generated).hasSize(1);
        assertThat(generated.get(0)).hasSize(32);
    }

    private static HttpRequest withId(HttpRequest request, String id) {
        return request.toModifiableCopy().setHeader("x-request-id", id);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "a b", "caf\u00e9", "tab\there", "LONG"})
    void anIdThatIsNotFitForALogIsReplaced(String id) {
        String given = id.equals("LONG") ? "x".repeat(129) : id;
        var pipeline = pipeline(service(), b -> b.requestIdHeader("x-request-id"));
        var response = InProcessExchange.call(pipeline, withId(greeting(), given));
        assertThat(response.headers().allValues("x-request-id")).hasSize(1).doesNotContain(given);
    }

    @Test
    void withoutTheSettingNoResponseHasAnId() {
        var response = InProcessExchange.call(pipeline(service(), b -> b), withId(greeting(), "abc"));
        assertThat(response.headers().allValues("x-request-id")).isEmpty();
    }

    // ---- headers from the context

    @Test
    void aHeaderAddedBeforeARejectionIsOnTheErrorAndSharedHeadersStayClean() {
        var pipeline = pipeline(service(), b -> b.addInterceptor(new ServerInterceptor() {
            @Override
            public void readBeforeAuthentication(OperationRequestHook<?, ?, ?> hook) {
                hook.context().addResponseHeader("WWW-Authenticate", "Bearer");
                hook.context().addResponseHeader("www-authenticate", "Basic");
            }
        }));
        var error = InProcessExchange.call(pipeline, greeting());
        assertThat(error.statusCode()).isEqualTo(400);
        assertThat(error.headers().allValues("www-authenticate")).containsExactly("Bearer", "Basic");
        var ok = InProcessExchange.call(pipeline, scalars("x"));
        assertThat(stringValue(ok)).isEqualTo("x");
        assertThat(ok.headers().allValues("www-authenticate")).containsExactly("Bearer", "Basic");
    }

    @Test
    void theFallbackForAFailedResponseHookHasTheHeadersOnce() {
        var pipeline = pipeline(service(), b -> b.addInterceptor(new ServerInterceptor() {
            @Override
            public void readBeforeAuthentication(OperationRequestHook<?, ?, ?> hook) {
                hook.context().addResponseHeader("x-trace", "1");
            }

            @Override
            public <ResponseT> ResponseT modifyBeforeTransmit(ResponseHook<?, ?, ?, ResponseT> hook) {
                throw new IllegalStateException("hook failed");
            }
        }));
        var response = InProcessExchange.call(pipeline, scalars("x"));
        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.headers().allValues("x-trace")).containsExactly("1");
    }

    @Test
    void aBadHeaderIsRefusedWhereItIsGivenAndALateOneToo() {
        var failures = new ArrayList<Throwable>();
        var contexts = new ArrayList<RequestContext>();
        var pipeline = pipeline(service((input, context) -> {
            for (var bad : List.of(List.of("x y", "v"), List.of("x", "a\r\nset-cookie: b"), List.of("", "v"))) {
                try {
                    context.addResponseHeader(bad.get(0), bad.get(1));
                } catch (Throwable t) {
                    failures.add(t);
                }
            }
            contexts.add(context);
            return SimpleScalarPropertiesOutput.builder().stringValue("ok").build();
        }, (input, context) -> null), b -> b);
        var response = InProcessExchange.call(pipeline, scalars("x"));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(failures).hasSize(3).allMatch(IllegalArgumentException.class::isInstance);
        assertThat(response.headers().firstValue("set-cookie")).isNull();
        assertThatThrownBy(() -> contexts.get(0).addResponseHeader("x", "v"))
                .isInstanceOf(IllegalStateException.class);
    }

    // ---- required members

    /** An operation whose input builder fails to build, as a generated one does when a required member is missing. */
    @SuppressWarnings("unchecked")
    private static ApiOperation<SimpleScalarPropertiesInput, SimpleScalarPropertiesOutput> withARequiredMember() {
        var real = SimpleScalarProperties.instance();
        return (ApiOperation<SimpleScalarPropertiesInput, SimpleScalarPropertiesOutput>) Proxy.newProxyInstance(
                ApiOperation.class.getClassLoader(),
                new Class<?>[] {ApiOperation.class},
                (proxy, method, args) -> {
                    if (!method.getName().equals("inputBuilder")) {
                        return method.invoke(real, args);
                    }
                    var builder = SimpleScalarPropertiesInput.builder();
                    var corrected = new AtomicBoolean();
                    return Proxy.newProxyInstance(ShapeBuilder.class.getClassLoader(),
                            new Class<?>[] {ShapeBuilder.class},
                            (self, call, values) -> switch (call.getName()) {
                                case "errorCorrection" -> {
                                    corrected.set(true);
                                    yield self;
                                }
                                case "deserialize" -> {
                                    builder.deserialize((ShapeDeserializer) values[0]);
                                    yield self;
                                }
                                case "build" -> {
                                    var input = builder.build();
                                    if (input.getStringValue() == null && !corrected.get()) {
                                        throw new SerializationException("Missing required members: [stringValue]");
                                    }
                                    yield input;
                                }
                                default -> call.invoke(builder, values);
                            });
                });
    }

    @Test
    void aMissingRequiredMemberIsTheCallersErrorAndIsNotMadeUp() {
        var handled = new AtomicInteger();
        var generated = service();
        var service = Service.builder(generated.schema(), generated.typeRegistry(), generated.schemaIndex())
                .protocols(Rpcv2CborTrait.ID)
                .operation(withARequiredMember(), (input, context) -> {
                    handled.incrementAndGet();
                    return SimpleScalarPropertiesOutput.builder().stringValue(input.getStringValue()).build();
                })
                .build();
        var pipeline = pipeline(service, b -> b);
        assertThat(stringValue(InProcessExchange.call(pipeline, scalars("x")))).isEqualTo("x");
        var response = InProcessExchange.call(pipeline, scalars(null));
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(text(response)).contains("Missing required members: [stringValue]");
        assertThat(handled).hasValue(1);
    }
}
