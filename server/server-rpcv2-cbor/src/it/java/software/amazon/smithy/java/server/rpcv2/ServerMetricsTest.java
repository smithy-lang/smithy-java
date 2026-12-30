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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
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
import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.metrics.Metric;
import software.amazon.smithy.java.metrics.MetricKind;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsGroup;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.metrics.MetricsVisitor;
import software.amazon.smithy.java.metrics.PropertyKey;
import software.amazon.smithy.java.metrics.TimeKey;
import software.amazon.smithy.java.server.ConnectionInfo;
import software.amazon.smithy.java.server.RequestContext;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerBuilder;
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

    private static final List<TimeKey> PHASES = List.of(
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

    private static List<TimeKey> phases(MetricsRecord record) {
        var present = new ArrayList<TimeKey>();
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
            var entry = record.find(count);
            assertThat(entry).as(count.name()).isNotNull();
            assertThat(entry.samples()).as(count.name()).isEqualTo(1);
            assertThat(entry.sum()).as(count.name()).isIn(0.0, 1.0);
        }
        // The phases that ran account for the whole request.
        long sum = 0;
        for (var phase : phases(record)) {
            assertThat(record.find(phase).samples()).as(phase.name()).isEqualTo(1);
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
        assertThat(record.find(ServerMetrics.REQUEST_BODY_BYTES))
                .isEqualTo(new Metric.Count(ServerMetrics.REQUEST_BODY_BYTES.name(), bodyLength, 1, MetricUnit.BYTES));
        assertThat(record.find(ServerMetrics.RESPONSE_BODY_BYTES))
                .isEqualTo(new Metric.Count(
                        ServerMetrics.RESPONSE_BODY_BYTES.name(),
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
                                hook.context()
                                        .metrics()
                                        .property(ServerMetrics.OPERATION));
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
    void unitsOfWorkOfTheirOwnAreDeliveredOnTheirOwnAndFindTheRequestsIdWheneverTheyClose() {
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
                try (var child = hook.context().metrics().newUnitOfWork()) {
                    child.addProperty("Name", "before-routing");
                }
            }
        };
        var pipeline = pipeline(service((input, context) -> {
            try (var child = context.metrics().newUnitOfWork()) {
                child.addProperty("Name", "in-handler");
                try (var grandchild = child.newUnitOfWork()) {
                    grandchild.addProperty("Name", "grandchild");
                }
            }
            late.set(context.metrics().newUnitOfWork());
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
        // A unit of work of its own does not copy its request's entries.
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
    void whatAChildWritesIsInTheRequestsRecordWhichWaitsForTheChild() throws Exception {
        var group = MetricsGroup.of("Dependency", Map.of("Name", "Payments"));
        var late = new AtomicReference<MetricsRecord>();
        var atCompletion = new ArrayList<String>();
        var interceptor = new ServerInterceptor() {
            @Override
            public void readAfterExecution(CompletionHook hook) {
                // Before the server closes the record: what the children have written so far is in it.
                var record = hook.context().metrics();
                atCompletion.add("Calls=" + record.count("Calls") + " groups=" + record.groups() + " open="
                        + record.isOpen());
            }
        };
        var deliveredOn = new AtomicReference<Thread>();
        MetricsSink sink = record -> {
            records.add(record);
            deliveredOn.set(Thread.currentThread());
        };
        var pipeline = pipeline(service((input, context) -> {
            var metrics = context.metrics();
            metrics.addCount("Calls", 1);
            try (var child = metrics.newChild()) {
                child.addCount("Calls", 2);
                child.addProperty("Dependency", "Payments");
            }
            try (var grouped = metrics.newChild(group)) {
                grouped.addCount("Calls", 5);
            }
            late.set(metrics.newChild());
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.interceptors(interceptor).addMetricsSink(sink));
        InProcessExchange.call(pipeline, scalars("x"));

        // The request is over and a child is open: the record is not delivered yet.
        assertThat(atCompletion).containsExactly("Calls=3.0 groups=[" + group + "] open=true");
        assertThat(records).isEmpty();
        late.get().addCount("Calls", 4);
        var closer = new Thread(late.get()::close, "closes-the-child");
        closer.start();
        closer.join();

        // Delivered by the close of the last child, on its thread, whole.
        assertThat(deliveredOn.get()).isSameAs(closer);
        var record = only();
        assertComplete(record);
        assertThat(record.isComplete()).isTrue();
        assertThat(record.parent()).isNull();
        assertThat(record.find(Metric.Count.class, "Calls")).isEqualTo(new Metric.Count("Calls", 7, 3, MetricUnit.ONE));
        assertThat(record.property("Dependency")).isEqualTo("Payments");
        assertThat(record.groups()).containsExactly(group);
        assertThat(record.metrics(group)).containsExactly(new Metric.Count("Calls", 5, 1, MetricUnit.ONE));
        // The request's time was fixed when the exchange ended; the record's own lasts until it was delivered.
        assertThat(record.timeNanos(ServerMetrics.TIME)).isLessThan(record.duration().toNanos());
        late.get().addCount("Calls", 100);
        assertThat(record.count("Calls")).isEqualTo(7);
    }

    @Test
    void aChildThatIsNeverClosedDoesNotKeepTheRequestsRecordPastTheGracePeriod() throws Exception {
        var left = new AtomicReference<MetricsRecord>();
        var deliveredOn = new AtomicReference<Thread>();
        MetricsSink sink = record -> {
            deliveredOn.set(Thread.currentThread());
            records.add(record);
        };
        var pipeline = pipeline(service((input, context) -> {
            var child = context.metrics().newChild();
            child.addCount("Calls", 1);
            left.set(child);
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.metricsChildGrace(Duration.ofMillis(30)).addMetricsSink(sink));
        long before = System.nanoTime();
        InProcessExchange.call(pipeline, scalars("x"));
        assertThat(records).isEmpty();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (records.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }

        var record = only();
        assertThat(System.nanoTime() - before).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(30));
        assertThat(record.isComplete()).isFalse();
        assertThat(record.unclosedChildren()).isEqualTo(1);
        // Everything the server writes is there, and what the child had written.
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_SUCCESS, "200");
        assertThat(record.count("Calls")).isEqualTo(1);
        assertThat(deliveredOn.get().isVirtual()).isTrue();
        // The child is closed at last: nothing more is delivered.
        left.get().addCount("Calls", 1);
        left.get().close();
        assertThat(records).hasSize(1);
        assertThat(record.count("Calls")).isEqualTo(1);

        assertThatThrownBy(() -> Server.builder().metricsChildGrace(Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Server.builder().metricsChildGrace(null)).isInstanceOf(NullPointerException.class);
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

    @Test
    void theRequestIdIsTheSameWhoeverReadsItFirst() throws Exception {
        // Read by a child's sink on another thread through root(), before the handler asks for it; then by the
        // handler; then by the request's own sink. And the other way round.
        for (boolean childFirst : new boolean[] {true, false}) {
            records.clear();
            var fromChild = new AtomicReference<String>();
            var fromHandler = new AtomicReference<String>();
            MetricsSink sink = record -> {
                records.add(record);
                if (record.parent() != null) {
                    fromChild.set(record.root().property(ServerMetrics.REQUEST_ID));
                }
            };
            var pipeline = pipeline(service((input, context) -> {
                if (!childFirst) {
                    fromHandler.set(context.requestId());
                }
                var child = context.metrics().newUnitOfWork();
                var thread = new Thread(child::close);
                thread.start();
                try {
                    thread.join();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                if (childFirst) {
                    fromHandler.set(context.requestId());
                }
                return SimpleScalarPropertiesOutput.builder().build();
            }, (input, context) -> GreetingWithErrorsOutput.builder().build()), b -> b.addMetricsSink(sink));
            InProcessExchange.call(pipeline, scalars("x"));

            assertThat(records).hasSize(2);
            String id = records.get(1).property(ServerMetrics.REQUEST_ID);
            assertThat(id).hasSize(32).matches("[0-9a-f]+");
            assertThat(fromChild.get()).isEqualTo(id);
            assertThat(fromHandler.get()).isEqualTo(id);
            assertThat(records.get(1).property("RequestId")).isEqualTo(id);
            assertThat(records.get(1).find(ServerMetrics.REQUEST_ID)).isEqualTo(new Metric.Property("RequestId", id));
        }
    }

    /**
     * A server without a metrics sink makes none of the server's keys, so it starts and serves in a process where
     * the same names are used for something else. Run in a JVM of its own: in this one the keys already exist.
     */
    @Test
    void aServerWithoutASinkDoesNotClaimTheServersMetricNames() throws Exception {
        Path output = Files.createTempFile("no-sink-process", ".txt");
        var process = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                NoSinkProcess.class.getName())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            // Shorter than this test's own timeout, so that a process that hangs is ended below.
            boolean exited = process.waitFor(20, TimeUnit.SECONDS);
            String text = Files.readString(output);
            assertThat(exited).as(text).isTrue();
            assertThat(text).contains("NO-SINK-OK 200");
            assertThat(process.exitValue()).as(text).isZero();
        } finally {
            process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            Files.deleteIfExists(output);
        }
    }

    // ---- the application's keys

    private static final CountKey ITEMS = CountKey.of("ServerMetricsTest.Items");
    private static final TimeKey INVENTORY = TimeKey.of("ServerMetricsTest.Inventory");
    private static final PropertyKey TIER = PropertyKey.of("ServerMetricsTest.Tier");
    private static final CountKey NOT_REGISTERED = CountKey.of("ServerMetricsTest.NotRegistered");

    @Test
    void keysTheApplicationRegistersAreWrittenAndReadLikeAnyOther() {
        var service = service((input, context) -> {
            var metrics = context.metrics();
            metrics.addCount(NOT_REGISTERED, 1);
            metrics.addCount(ITEMS, 3);
            metrics.addTimeNanos("ServerMetricsTest.Inventory", 1500);
            metrics.addProperty(TIER, "gold");
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build());

        // Registered more than once, in several calls, together with one of the server's own keys.
        InProcessExchange.call(pipeline(service,
                b -> b.addMetricsSink(records::add)
                        .addMetricKeys(ITEMS, INVENTORY, ServerMetrics.FAULT)
                        .addMetricKeys(TIER, ITEMS, ServerMetrics.TIME)),
                scalars("x"));
        var registered = only();
        records.clear();
        InProcessExchange.call(pipeline(service, b -> b.addMetricsSink(records::add)), scalars("x"));
        var plain = only();

        for (var record : List.of(registered, plain)) {
            assertComplete(record);
            assertThat(record.count(ITEMS)).isEqualTo(3);
            assertThat(record.count("ServerMetricsTest.Items")).isEqualTo(3);
            assertThat(record.timeNanos(INVENTORY)).isEqualTo(1500);
            assertThat(record.property("ServerMetricsTest.Tier")).isEqualTo("gold");
            assertThat(record.count(NOT_REGISTERED)).isEqualTo(1);
            assertThat(record.count(ServerMetrics.FAULT)).isZero();
            // Each entry once, whatever was registered.
            assertThat(record.metrics()).extracting(Metric::name).doesNotHaveDuplicates();
        }
        // With and without registration the record holds the same entries; registered keys follow the server's.
        assertThat(registered.metrics()).extracting(Metric::name)
                .containsExactlyInAnyOrderElementsOf(plain.metrics().stream().map(Metric::name).toList());
        var names = registered.metrics().stream().map(Metric::name).toList();
        assertThat(names.subList(names.size() - 4, names.size())).containsExactly(
                "ServerMetricsTest.Items",
                "ServerMetricsTest.Inventory",
                "ServerMetricsTest.Tier",
                "ServerMetricsTest.NotRegistered");
        assertThatThrownBy(() -> Server.builder().addMetricKeys(ITEMS, null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void anAuthenticationPhaseInWhichNothingRunsIsPresentAndTakesNoTime() {
        InProcessExchange.call(pipeline(failing(), b -> b.addMetricsSink(records::add)), scalars("ok"));
        var record = only();
        assertComplete(record);
        assertThat(phases(record)).isEqualTo(PHASES);
        assertThat(record.find(ServerMetrics.AUTHENTICATION_TIME))
                .isEqualTo(new Metric.Time("AuthenticationTime", Duration.ZERO, 1, MetricUnit.NANOSECONDS));

        // With something to do in it, the phase is timed: here a hook that takes a while.
        records.clear();
        var slow = new ServerInterceptor() {
            @Override
            public void readAfterRouting(OperationRequestHook<?, ?, ?> hook) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        InProcessExchange.call(pipeline(failing(), b -> b.interceptors(slow).addMetricsSink(records::add)),
                scalars("ok"));
        assertThat(only().time(ServerMetrics.AUTHENTICATION_TIME)).isGreaterThanOrEqualTo(Duration.ofMillis(15));
        assertComplete(only());
    }

    // ---- recording never disturbs the request

    @Test
    void aSinkThatThrowsDisturbsNeitherTheRequestNorTheOtherSinks() {
        var recorder = new Recorder();
        var pipeline = pipeline(service((input, context) -> {
            // A unit of work started from the request goes through the same sinks: closing it must not throw
            // into the handler.
            context.metrics().newUnitOfWork().close();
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
    void anApplicationCountUnderAReservedNameInAnotherUnitIsRefusedWhereItIsWritten() {
        var plain = new Recorder();
        InProcessExchange.call(pipeline(failing(), b -> b.interceptors(plain)), scalars("ok"));

        var refused = new ArrayList<Throwable>();
        var recorder = new Recorder();
        var pipeline = pipeline(service((input, context) -> {
            try {
                context.metrics().addCount("Fault", 5, MetricUnit.BYTES);
            } catch (IllegalArgumentException e) {
                refused.add(e);
            }
            // In the server's unit it is accepted, and adds to what the server writes.
            context.metrics().addCount("Error", 2);
            context.metrics().addProperty("Operation", "Mine");
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.interceptors(recorder).addMetricsSink(records::add));
        var exchange = new ObservedExchange(scalars("ok"), true);
        pipeline.handle(exchange);

        // The request, its hooks and its termination are what they are without metrics.
        assertThat(exchange.delegateResponse().statusCode()).isEqualTo(200);
        assertThat(recorder.calls).isEqualTo(plain.calls);
        assertThat(exchange.events).containsExactly("respond", "terminate:true");

        assertThat(refused).hasSize(1);
        assertThat(refused.get(0)).hasMessageContaining("Fault").hasMessageContaining("BYTES");
        var record = only();
        // Every entry of the server is there, the refused one as the server wrote it.
        assertThat(record.find(ServerMetrics.FAULT))
                .isEqualTo(new Metric.Count("Fault", 0, 1, MetricUnit.ONE));
        assertThat(record.find(ServerMetrics.ERROR)).isEqualTo(new Metric.Count("Error", 2, 2, MetricUnit.ONE));
        assertThat(record.find(ServerMetrics.FAILURE)).isNotNull();
        assertThat(record.find(ServerMetrics.TRANSMIT_FAILURE)).isNotNull();
        assertThat(record.find(ServerMetrics.RESPONSE_BODY_BYTES)).isNotNull();
        assertThat(record.time(ServerMetrics.TIME)).isPositive();
        assertThat(phases(record)).isEqualTo(PHASES);
        assertThat(record.property(ServerMetrics.OUTCOME)).isEqualTo(ServerMetrics.OUTCOME_SUCCESS);
        // A property under a reserved name is overwritten at the end, and names and keys are one entry.
        assertThat(record.property(ServerMetrics.OPERATION)).isEqualTo("SimpleScalarProperties");
        assertThat(record.property("Operation")).isEqualTo("SimpleScalarProperties");
        assertThat(record.metrics().stream().filter(m -> m.name().equals("Operation"))).hasSize(1);
    }

    /** An exchange with a peer, as an engine's has. */
    private static ObservedExchange from(HttpRequest request, SocketAddress peer) {
        return new ObservedExchange(request, true) {
            @Override
            public ConnectionInfo connection() {
                return new ConnectionInfo() {
                    @Override
                    public SocketAddress remoteAddress() {
                        return peer;
                    }

                    @Override
                    public SocketAddress localAddress() {
                        return null;
                    }
                };
            }
        };
    }

    @Test
    void thePeersAddressIsRecordedInNumericForm() throws Exception {
        var pipeline = pipeline(failing(), b -> b.addMetricsSink(records::add));
        var named = InetAddress.getByAddress("a-host-name.example", new byte[] {10, 0, 0, 7});
        pipeline.handle(from(scalars("ok"), new InetSocketAddress(named, 4711)));
        pipeline.handle(from(
                scalars("ok"),
                new InetSocketAddress(InetAddress.getByName("::1"), 8080)));
        pipeline.handle(from(scalars("ok"), InetSocketAddress.createUnresolved("proxy.example", 80)));
        pipeline.handle(from(scalars("ok"), UnixDomainSocketAddress.of("/tmp/server.sock")));

        assertThat(records).extracting(record -> record.property(ServerMetrics.REMOTE_ADDRESS))
                .containsExactly("10.0.0.7:4711", "[0:0:0:0:0:0:0:1]:8080", "proxy.example:80", "/tmp/server.sock");
    }

    @Test
    void anAddressThatCannotBeRenderedCostsOnlyTheAddress() {
        var pipeline = pipeline(failing(), b -> b.addMetricsSink(records::add));
        var exchange = from(scalars("ok"), new SocketAddress() {
            @Override
            public String toString() {
                throw new IllegalStateException("no text");
            }
        });
        pipeline.handle(exchange);

        assertThat(exchange.delegateResponse().statusCode()).isEqualTo(200);
        assertThat(exchange.events).containsExactly("respond", "terminate:true");
        var record = only();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_SUCCESS, "200");
        assertThat(record.property(ServerMetrics.REMOTE_ADDRESS)).isNull();
        assertThat(record.find(ServerMetrics.REQUEST_BODY_BYTES)).isNotNull();
        assertThat(phases(record)).isEqualTo(PHASES);
    }

    @Test
    void aConnectionThatCannotBeReadCostsOnlyTheAddress() {
        var pipeline = pipeline(failing(), b -> b.addMetricsSink(records::add));
        var asked = new AtomicInteger();
        var exchange = new ObservedExchange(scalars("ok"), true) {
            @Override
            public ConnectionInfo connection() {
                asked.incrementAndGet();
                throw new IllegalStateException("no connection");
            }
        };
        pipeline.handle(exchange);

        assertThat(asked).hasValue(1);
        assertThat(exchange.delegateResponse().statusCode()).isEqualTo(200);
        assertThat(exchange.events).containsExactly("respond", "terminate:true");
        var record = only();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_SUCCESS, "200");
        assertThat(record.property(ServerMetrics.REMOTE_ADDRESS)).isNull();
        assertThat(record.find(ServerMetrics.REQUEST_BODY_BYTES)).isNotNull();
    }

    @Test
    void aRequestLengthThatCannotBeReadCostsOnlyTheLength() throws Exception {
        var pipeline = pipeline(failing(), b -> b.addMetricsSink(records::add));
        var asked = new AtomicInteger();
        var peer = new InetSocketAddress(InetAddress.getByAddress(new byte[] {10, 0, 0, 9}), 9000);
        var exchange = new ObservedExchange(scalars("ok"), true) {
            @Override
            public long contentLength() {
                if (events.contains("respond")) {
                    asked.incrementAndGet();
                    throw new IllegalStateException("too late");
                }
                return super.contentLength();
            }

            @Override
            public ConnectionInfo connection() {
                return new ConnectionInfo() {
                    @Override
                    public SocketAddress remoteAddress() {
                        return peer;
                    }

                    @Override
                    public SocketAddress localAddress() {
                        return null;
                    }
                };
            }
        };
        pipeline.handle(exchange);

        assertThat(asked).hasValue(1);
        assertThat(exchange.delegateResponse().statusCode()).isEqualTo(200);
        assertThat(exchange.events).containsExactly("respond", "terminate:true");
        var record = only();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_SUCCESS, "200");
        assertThat(record.find(ServerMetrics.REQUEST_BODY_BYTES)).isNull();
        // The address was read all the same.
        assertThat(record.property(ServerMetrics.REMOTE_ADDRESS)).isEqualTo("10.0.0.9:9000");
    }

    /** A request, the server it is sent to, and what makes the case interesting. */
    private record Case(
            String name,
            Supplier<Service> service,
            UnaryOperator<ServerBuilder> configure,
            Supplier<HttpRequest> request,
            int status) {}

    private static ServerInterceptor replaceBody(Runnable onClose) {
        return new ServerInterceptor() {
            @Override
            public <RequestT> RequestT modifyBeforeRouting(RequestHook<RequestT> hook) {
                var request = hook.mapRequest(HttpRequest.class);
                var original = request.body();
                byte[] bytes = new byte[original.asByteBuffer().remaining()];
                original.asByteBuffer().get(bytes);
                var body = new DataStream() {
                    @Override
                    public long contentLength() {
                        return bytes.length;
                    }

                    @Override
                    public String contentType() {
                        return "application/cbor";
                    }

                    @Override
                    public boolean isReplayable() {
                        return true;
                    }

                    @Override
                    public boolean isAvailable() {
                        return true;
                    }

                    @Override
                    public InputStream asInputStream() {
                        return new ByteArrayInputStream(bytes);
                    }

                    @Override
                    public void close() {
                        onClose.run();
                    }
                };
                return hook.asRequestType(request.toModifiableCopy().setBody(body));
            }
        };
    }

    @Test
    void aRequestIsHandledExactlyAsItIsWithoutMetrics() {
        var throwingResponseHook = new ServerInterceptor() {
            @Override
            public void readBeforeTransmit(ResponseHook<?, ?, ?, ?> hook) {
                throw new IllegalStateException("response hook");
            }
        };
        var throwingCompletionHook = new ServerInterceptor() {
            @Override
            public void readAfterExecution(CompletionHook hook) {
                throw new IllegalStateException("completion hook");
            }
        };
        var throwingRelease = replaceBody(() -> {
            throw new IllegalStateException("release");
        });
        var cases = List.of(
                new Case("success", ServerMetricsTest::failing, b -> b, () -> scalars("ok"), 200),
                new Case("modeled error", ServerMetricsTest::failing, b -> b, ServerPipelineTest::greeting, 400),
                new Case("unmodeled failure", ServerMetricsTest::failing, b -> b, () -> scalars("boom"), 500),
                new Case("unknown operation",
                        ServerMetricsTest::failing,
                        b -> b,
                        () -> request("Nope", ByteBuffer.allocate(0)),
                        404),
                new Case("malformed input",
                        ServerMetricsTest::failing,
                        b -> b,
                        () -> request("SimpleScalarProperties", ByteBuffer.wrap(new byte[] {(byte) 0x9f, 1, 2})),
                        400),
                new Case("body over the limit",
                        ServerMetricsTest::failing,
                        b -> b.maxRequestBodyBytes(2),
                        () -> scalars("a value longer than two bytes"),
                        413),
                new Case("failed authentication",
                        () -> authenticatedService(new ArrayList<>()),
                        b -> b.addAuthenticator(bearer()),
                        () -> scalars("x"),
                        401),
                new Case("failing response hook",
                        ServerMetricsTest::failing,
                        b -> b.addInterceptor(throwingResponseHook),
                        () -> scalars("ok"),
                        500),
                new Case("failing completion hook",
                        ServerMetricsTest::failing,
                        b -> b.addInterceptor(throwingCompletionHook),
                        () -> scalars("ok"),
                        200),
                new Case("failing release of a replaced body",
                        ServerMetricsTest::failing,
                        b -> b.addInterceptor(throwingRelease),
                        () -> scalars("ok"),
                        200));

        for (var c : cases) {
            var plain = new Recorder();
            var plainExchange = new ObservedExchange(c.request().get(), true);
            // A limit of one request at a time: a permit that is not released fails the request after it.
            var plainPipeline = pipeline(c.service().get(),
                    b -> c.configure().apply(b).addInterceptor(plain).maxConcurrentRequests(1));
            plainPipeline.handle(plainExchange);
            assertThat(plainExchange.delegateResponse().statusCode()).as(c.name()).isEqualTo(c.status());

            records.clear();
            var metered = new Recorder();
            var exchange = new ObservedExchange(c.request().get(), true);
            var pipeline = pipeline(c.service().get(),
                    b -> c.configure()
                            .apply(b)
                            .addInterceptor(metered)
                            .maxConcurrentRequests(1)
                            .addMetricsSink(records::add));
            pipeline.handle(exchange);

            var response = exchange.delegateResponse();
            var expected = plainExchange.delegateResponse();
            assertThat(response.statusCode()).as(c.name()).isEqualTo(c.status());
            assertThat(response.headers().map()).as(c.name()).isEqualTo(expected.headers().map());
            assertThat(response.body().asByteBuffer()).as(c.name()).isEqualTo(expected.body().asByteBuffer());
            assertThat(metered.calls).as(c.name()).isEqualTo(plain.calls);
            assertThat(exchange.events).as(c.name()).isEqualTo(plainExchange.events);
            if (plain.completion != null) {
                assertThat(metered.completion.statusCode()).as(c.name()).isEqualTo(plain.completion.statusCode());
                assertThat(metered.completion.responseComplete())
                        .as(c.name())
                        .isEqualTo(plain.completion.responseComplete());
                assertThat(metered.completion.error() == null).as(c.name()).isEqualTo(plain.completion.error() == null);
            }

            var record = only();
            assertComplete(record);
            assertThat(record.property(ServerMetrics.STATUS_CODE)).as(c.name()).isEqualTo(String.valueOf(c.status()));

            // The permit came back.
            records.clear();
            var again = new ObservedExchange(c.request().get(), true);
            pipeline.handle(again);
            assertThat(again.delegateResponse().statusCode()).as(c.name()).isEqualTo(c.status());
            only();
        }
    }

    @Test
    void anExchangeThatFailsToTerminateIsATransmitFailure() {
        var recorder = new Recorder();
        var pipeline = pipeline(failing(),
                b -> b.interceptors(recorder).maxConcurrentRequests(1).addMetricsSink(records::add));
        var exchange = new ObservedExchange(scalars("ok"), true) {
            @Override
            public boolean terminate(boolean awaitTransmission) {
                super.terminate(awaitTransmission);
                throw new IllegalStateException("terminate");
            }
        };
        pipeline.handle(exchange);

        assertThat(exchange.events).containsExactly("respond", "terminate:true");
        assertThat(recorder.calls).last().isEqualTo("readAfterExecution");
        assertThat(recorder.completion.responseComplete()).isFalse();
        var record = only();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_FRAMEWORK_FAILURE, "200");
        assertThat(record.count(ServerMetrics.TRANSMIT_FAILURE)).isEqualTo(1);
        assertThat(record.property(ServerMetrics.ERROR_TYPE)).isEqualTo("java.lang.IllegalStateException");
        // The permit came back.
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);
    }

    @Test
    void aResponseThatCannotBeSentAtAllHasNoStatus() {
        var recorder = new Recorder();
        var pipeline = pipeline(failing(),
                b -> b.interceptors(recorder).maxConcurrentRequests(1).addMetricsSink(records::add));
        var exchange = new ObservedExchange(scalars("ok"), true) {
            @Override
            public void respond(int status, HttpHeaders headers, ByteBuffer body) {
                events.add("respond-failed");
                throw new UncheckedIOException(new IOException("peer gone"));
            }
        };
        pipeline.handle(exchange);

        // The first attempt and the fallback both fail; the exchange is still terminated.
        assertThat(exchange.events).containsExactly("respond-failed", "respond-failed", "terminate:true");
        assertThat(recorder.completion.statusCode()).isZero();
        var record = only();
        assertComplete(record);
        assertThat(record.property(ServerMetrics.STATUS_CODE)).isNull();
        assertThat(record.property(ServerMetrics.OUTCOME)).isEqualTo(ServerMetrics.OUTCOME_FRAMEWORK_FAILURE);
        assertThat(record.count(ServerMetrics.TRANSMIT_FAILURE)).isEqualTo(1);
        assertThat(record.property(ServerMetrics.ERROR_TYPE)).isEqualTo("java.io.UncheckedIOException");
        // The size is of the body last prepared, which was the fallback's.
        assertThat(record.find(ServerMetrics.RESPONSE_BODY_BYTES)).isNotNull();
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);
    }

    @Test
    void theRequestsTimeEndsWhenTheExchangeDoes() {
        var terminated = new AtomicLong();
        var releaseBegan = new AtomicLong();
        var slowCompletion = new ServerInterceptor() {
            @Override
            public void readAfterExecution(CompletionHook hook) {
                pause(50);
            }
        };
        // A replaced body is released after the exchange has been terminated.
        var slowRelease = replaceBody(() -> {
            releaseBegan.compareAndSet(0, System.nanoTime());
            pause(50);
        });
        var pipeline = pipeline(failing(),
                b -> b.interceptors(slowRelease, slowCompletion).addMetricsSink(records::add));
        var exchange = new ObservedExchange(scalars("ok"), true) {
            @Override
            public boolean terminate(boolean awaitTransmission) {
                boolean result = super.terminate(awaitTransmission);
                terminated.set(System.nanoTime());
                return result;
            }
        };
        pipeline.handle(exchange);

        var record = only();
        assertComplete(record);
        // The request's time ends between the exchange's termination and the cleanup that follows it, however
        // long the request took to get there.
        long end = record.startNanos() + record.time(ServerMetrics.TIME).toNanos();
        assertThat(end - terminated.get()).isGreaterThanOrEqualTo(0);
        assertThat(releaseBegan.get() - end).isGreaterThanOrEqualTo(0);
        // The record itself lasts through the cleanup and the completion hook.
        assertThat(record.duration().minus(record.time(ServerMetrics.TIME)))
                .isGreaterThanOrEqualTo(Duration.ofMillis(100));
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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
        assertThat(records.get(0).time(ServerMetrics.TIME)).isNull();
        // This request failed before it had an id.
        assertThat(records.get(0).property(ServerMetrics.REQUEST_ID)).isNull();
    }

    // ---- streamed responses

    /** A stream the test feeds chunk by chunk; an empty chunk ends it. */
    static final class FedStream extends InputStream {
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
        try (var work = metrics.newUnitOfWork()) {
            work.addProperty("Name", "work-during-the-stream");
        }
        assertThat(records).hasSize(1);
        // A child is part of the request's record, which is not delivered for its closing.
        try (var part = metrics.newChild()) {
            part.addCount("Events", 1);
        }
        assertThat(records).hasSize(1);
        // And a child that is still open when the stream ends.
        var held = metrics.newChild();
        body.feed(new byte[0]);
        request.join();

        // The response is over and the server has closed the record, which waits for the child: nothing was
        // delivered, and nothing was given up on.
        assertThat(exchange.written).hasSize(3);
        assertThat(exchange.events).containsExactly("respond", "stream-ended", "terminate:true");
        assertThat(records).hasSize(1);
        assertThat(metrics.isOpen()).isFalse();
        held.addCount("Events", 1);
        held.close();
        assertThat(exchange.events).containsExactly("respond", "stream-ended", "terminate:true", "delivered");
        assertThat(records).hasSize(2);
        assertThat(records.get(1).isComplete()).isTrue();
        assertThat(records.get(1).property(ServerMetrics.ABANDONED)).isNull();
        var record = records.get(1);
        assertThat(record.isOpen()).isFalse();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_SUCCESS, "200");
        assertThat(record.find(Metric.Count.class, "Events"))
                .isEqualTo(new Metric.Count("Events", 5, 5, MetricUnit.ONE));
        assertThat(record.property("Completion")).isEqualTo("seen");
        // A streamed body has no size to report.
        assertThat(record.find(ServerMetrics.RESPONSE_BODY_BYTES)).isNull();
        // The stream's life is transmit time, not handler time.
        assertThat(record.time(ServerMetrics.TRANSMIT_TIME)).isGreaterThan(record.time(ServerMetrics.HANDLER_TIME));

        // A thread that outlived the response: its write is dropped, and nothing fails.
        metrics.addCount("Events", 1);
        assertThat(record.count("Events")).isEqualTo(5);
    }

    @Test
    void aStreamThatFailsPartWayIsOneRecordWithATransmitFailure() {
        var failingBody = new InputStream() {
            private int reads;

            @Override
            public int read() throws IOException {
                if (reads++ == 0) {
                    return 1;
                }
                throw new IOException("the producer failed");
            }
        };
        var streamed = new ServerInterceptor() {
            @Override
            @SuppressWarnings("unchecked")
            public <ResponseT> ResponseT modifyBeforeTransmit(ResponseHook<?, ?, ?, ResponseT> hook) {
                var response = (HttpResponse) hook.response();
                return (ResponseT) response.toModifiableCopy()
                        .setBody(DataStream.ofInputStream(failingBody, "application/octet-stream", -1));
            }
        };
        var recorder = new Recorder();
        var pipeline = pipeline(failing(),
                b -> b.interceptors(streamed, recorder).maxConcurrentRequests(1).addMetricsSink(records::add));
        var exchange = new ObservedExchange(scalars("ok"), true) {
            @Override
            public void respond(int status, HttpHeaders headers, DataStream stream) {
                events.add("respond");
                try (var in = stream.asInputStream()) {
                    in.readAllBytes();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }

            @Override
            public boolean isCommitted() {
                return events.contains("respond");
            }
        };
        pipeline.handle(exchange);

        // The head had been sent, so there is no second response; the exchange is terminated and reported once.
        assertThat(exchange.events).containsExactly("respond", "terminate:true");
        assertThat(recorder.completion.responseComplete()).isFalse();
        var record = only();
        assertComplete(record);
        assertOutcome(record, ServerMetrics.OUTCOME_FRAMEWORK_FAILURE, "200");
        assertThat(record.count(ServerMetrics.TRANSMIT_FAILURE)).isEqualTo(1);
        assertThat(record.property(ServerMetrics.ERROR_TYPE)).isEqualTo("java.io.UncheckedIOException");
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);
    }

    // ---- what a sink can make of a record

    /** A sink that adds up nothing itself: it writes each time it is given, call by call if it asks for that. */
    private static final class TimesSink implements MetricsSink {
        final List<String> times = new ArrayList<>();
        private final Set<MetricKind> wanted;

        TimesSink(Set<MetricKind> wanted) {
            this.wanted = wanted;
        }

        @Override
        public Set<MetricKind> wantsCalls() {
            return wanted;
        }

        @Override
        public void accept(MetricsRecord record) {
            record.forEach(new MetricsVisitor() {
                @Override
                public Set<MetricKind> wantsCalls() {
                    return wanted;
                }

                @Override
                public void time(String name, long totalNanos, int samples, MetricUnit firstUnit) {
                    if (name.equals("Query")) {
                        times.add(totalNanos + "/" + samples + " " + firstUnit);
                    }
                }
            });
        }
    }

    @Test
    void eachSinkGetsTheCallsItAsksForAndTheOthersTheSum() {
        var each = new TimesSink(Set.of(MetricKind.TIME));
        var sums = new TimesSink(Set.of());
        var pipeline = pipeline(service((input, context) -> {
            context.metrics().addTime("Query", 2, MetricUnit.MICROSECONDS);
            context.metrics().addTimeNanos("Query", 500);
            try (var child = context.metrics().newChild()) {
                child.addTimeNanos("Query", 1);
            }
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.addMetricsSink(each).addMetricsSink(sums));
        InProcessExchange.call(pipeline, scalars("ok"));

        assertThat(each.times).containsExactly("2000/1 MICROSECONDS", "500/1 MICROSECONDS", "1/1 MICROSECONDS");
        assertThat(sums.times).containsExactly("2501/3 MICROSECONDS");
    }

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
