/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.authenticatedService;
import static software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.bearer;
import static software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.greeting;
import static software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.pipeline;
import static software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.request;
import static software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.scalars;
import static software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.service;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import smithy.protocoltests.rpcv2Cbor.model.GreetingWithErrorsOutput;
import smithy.protocoltests.rpcv2Cbor.model.InvalidGreeting;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesOutput;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.metrics.Metric;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.server.ConnectionInfo;
import software.amazon.smithy.java.server.RequestContext;
import software.amazon.smithy.java.server.ServerMetrics;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.ServerCall;
import software.amazon.smithy.java.server.interceptors.CompletionHook;
import software.amazon.smithy.java.server.interceptors.InputHook;
import software.amazon.smithy.java.server.interceptors.NextCall;
import software.amazon.smithy.java.server.interceptors.OperationRequestHook;
import software.amazon.smithy.java.server.interceptors.RequestHook;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.ObservedExchange;
import software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.Recorder;

/**
 * The metrics record of a request: that there is exactly one on every path through the pipeline, what the server
 * writes into it, that the application writes into the same one, and that recording never disturbs the request.
 */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ServerMetricsTest {

    private static final List<String> PHASES = List.of(
            ServerMetrics.ROUTING_TIME,
            ServerMetrics.AUTHENTICATION_TIME,
            ServerMetrics.DESERIALIZATION_TIME,
            ServerMetrics.HANDLER_TIME,
            ServerMetrics.SERIALIZATION_TIME,
            ServerMetrics.TRANSMIT_TIME);

    private final List<MetricsRecord> records = new CopyOnWriteArrayList<>();

    /** A service whose scalars operation fails on "boom" and whose greeting operation throws a modeled error. */
    private static Service failing() {
        return service((input, context) -> {
            if ("boom".equals(input.getStringValue())) {
                throw new IllegalStateException("boom");
            }
            return SimpleScalarPropertiesOutput.builder().stringValue(input.getStringValue()).build();
        }, (input, context) -> {
            throw InvalidGreeting.builder().message("bad").build();
        });
    }

    private MetricsRecord only() {
        assertThat(records).hasSize(1);
        var record = records.get(0);
        assertThat(record.isOpen()).isFalse();
        assertThat(record.parent()).isNull();
        assertThat(record.property(ServerMetrics.ABANDONED)).isNull();
        return record;
    }

    private static List<String> phases(MetricsRecord record) {
        var present = new ArrayList<String>();
        for (var phase : PHASES) {
            if (record.time(phase) != null) {
                present.add(phase);
            }
        }
        return present;
    }

    /** What every finished request has, whatever happened to it. */
    private static void assertComplete(MetricsRecord record) {
        assertThat(record.property(ServerMetrics.REQUEST_ID)).hasSize(32);
        assertThat(record.property(ServerMetrics.OUTCOME)).isNotNull();
        assertThat(record.property(ServerMetrics.HTTP_METHOD)).isNotNull();
        assertThat(record.property(ServerMetrics.PATH)).startsWith("/");
        for (var count : List.of(
                ServerMetrics.FAULT,
                ServerMetrics.ERROR,
                ServerMetrics.FAILURE,
                ServerMetrics.TRANSMIT_FAILURE)) {
            var entry = record.find(Metric.Count.class, count);
            assertThat(entry).as(count).isNotNull();
            assertThat(entry.samples()).as(count).isEqualTo(1);
            assertThat(entry.sum()).as(count).isIn(0.0, 1.0);
        }
        // The phases that ran account for the whole request.
        long sum = 0;
        for (var phase : phases(record)) {
            assertThat(record.find(Metric.Time.class, phase).samples()).as(phase).isEqualTo(1);
            sum += record.time(phase).toNanos();
        }
        assertThat(record.time(ServerMetrics.TIME)).isEqualTo(Duration.ofNanos(sum)).isPositive();
        assertThat(record.duration()).isGreaterThanOrEqualTo(record.time(ServerMetrics.TIME));
    }

    private static void assertOutcome(MetricsRecord record, String outcome, String status) {
        assertThat(record.property(ServerMetrics.OUTCOME)).isEqualTo(outcome);
        assertThat(record.property(ServerMetrics.STATUS_CODE)).isEqualTo(status);
        boolean failure = outcome.equals(ServerMetrics.OUTCOME_FRAMEWORK_FAILURE);
        boolean fault = failure || outcome.equals(ServerMetrics.OUTCOME_SERVER_FAULT);
        assertThat(record.count(ServerMetrics.FAULT)).isEqualTo(fault ? 1 : 0);
        assertThat(record.count(ServerMetrics.FAILURE)).isEqualTo(failure ? 1 : 0);
        assertThat(record.count(ServerMetrics.ERROR))
                .isEqualTo(outcome.equals(ServerMetrics.OUTCOME_CLIENT_ERROR) ? 1 : 0);
    }

    // ---- one record on every path

    @Test
    void aSuccessfulRequestIsOneRecordWithWhatTheServerKnows() {
        var pipeline = pipeline(failing(), b -> b.addMetricsSink(records::add));
        var request = scalars("ok");
        long bodyLength = request.body().contentLength();
        var response = InProcessExchange.call(pipeline, request);
        assertThat(response.statusCode()).isEqualTo(200);

        var record = only();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_SUCCESS, "200");
        assertThat(record.property(ServerMetrics.SERVICE)).isEqualTo("smithy.protocoltests.rpcv2Cbor#RpcV2Protocol");
        assertThat(record.property(ServerMetrics.OPERATION)).isEqualTo("SimpleScalarProperties");
        assertThat(record.property(ServerMetrics.PROTOCOL)).isEqualTo("smithy.protocols#rpcv2Cbor");
        assertThat(record.property(ServerMetrics.HTTP_METHOD)).isEqualTo("POST");
        assertThat(record.property(ServerMetrics.PATH))
                .isEqualTo("/service/RpcV2Protocol/operation/SimpleScalarProperties");
        assertThat(record.property(ServerMetrics.ERROR_TYPE)).isNull();
        // The in-process transport has no peer.
        assertThat(record.property(ServerMetrics.REMOTE_ADDRESS)).isNull();
        assertThat(record.count(ServerMetrics.TRANSMIT_FAILURE)).isZero();
        assertThat(record.find(Metric.Count.class, ServerMetrics.REQUEST_BODY_BYTES))
                .isEqualTo(new Metric.Count(ServerMetrics.REQUEST_BODY_BYTES, bodyLength, 1, MetricUnit.BYTES));
        assertThat(record.find(Metric.Count.class, ServerMetrics.RESPONSE_BODY_BYTES))
                .isEqualTo(new Metric.Count(
                        ServerMetrics.RESPONSE_BODY_BYTES,
                        response.body().contentLength(),
                        1,
                        MetricUnit.BYTES));
        assertThat(phases(record)).isEqualTo(PHASES);
    }

    @Test
    void aModeledErrorIsAClientError() {
        var pipeline = pipeline(failing(), b -> b.addMetricsSink(records::add));
        assertThat(InProcessExchange.call(pipeline, greeting()).statusCode()).isEqualTo(400);

        var record = only();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_CLIENT_ERROR, "400");
        assertThat(record.property(ServerMetrics.OPERATION)).isEqualTo("GreetingWithErrors");
        assertThat(record.property(ServerMetrics.ERROR_TYPE))
                .isEqualTo("smithy.protocoltests.rpcv2Cbor#InvalidGreeting");
        assertThat(phases(record)).isEqualTo(PHASES);
    }

    @Test
    void anUnmodeledExceptionIsAFrameworkFailure() {
        var pipeline = pipeline(failing(), b -> b.addMetricsSink(records::add));
        assertThat(InProcessExchange.call(pipeline, scalars("boom")).statusCode()).isEqualTo(500);

        var record = only();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_FRAMEWORK_FAILURE, "500");
        assertThat(record.property(ServerMetrics.ERROR_TYPE)).isEqualTo("java.lang.IllegalStateException");
        assertThat(record.count(ServerMetrics.TRANSMIT_FAILURE)).isZero();
        assertThat(phases(record)).isEqualTo(PHASES);
    }

    @Test
    void anOperationTheProtocolDoesNotKnowHasAProtocolAndNoOperation() {
        var pipeline = pipeline(failing(), b -> b.addMetricsSink(records::add));
        assertThat(InProcessExchange.call(pipeline, request("Nope", ByteBuffer.allocate(0))).statusCode())
                .isEqualTo(404);

        var record = only();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_CLIENT_ERROR, "404");
        assertThat(record.property(ServerMetrics.PROTOCOL)).isEqualTo("smithy.protocols#rpcv2Cbor");
        assertThat(record.property(ServerMetrics.OPERATION)).isNull();
        assertThat(record.property(ServerMetrics.SERVICE)).isNull();
        // Routing failed: its time is its own, and what follows is rendering and sending the error.
        assertThat(phases(record)).containsExactly(
                ServerMetrics.ROUTING_TIME,
                ServerMetrics.SERIALIZATION_TIME,
                ServerMetrics.TRANSMIT_TIME);
    }

    @Test
    void aRequestNoProtocolClaimsHasNeither() {
        var pipeline = pipeline(failing(), b -> b.addMetricsSink(records::add));
        var request = HttpRequest.create()
                .setMethod("GET")
                .setUri(SmithyUri.of("http://localhost/nothing/here?secret=1"))
                .setHeaders(HttpHeaders.of(Map.of()));
        assertThat(InProcessExchange.call(pipeline, request).statusCode()).isEqualTo(404);

        var record = only();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_CLIENT_ERROR, "404");
        assertThat(record.property(ServerMetrics.PROTOCOL)).isNull();
        assertThat(record.property(ServerMetrics.OPERATION)).isNull();
        assertThat(record.property(ServerMetrics.HTTP_METHOD)).isEqualTo("GET");
        // The query string is not recorded.
        assertThat(record.property(ServerMetrics.PATH)).isEqualTo("/nothing/here");
        assertThat(record.property(ServerMetrics.ERROR_TYPE)).endsWith("ServerHttpException");
        assertThat(phases(record)).containsExactly(
                ServerMetrics.ROUTING_TIME,
                ServerMetrics.SERIALIZATION_TIME,
                ServerMetrics.TRANSMIT_TIME);
    }

    @Test
    void aRequestRefusedByTheConcurrencyLimitNeverHasHandlerTime() throws Exception {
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
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.maxConcurrentRequests(1).addMetricsSink(records::add));
        var first = Thread.ofVirtual().start(() -> InProcessExchange.call(pipeline, scalars("x")));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(InProcessExchange.call(pipeline, greeting()).statusCode()).isEqualTo(429);
        var refused = only();
        assertComplete(refused);
        assertThat(refused.property(ServerMetrics.STATUS_CODE)).isEqualTo("429");
        assertThat(refused.property(ServerMetrics.OPERATION)).isEqualTo("GreetingWithErrors");
        assertThat(refused.property(ServerMetrics.ERROR_TYPE)).endsWith("ThrottlingException");
        // Refused where authentication would begin: nothing was parsed and no handler ran.
        assertThat(phases(refused)).containsExactly(
                ServerMetrics.ROUTING_TIME,
                ServerMetrics.AUTHENTICATION_TIME,
                ServerMetrics.SERIALIZATION_TIME,
                ServerMetrics.TRANSMIT_TIME);

        release.countDown();
        first.join();
        assertThat(records).hasSize(2);
        assertComplete(records.get(1));
        assertThat(phases(records.get(1))).isEqualTo(PHASES);
        // The permit was released: metrics did not get in the way.
        assertThat(InProcessExchange.call(pipeline, greeting()).statusCode()).isEqualTo(200);
    }

    @Test
    void aRequestThatFailsAuthenticationEndsInTheAuthenticationPhase() {
        var pipeline = pipeline(authenticatedService(new ArrayList<>()),
                b -> b.addAuthenticator(bearer()).addMetricsSink(records::add));
        assertThat(InProcessExchange.call(pipeline, scalars("x")).statusCode()).isEqualTo(401);

        var record = only();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_CLIENT_ERROR, "401");
        assertThat(record.property(ServerMetrics.ERROR_TYPE)).endsWith("NotAuthorizedException");
        assertThat(phases(record)).containsExactly(
                ServerMetrics.ROUTING_TIME,
                ServerMetrics.AUTHENTICATION_TIME,
                ServerMetrics.SERIALIZATION_TIME,
                ServerMetrics.TRANSMIT_TIME);
    }

    @Test
    void aRequestThatCannotBeParsedEndsInTheDeserializationPhase() {
        var pipeline = pipeline(failing(), b -> b.addMetricsSink(records::add));
        var response = InProcessExchange.call(
                pipeline,
                request("SimpleScalarProperties", ByteBuffer.wrap(new byte[] {(byte) 0x9f, 0x01, 0x02})));
        assertThat(response.statusCode()).isEqualTo(400);

        var record = only();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_CLIENT_ERROR, "400");
        assertThat(phases(record)).containsExactly(
                ServerMetrics.ROUTING_TIME,
                ServerMetrics.AUTHENTICATION_TIME,
                ServerMetrics.DESERIALIZATION_TIME,
                ServerMetrics.SERIALIZATION_TIME,
                ServerMetrics.TRANSMIT_TIME);
    }

    @Test
    void anInterceptorThatAnswersInsteadOfTheHandlerIsHandlerTime() {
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
                return (O) SimpleScalarPropertiesOutput.builder().stringValue("intercepted").build();
            }
        };
        var pipeline = pipeline(failing(), b -> b.interceptors(shortCircuit).addMetricsSink(records::add));
        assertThat(InProcessExchange.call(pipeline, scalars("boom")).statusCode()).isEqualTo(200);

        var record = only();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_SUCCESS, "200");
        assertThat(phases(record)).isEqualTo(PHASES);
    }

    @Test
    void aResponseHookThatFailsIsStillOneRecord() {
        var failingHook = new ServerInterceptor() {
            @Override
            public void readBeforeTransmit(ResponseHook<?, ?, ?, ?> hook) {
                throw new IllegalStateException("hook");
            }
        };
        var recorder = new Recorder();
        var pipeline =
                pipeline(failing(), b -> b.interceptors(failingHook, recorder).addMetricsSink(records::add));
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(500);

        var record = only();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_FRAMEWORK_FAILURE, "500");
        assertThat(record.property(ServerMetrics.ERROR_TYPE)).isEqualTo("java.lang.IllegalStateException");
        // What the completion hook is told and what the record says agree.
        assertThat(recorder.completion.responseComplete()).isFalse();
        assertThat(record.count(ServerMetrics.TRANSMIT_FAILURE)).isEqualTo(1);
    }

    @Test
    void aClientErrorWhoseResponseWasNotWrittenIsStillAClientError() {
        var pipeline = pipeline(failing(), b -> b.addMetricsSink(records::add));
        var exchange = new ObservedExchange(greeting(), false);
        pipeline.handle(exchange);

        var record = only();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_CLIENT_ERROR, "400");
        assertThat(record.count(ServerMetrics.TRANSMIT_FAILURE)).isEqualTo(1);
        assertThat(exchange.events).containsExactly("respond", "terminate:true");
    }

    // ---- the application writes to the same record

    @Test
    void theHandlerAndTheInterceptorsWriteToTheRequestsRecord() {
        var seen = new CopyOnWriteArrayList<MetricsRecord>();
        var interceptor = new ServerInterceptor() {
            @Override
            public void readBeforeExecution(RequestHook<?> hook) {
                seen.add(hook.context().metrics());
                hook.context().metrics().addProperty("Stage", "before");
            }

            @Override
            public void readAfterAuthentication(OperationRequestHook<?, ?, ?> hook) {
                seen.add(hook.context().metrics());
                hook.context().metrics().addProperty("Tenant", "acme");
                // The request is routed by now, and says so.
                hook.context()
                        .metrics()
                        .addProperty("SeenOperation",
                                hook.context().metrics().property(ServerMetrics.OPERATION));
            }

            @Override
            public void readAfterExecution(CompletionHook hook) {
                seen.add(hook.context().metrics());
                // Still open here, and the context is the snapshot, not the live call.
                assertThat(hook.context()).isNotInstanceOf(ServerCall.class);
                assertThat(hook.context().metrics().isOpen()).isTrue();
                hook.context().metrics().addCount("Completed", 1);
                hook.context().metrics().addProperty(ServerMetrics.OUTCOME, "mine");
            }
        };
        var pipeline = pipeline(service((input, context) -> {
            var metrics = context.metrics();
            seen.add(metrics);
            assertThat(metrics.isEnabled()).isTrue();
            metrics.addCount("ItemsOrdered", 3);
            metrics.addCount("ItemsOrdered", 2);
            metrics.addLevel("QueueDepth", 7);
            try (var timer = metrics.startTimer("InventoryTime")) {
                metrics.addProperty("Tier", "gold");
            }
            // The record is on loan: closing it changes nothing.
            try (var lent = context.metrics()) {
                lent.addProperty(ServerMetrics.STATUS_CODE, "999");
            }
            assertThat(metrics.isOpen()).isTrue();
            assertThat(records).isEmpty();
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.interceptors(interceptor).addMetricsSink(records::add));
        assertThat(InProcessExchange.call(pipeline, scalars("x")).statusCode()).isEqualTo(200);

        var record = only();
        assertThat(seen).hasSize(4).containsOnly(record);
        assertComplete(record);
        assertThat(record.property("Stage")).isEqualTo("before");
        assertThat(record.property("Tenant")).isEqualTo("acme");
        assertThat(record.property("SeenOperation")).isEqualTo("SimpleScalarProperties");
        assertThat(record.property("Tier")).isEqualTo("gold");
        assertThat(record.find(Metric.Count.class, "ItemsOrdered"))
                .isEqualTo(new Metric.Count("ItemsOrdered", 5, 2, MetricUnit.ONE));
        assertThat(record.find(Metric.Level.class, "QueueDepth").sum()).isEqualTo(7);
        assertThat(record.time("InventoryTime")).isNotNull();
        assertThat(record.count("Completed")).isEqualTo(1);
        // The server has the last word on the names it reserves.
        assertOutcome(record, ServerMetrics.OUTCOME_SUCCESS, "200");
    }

    @Test
    void withoutASinkTheRecordIsTheDisabledOneEverywhere() {
        var seen = new ArrayList<MetricsRecord>();
        var interceptor = new ServerInterceptor() {
            @Override
            public void readBeforeExecution(RequestHook<?> hook) {
                seen.add(hook.context().metrics());
            }

            @Override
            public void readAfterExecution(CompletionHook hook) {
                seen.add(hook.context().metrics());
            }
        };
        var pipeline = pipeline(service((input, context) -> {
            seen.add(context.metrics());
            context.metrics().addCount("Ignored", 1);
            try (var child = context.metrics().newChild()) {
                seen.add(child);
            }
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()), b -> b.interceptors(interceptor));
        var exchange = new ObservedExchange(scalars("x"), true);
        pipeline.handle(exchange);

        assertThat(seen).hasSize(4).containsOnly(MetricsRecord.disabled());
        assertThat(exchange.events).containsExactly("respond", "terminate:true");
    }

    // ---- children

    @Test
    void childrenAreDeliveredOnTheirOwnAndFindTheRequestsIdWheneverTheyClose() {
        // What each record's request looked like at the moment the record was delivered.
        var idAtDelivery = new ConcurrentHashMap<MetricsRecord, String>();
        var operationAtDelivery = new ConcurrentHashMap<MetricsRecord, String>();
        MetricsSink sink = record -> {
            records.add(record);
            idAtDelivery.put(record, record.root().property(ServerMetrics.REQUEST_ID));
            var operation = record.root().property(ServerMetrics.OPERATION);
            operationAtDelivery.put(record, operation == null ? "" : operation);
        };
        var late = new AtomicReference<MetricsRecord>();
        var interceptor = new ServerInterceptor() {
            @Override
            public void readBeforeExecution(RequestHook<?> hook) {
                try (var child = hook.context().metrics().newChild()) {
                    child.addProperty("Name", "before-routing");
                }
            }
        };
        var pipeline = pipeline(service((input, context) -> {
            try (var child = context.metrics().newChild()) {
                child.addProperty("Name", "in-handler");
                try (var grandchild = child.newChild()) {
                    grandchild.addProperty("Name", "grandchild");
                }
            }
            late.set(context.metrics().newChild());
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.interceptors(interceptor).addMetricsSink(sink));
        InProcessExchange.call(pipeline, scalars("x"));

        assertThat(records).hasSize(4);
        var root = records.get(3);
        assertThat(root.parent()).isNull();
        assertComplete(root);
        assertThat(records).extracting(record -> record.property("Name"))
                .containsExactly("before-routing", "grandchild", "in-handler", null);
        // A child does not copy its request's entries.
        assertThat(records.get(0).property(ServerMetrics.REQUEST_ID)).isNull();

        late.get().addProperty("Name", "after-the-request");
        late.get().close();
        assertThat(records).hasSize(5);
        assertThat(records.get(4).property("Name")).isEqualTo("after-the-request");

        String id = root.property(ServerMetrics.REQUEST_ID);
        for (var record : records) {
            assertThat(record.root()).isSameAs(root);
            assertThat(idAtDelivery.get(record)).isEqualTo(id);
        }
        // Routed by the time the handler runs, not before.
        assertThat(operationAtDelivery.get(records.get(0))).isEmpty();
        assertThat(operationAtDelivery.get(records.get(1))).isEqualTo("SimpleScalarProperties");
        assertThat(operationAtDelivery.get(records.get(2))).isEqualTo("SimpleScalarProperties");
    }

    @Test
    void theRequestIdCannotChangeOnceItHasBeenRead() {
        var attempts = new ArrayList<Throwable>();
        var early = new ServerInterceptor() {
            @Override
            public void readBeforeExecution(RequestHook<?> hook) {
                try {
                    ((ServerCall) hook.context()).requestId("from-a-header");
                } catch (IllegalStateException e) {
                    attempts.add(e);
                }
            }
        };
        var ids = new ArrayList<String>();
        var service = service((input, context) -> {
            ids.add(context.requestId());
            try {
                ((ServerCall) context).requestId("too-late");
            } catch (IllegalStateException e) {
                attempts.add(e);
            }
            ids.add(context.requestId());
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build());

        // Without metrics nobody has read the id before the first hook, so it can be set there, and only there.
        InProcessExchange.call(pipeline(service, b -> b.interceptors(early)), scalars("x"));
        assertThat(ids).containsExactly("from-a-header", "from-a-header");
        assertThat(attempts).hasSize(1);

        // With metrics the server reads it when the request starts.
        ids.clear();
        attempts.clear();
        InProcessExchange.call(pipeline(service, b -> b.interceptors(early).addMetricsSink(records::add)),
                scalars("x"));
        assertThat(attempts).hasSize(2);
        assertThat(ids).containsExactly(only().property(ServerMetrics.REQUEST_ID),
                only().property(ServerMetrics.REQUEST_ID));
    }

    // ---- recording never disturbs the request

    @Test
    void aSinkThatThrowsDisturbsNeitherTheRequestNorTheOtherSinks() {
        var recorder = new Recorder();
        var pipeline = pipeline(service((input, context) -> {
            // A child goes through the same sinks: closing it must not throw into the handler.
            context.metrics().newChild().close();
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.interceptors(recorder).addMetricsSink(record -> {
                    throw new IllegalStateException("sink");
                }).addMetricsSink(records::add));
        var exchange = new ObservedExchange(scalars("x"), true);
        pipeline.handle(exchange);

        assertThat(exchange.events).containsExactly("respond", "terminate:true");
        assertThat(recorder.calls).last().isEqualTo("readAfterExecution");
        assertThat(recorder.completion.error()).isNull();
        assertThat(records).hasSize(2);
        assertComplete(records.get(1));
        assertOutcome(records.get(1), ServerMetrics.OUTCOME_SUCCESS, "200");
    }

    @Test
    void anApplicationEntryUnderAReservedNameCostsOnlyThatEntry() {
        var plain = new Recorder();
        InProcessExchange.call(pipeline(failing(), b -> b.interceptors(plain)), scalars("ok"));

        var recorder = new Recorder();
        var pipeline = pipeline(service((input, context) -> {
            context.metrics().addCount(ServerMetrics.FAULT, 5, MetricUnit.BYTES);
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.interceptors(recorder).addMetricsSink(records::add));
        var exchange = new ObservedExchange(scalars("ok"), true);
        pipeline.handle(exchange);

        // The request, its hooks and its termination are what they are without metrics.
        assertThat(exchange.delegateResponse().statusCode()).isEqualTo(200);
        assertThat(recorder.calls).isEqualTo(plain.calls);
        assertThat(exchange.events).containsExactly("respond", "terminate:true");

        var record = only();
        // The application's entry stands; the server's Fault is lost, and nothing after it is.
        assertThat(record.find(Metric.Count.class, ServerMetrics.FAULT))
                .isEqualTo(new Metric.Count(ServerMetrics.FAULT, 5, 1, MetricUnit.BYTES));
        assertThat(record.find(Metric.Count.class, ServerMetrics.ERROR)).isNotNull();
        assertThat(record.find(Metric.Count.class, ServerMetrics.FAILURE)).isNotNull();
        assertThat(record.find(Metric.Count.class, ServerMetrics.TRANSMIT_FAILURE)).isNotNull();
        assertThat(record.find(Metric.Count.class, ServerMetrics.RESPONSE_BODY_BYTES)).isNotNull();
        assertThat(record.time(ServerMetrics.TIME)).isPositive();
        assertThat(phases(record)).isEqualTo(PHASES);
        assertThat(record.property(ServerMetrics.OUTCOME)).isEqualTo(ServerMetrics.OUTCOME_SUCCESS);
    }

    @Test
    void anExchangeThatCannotBeReadForMetricsIsStillTerminatedAndRecorded() {
        var pipeline = pipeline(failing(), b -> b.addMetricsSink(records::add));
        var exchange = new ObservedExchange(scalars("ok"), true) {
            @Override
            public ConnectionInfo connection() {
                throw new IllegalStateException("no connection");
            }

            @Override
            public long contentLength() {
                if (events.contains("respond")) {
                    throw new IllegalStateException("too late");
                }
                return super.contentLength();
            }
        };
        pipeline.handle(exchange);

        assertThat(exchange.delegateResponse().statusCode()).isEqualTo(200);
        assertThat(exchange.events).containsExactly("respond", "terminate:true");
        var record = only();
        assertOutcome(record, ServerMetrics.OUTCOME_SUCCESS, "200");
        assertThat(record.property(ServerMetrics.REMOTE_ADDRESS)).isNull();
        assertThat(record.find(Metric.Count.class, ServerMetrics.REQUEST_BODY_BYTES)).isNull();
        assertThat(record.time(ServerMetrics.TIME)).isPositive();
    }

    @Test
    void aRequestThePipelineLosesTrackOfIsRecordedAsAbandoned() {
        var pipeline = pipeline(failing(), b -> b.addMetricsSink(records::add));
        var exchange = new ObservedExchange(scalars("ok"), true) {
            @Override
            public String method() {
                throw new IllegalStateException("broken exchange");
            }
        };
        assertThatThrownBy(() -> pipeline.handle(exchange)).hasMessage("broken exchange");

        assertThat(records).hasSize(1);
        assertThat(records.get(0).isOpen()).isFalse();
        assertThat(records.get(0).property(ServerMetrics.ABANDONED)).isEqualTo("true");
        // It does not claim to know how the exchange ended.
        assertThat(records.get(0).property(ServerMetrics.OUTCOME)).isNull();
    }

    // ---- streamed responses

    /** A stream the test feeds chunk by chunk; an empty chunk ends it. */
    private static final class FedStream extends InputStream {
        private final LinkedBlockingQueue<byte[]> chunks = new LinkedBlockingQueue<>();
        private boolean ended;

        void feed(byte[] chunk) {
            chunks.add(chunk);
        }

        @Override
        public int read() {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] target, int offset, int length) {
            if (ended) {
                return -1;
            }
            byte[] chunk;
            try {
                chunk = chunks.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return -1;
            }
            if (chunk.length == 0) {
                ended = true;
                return -1;
            }
            System.arraycopy(chunk, 0, target, offset, chunk.length);
            return chunk.length;
        }
    }

    @Test
    void theRecordOfAStreamedResponseClosesWhenTheStreamEnds() throws Exception {
        var body = new FedStream();
        var context = new AtomicReference<RequestContext>();
        var respondEntered = new CountDownLatch(1);
        var streamed = new ServerInterceptor() {
            @Override
            @SuppressWarnings("unchecked")
            public <ResponseT> ResponseT modifyBeforeTransmit(ResponseHook<?, ?, ?, ResponseT> hook) {
                var response = (HttpResponse) hook.response();
                return (ResponseT) response.toModifiableCopy()
                        .setBody(DataStream.ofInputStream(body, "application/octet-stream", -1));
            }

            @Override
            public void readAfterExecution(CompletionHook hook) {
                hook.context().metrics().addProperty("Completion", "seen");
            }
        };
        // Like the network engines: respond returns only when the whole body has been read.
        var exchange = new ObservedExchange(scalars("x"), true) {
            final List<byte[]> written = new CopyOnWriteArrayList<>();

            @Override
            public void respond(int status, HttpHeaders headers, DataStream stream) {
                events.add("respond");
                respondEntered.countDown();
                try (var in = stream.asInputStream()) {
                    byte[] buffer = new byte[64];
                    for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                        written.add(Arrays.copyOf(buffer, n));
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                events.add("stream-ended");
            }

            @Override
            public boolean isCommitted() {
                return events.contains("respond");
            }
        };
        MetricsSink ordered = record -> {
            if (record.parent() == null) {
                exchange.events.add("delivered");
            }
        };
        var pipeline = pipeline(service((input, ctx) -> {
            context.set(ctx);
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, ctx) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.interceptors(streamed).addMetricsSink(records::add).addMetricsSink(ordered));
        var request = Thread.ofVirtual().start(() -> pipeline.handle(exchange));
        assertThat(respondEntered.await(5, TimeUnit.SECONDS)).isTrue();

        // The handler returned long ago; the response is still being written, and so the record is open.
        var metrics = context.get().metrics();
        for (int event = 0; event < 3; event++) {
            assertThat(metrics.isOpen()).isTrue();
            assertThat(records).isEmpty();
            metrics.addCount("Events", 1);
            body.feed(new byte[] {(byte) event});
        }
        try (var work = metrics.newChild()) {
            work.addProperty("Name", "work-during-the-stream");
        }
        assertThat(records).hasSize(1);
        body.feed(new byte[0]);
        request.join();

        assertThat(exchange.written).hasSize(3);
        assertThat(exchange.events).containsExactly("respond", "stream-ended", "terminate:true", "delivered");
        assertThat(records).hasSize(2);
        var record = records.get(1);
        assertThat(record.isOpen()).isFalse();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_SUCCESS, "200");
        assertThat(record.find(Metric.Count.class, "Events"))
                .isEqualTo(new Metric.Count("Events", 3, 3, MetricUnit.ONE));
        assertThat(record.property("Completion")).isEqualTo("seen");
        // A streamed body has no size to report.
        assertThat(record.find(Metric.Count.class, ServerMetrics.RESPONSE_BODY_BYTES)).isNull();
        // The stream's life is transmit time, not handler time.
        assertThat(record.time(ServerMetrics.TRANSMIT_TIME)).isGreaterThan(record.time(ServerMetrics.HANDLER_TIME));

        // A thread that outlived the response: its write is dropped, and nothing fails.
        metrics.addCount("Events", 1);
        assertThat(record.count("Events")).isEqualTo(3);
    }

    // ---- what a sink can make of a record

    @Test
    void anAccessLogLineCanBeWrittenFromAClosedRecord() {
        var lines = new ArrayList<String>();
        MetricsSink accessLog = record -> {
            if (record.parent() != null) {
                return;
            }
            lines.add(String.join(" ",
                    String.valueOf(record.property(ServerMetrics.REMOTE_ADDRESS)),
                    record.property(ServerMetrics.HTTP_METHOD),
                    record.property(ServerMetrics.PATH),
                    String.valueOf(record.property(ServerMetrics.OPERATION)),
                    String.valueOf(record.property(ServerMetrics.STATUS_CODE)),
                    record.property(ServerMetrics.OUTCOME),
                    (long) record.count(ServerMetrics.RESPONSE_BODY_BYTES) + "B",
                    record.time(ServerMetrics.TIME).toNanos() / 1000 + "us",
                    record.property(ServerMetrics.REQUEST_ID)));
        };
        var pipeline = pipeline(failing(), b -> b.addMetricsSink(accessLog));
        InProcessExchange.call(pipeline, scalars("ok"));
        InProcessExchange.call(pipeline, greeting());
        InProcessExchange.call(pipeline, request("Nope", ByteBuffer.allocate(0)));

        assertThat(lines).hasSize(3);
        assertThat(lines.get(0)).matches(
                "null POST /service/RpcV2Protocol/operation/SimpleScalarProperties SimpleScalarProperties 200 "
                        + "Success \\d+B \\d+us [0-9a-f]{32}");
        assertThat(lines.get(1)).matches(
                "null POST /service/RpcV2Protocol/operation/GreetingWithErrors GreetingWithErrors 400 "
                        + "ClientError \\d+B \\d+us [0-9a-f]{32}");
        assertThat(lines.get(2)).matches(
                "null POST /service/RpcV2Protocol/operation/Nope null 404 ClientError \\d+B \\d+us [0-9a-f]{32}");
    }
}
