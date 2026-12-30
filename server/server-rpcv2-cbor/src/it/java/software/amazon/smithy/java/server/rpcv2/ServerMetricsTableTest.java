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
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import smithy.protocoltests.rpcv2Cbor.model.GreetingWithErrorsOutput;
import smithy.protocoltests.rpcv2Cbor.model.InvalidGreeting;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesInput;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesOutput;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.metrics.Metric;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.PropertyKey;
import software.amazon.smithy.java.metrics.TimeKey;
import software.amazon.smithy.java.server.OperationHandler;
import software.amazon.smithy.java.server.ServerBuilder;
import software.amazon.smithy.java.server.ServerMetrics;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.interceptors.OutputHook;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.ObservedExchange;

/**
 * What the server writes into the record of every kind of request, held to one table; and the records of requests that
 * the pipeline loses track of.
 */
@Timeout(60)
class ServerMetricsTableTest {

    private static final List<TimeKey> PHASES = List.of(
            ServerMetrics.ROUTING_TIME,
            ServerMetrics.AUTHENTICATION_TIME,
            ServerMetrics.DESERIALIZATION_TIME,
            ServerMetrics.HANDLER_TIME,
            ServerMetrics.SERIALIZATION_TIME,
            ServerMetrics.TRANSMIT_TIME);

    // ---- what the server writes: one table

    /**
     * What the server writes for one kind of request.
     */
    private record Expect(
            String name,
            Supplier<Service> service,
            UnaryOperator<ServerBuilder> configure,
            Supplier<ObservedExchange> exchange,
            String outcome,
            String status,
            String errorType,
            String operation,
            String protocol,
            boolean transmitFailure,
            boolean requestBytes,
            boolean responseBytes,
            List<TimeKey> phases) {}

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

    private static Supplier<ObservedExchange> over(Supplier<HttpRequest> request) {
        return () -> new ObservedExchange(request.get(), true);
    }

    private static final String SCALARS = "SimpleScalarProperties";
    private static final String CBOR = "smithy.protocols#rpcv2Cbor";

    private static List<Expect> table() {
        var throwingResponseHook = new ServerInterceptor() {
            @Override
            public void readBeforeTransmit(ResponseHook<?, ?, ?, ?> hook) {
                throw new IllegalStateException("response hook");
            }
        };
        var throwingOutputHook = new ServerInterceptor() {
            @Override
            public void readAfterInvocation(
                    OutputHook<?, ?, ?> hook
            ) {
                throw new IllegalStateException("output hook");
            }
        };
        return List.of(
                new Expect("success",
                        ServerMetricsTableTest::failing,
                        b -> b,
                        over(() -> scalars("ok")),
                        "Success",
                        "200",
                        null,
                        SCALARS,
                        CBOR,
                        false,
                        true,
                        true,
                        PHASES),
                new Expect("nothing claims it",
                        ServerMetricsTableTest::failing,
                        b -> b,
                        over(() -> HttpRequest.create()
                                .setMethod("GET")
                                .setUri(SmithyUri.of("http://localhost/nothing/here?secret=1"))
                                .setHeaders(HttpHeaders.of(Map.of()))),
                        "ClientError",
                        "404",
                        "software.amazon.smithy.java.server.core.ServerHttpException",
                        null,
                        null,
                        false,
                        true,
                        true,
                        List.of(ServerMetrics.ROUTING_TIME,
                                ServerMetrics.SERIALIZATION_TIME,
                                ServerMetrics.TRANSMIT_TIME)),
                new Expect("claimed but not routed",
                        ServerMetricsTableTest::failing,
                        b -> b,
                        over(() -> request("Nope", ByteBuffer.allocate(0))),
                        "ClientError",
                        "404",
                        "smithy.framework#UnknownOperationException",
                        null,
                        CBOR,
                        false,
                        true,
                        true,
                        List.of(ServerMetrics.ROUTING_TIME,
                                ServerMetrics.SERIALIZATION_TIME,
                                ServerMetrics.TRANSMIT_TIME)),
                new Expect("fails in authentication",
                        () -> authenticatedService(new ArrayList<>()),
                        b -> b.addAuthenticator(bearer()),
                        over(() -> scalars("x")),
                        "ClientError",
                        "401",
                        "smithy.framework#NotAuthorizedException",
                        SCALARS,
                        CBOR,
                        false,
                        true,
                        true,
                        List.of(ServerMetrics.ROUTING_TIME,
                                ServerMetrics.AUTHENTICATION_TIME,
                                ServerMetrics.SERIALIZATION_TIME,
                                ServerMetrics.TRANSMIT_TIME)),
                new Expect("fails in deserialization",
                        ServerMetricsTableTest::failing,
                        b -> b,
                        over(() -> request(SCALARS, ByteBuffer.wrap(new byte[] {(byte) 0x9f, 1, 2}))),
                        "ClientError",
                        "400",
                        "smithy.framework#MalformedRequestException",
                        SCALARS,
                        CBOR,
                        false,
                        true,
                        true,
                        List.of(ServerMetrics.ROUTING_TIME,
                                ServerMetrics.AUTHENTICATION_TIME,
                                ServerMetrics.DESERIALIZATION_TIME,
                                ServerMetrics.SERIALIZATION_TIME,
                                ServerMetrics.TRANSMIT_TIME)),
                new Expect("fails in the handler",
                        ServerMetricsTableTest::failing,
                        b -> b,
                        over(() -> scalars("boom")),
                        "FrameworkFailure",
                        "500",
                        "java.lang.IllegalStateException",
                        SCALARS,
                        CBOR,
                        false,
                        true,
                        true,
                        PHASES),
                new Expect("a modeled error from the handler",
                        ServerMetricsTableTest::failing,
                        b -> b,
                        over(ServerPipelineTest::greeting),
                        "ClientError",
                        "400",
                        "smithy.protocoltests.rpcv2Cbor#InvalidGreeting",
                        "GreetingWithErrors",
                        CBOR,
                        false,
                        true,
                        true,
                        PHASES),
                new Expect("fails in a hook after the handler",
                        ServerMetricsTableTest::failing,
                        b -> b.addInterceptor(throwingOutputHook),
                        over(() -> scalars("ok")),
                        "FrameworkFailure",
                        "500",
                        "java.lang.IllegalStateException",
                        SCALARS,
                        CBOR,
                        false,
                        true,
                        true,
                        PHASES),
                new Expect("fails in a hook before the response",
                        ServerMetricsTableTest::failing,
                        b -> b.addInterceptor(throwingResponseHook),
                        over(() -> scalars("ok")),
                        "FrameworkFailure",
                        "500",
                        "java.lang.IllegalStateException",
                        SCALARS,
                        CBOR,
                        true,
                        true,
                        true,
                        PHASES),
                new Expect("the response is not completely written",
                        ServerMetricsTableTest::failing,
                        b -> b,
                        () -> new ObservedExchange(scalars("ok"), false),
                        "FrameworkFailure",
                        "200",
                        "java.io.IOException",
                        SCALARS,
                        CBOR,
                        true,
                        true,
                        true,
                        PHASES),
                new Expect("the response cannot be sent at all",
                        ServerMetricsTableTest::failing,
                        b -> b,
                        () -> new ObservedExchange(scalars("ok"), true) {
                            @Override
                            public void respond(int status, HttpHeaders headers, ByteBuffer body) {
                                throw new UncheckedIOException(new IOException("peer gone"));
                            }
                        },
                        "FrameworkFailure",
                        null,
                        "java.io.UncheckedIOException",
                        SCALARS,
                        CBOR,
                        true,
                        true,
                        true,
                        PHASES));
    }

    /** Holds what was written for a request to the table's row. */
    private static void assertWritten(Expect expect, Map<String, Metric> entries) {
        var names = new LinkedHashSet<String>();
        var properties = new LinkedHashMap<String, String>();
        properties.put("Outcome", expect.outcome());
        properties.put("HttpMethod", expect.operation() == null && expect.protocol() == null ? "GET" : "POST");
        properties.put("StatusCode", expect.status());
        properties.put("ErrorType", expect.errorType());
        properties.put("Operation", expect.operation());
        properties.put("Service", expect.operation() == null ? null : "smithy.protocoltests.rpcv2Cbor#RpcV2Protocol");
        properties.put("Protocol", expect.protocol());
        properties.forEach((name, value) -> {
            if (value != null) {
                names.add("property " + name);
                assertThat(entries.get("property " + name)).as(expect.name() + ": " + name)
                        .isEqualTo(new Metric.Property(name, value));
            }
        });
        names.add("property RequestId");
        assertThat(((Metric.Property) entries.get("property RequestId")).value()).as(expect.name()).hasSize(32);
        names.add("property Path");
        assertThat(((Metric.Property) entries.get("property Path")).value()).as(expect.name())
                .startsWith("/")
                .doesNotContain("?");

        boolean failure = expect.outcome().equals("FrameworkFailure");
        var counts = new LinkedHashMap<String, Double>();
        counts.put("Fault", failure || expect.outcome().equals("ServerFault") ? 1.0 : 0.0);
        counts.put("Error", expect.outcome().equals("ClientError") ? 1.0 : 0.0);
        counts.put("Failure", failure ? 1.0 : 0.0);
        counts.put("TransmitFailure", expect.transmitFailure() ? 1.0 : 0.0);
        counts.forEach((name, value) -> {
            names.add("count " + name);
            assertThat(entries.get("count " + name)).as(expect.name() + ": " + name)
                    .isEqualTo(new Metric.Count(name, value, 1, MetricUnit.ONE));
        });
        for (String name : List.of("RequestBodyBytes", "ResponseBodyBytes")) {
            if (name.equals("RequestBodyBytes") ? expect.requestBytes() : expect.responseBytes()) {
                names.add("count " + name);
                var bytes = (Metric.Count) entries.get("count " + name);
                assertThat(bytes).as(expect.name() + ": " + name).isNotNull();
                assertThat(bytes.unit()).isEqualTo(MetricUnit.BYTES);
                assertThat(bytes.samples()).isEqualTo(1);
                assertThat(bytes.sum()).isGreaterThanOrEqualTo(0);
            }
        }

        // The phases that were entered, each once, account for the whole request.
        long sum = 0;
        for (TimeKey phase : expect.phases()) {
            names.add("time " + phase.name());
            var time = (Metric.Time) entries.get("time " + phase.name());
            assertThat(time).as(expect.name() + ": " + phase.name()).isNotNull();
            assertThat(time.samples()).isEqualTo(1);
            sum += time.total().toNanos();
        }
        names.add("time Time");
        var time = (Metric.Time) entries.get("time Time");
        assertThat(time.samples()).as(expect.name()).isEqualTo(1);
        assertThat(time.total()).as(expect.name()).isEqualTo(Duration.ofNanos(sum)).isPositive();

        // And nothing else.
        assertThat(entries.keySet()).as(expect.name()).containsExactlyInAnyOrderElementsOf(names);
    }

    private static Map<String, Metric> entries(MetricsRecord record) {
        var result = new LinkedHashMap<String, Metric>();
        for (Metric metric : record.metrics()) {
            String kind = switch (metric) {
                case Metric.Count c -> "count";
                case Metric.Time t -> "time";
                case Metric.Level l -> "level";
                case Metric.Property p -> "property";
                case Metric.Observation o -> "observation";
            };
            result.put(kind + " " + metric.name(), metric);
        }
        return result;
    }

    @Test
    void aRecordHoldsWhatTheTableSays() {
        for (Expect expect : table()) {
            var records = new ArrayList<MetricsRecord>();
            var pipeline = pipeline(expect.service().get(),
                    b -> expect.configure().apply(b).addMetricsSink(records::add));
            pipeline.handle(expect.exchange().get());

            assertThat(records).as(expect.name()).hasSize(1);
            assertWritten(expect, entries(records.get(0)));
        }
    }

    @Test
    void aRequestRefusedByTheConcurrencyLimitHoldsWhatTheTableWouldSay() throws Exception {
        var expect = new Expect("refused by the concurrency limit",
                null,
                null,
                null,
                "ClientError",
                "429",
                "smithy.framework#ThrottlingException",
                "GreetingWithErrors",
                CBOR,
                false,
                true,
                true,
                List.of(ServerMetrics.ROUTING_TIME,
                        ServerMetrics.AUTHENTICATION_TIME,
                        ServerMetrics.SERIALIZATION_TIME,
                        ServerMetrics.TRANSMIT_TIME));
        var records = new CopyOnWriteArrayList<MetricsRecord>();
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
        assertThat(records).hasSize(1);
        assertWritten(expect, entries(records.get(0)));

        release.countDown();
        first.join();
        // The permit was released.
        assertThat(InProcessExchange.call(pipeline, greeting()).statusCode()).isEqualTo(200);
        assertThat(records).hasSize(3);
    }

    // ---- the application's writes

    private static final CountKey ITEMS = CountKey.of("ServerMetricsTableTest.Items");
    private static final TimeKey INVENTORY = TimeKey.of("ServerMetricsTableTest.Inventory");
    private static final PropertyKey TIER = PropertyKey.of("ServerMetricsTableTest.Tier");

    /** A handler that uses its metrics as an application does. */
    private static final OperationHandler<SimpleScalarPropertiesInput, SimpleScalarPropertiesOutput> WRITES =
            (input, context) -> {
                var metrics = context.metrics();
                metrics.addCount(ITEMS, 3);
                metrics.addCount("ByName", 2, MetricUnit.BYTES);
                metrics.addProperty(TIER, "Gold");
                metrics.addLevel("QueueDepth", 7);
                try (var timer = metrics.startTimer(INVENTORY)) {
                    metrics.addProperty("Attempt", 2);
                }
                try (var child = metrics.newChild()) {
                    child.addProperty("Dependency", "Payments");
                }
                // The request's unit is on loan: closing it changes nothing.
                try (var lent = context.metrics()) {
                    lent.addCount(ITEMS, 1);
                }
                metrics.close();
                metrics.addCount(ITEMS, 1);
                return SimpleScalarPropertiesOutput.builder().stringValue(input.getStringValue()).build();
            };

    private static Service writing() {
        return service(WRITES, (input, context) -> GreetingWithErrorsOutput.builder().build());
    }

    // ---- a request the pipeline loses track of

    /** An exchange that fails where nothing in the pipeline expects it to: after the response, in finish. */
    private static ObservedExchange failsAfterResponding() {
        return new ObservedExchange(scalars("ok"), true) {
            @Override
            public boolean isCommitted() {
                if (events.contains("respond")) {
                    throw new IllegalStateException("broken exchange");
                }
                return super.isCommitted();
            }
        };
    }

    @Test
    void aRequestThatIsGivenUpOnWithAChildOpenIsMarkedAndStillWaitsForTheChild() {
        var left = new AtomicReference<MetricsRecord>();
        Service leaving = service((input, context) -> {
            var child = context.metrics().newChild();
            child.addCount(ITEMS, 1);
            left.set(child);
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build());

        // The record is marked and closed by the server at once, and delivered when the child closes.
        var records = new ArrayList<MetricsRecord>();
        var pipeline = pipeline(leaving, b -> b.maxConcurrentRequests(1).addMetricsSink(records::add));
        assertThatThrownBy(() -> pipeline.handle(failsAfterResponding())).hasMessage("broken exchange");
        assertThat(records).isEmpty();
        left.get().addCount(ITEMS, 2);
        left.get().close();
        assertThat(records).hasSize(1);
        var record = records.get(0);
        assertThat(record.property(ServerMetrics.ABANDONED)).isEqualTo("true");
        assertThat(record.property(ServerMetrics.OUTCOME)).isNull();
        assertThat(record.isComplete()).isTrue();
        assertThat(record.count(ITEMS)).isEqualTo(3);
        // The permit came back, and the next request is one record of its own.
        left.set(null);
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);
        left.get().close();
        assertThat(records).hasSize(2);
        assertThat(records.get(1).property(ServerMetrics.ABANDONED)).isNull();
    }

    @Test
    void aRequestThatLeavesThePipelineByAnExceptionHasWhatWasWrittenWhileItRan() {
        var records = new ArrayList<MetricsRecord>();
        var pipeline = pipeline(writing(), b -> b.addMetricsSink(records::add));

        assertThatThrownBy(() -> pipeline.handle(failsAfterResponding())).hasMessage("broken exchange");

        // One record: what the handler's child wrote is in it.
        assertThat(records).hasSize(1);
        var record = records.get(0);
        assertThat(record.parent()).isNull();
        assertThat(record.property("Dependency")).isEqualTo("Payments");
        assertThat(record.property(ServerMetrics.ABANDONED)).isEqualTo("true");
        assertThat(record.property(ServerMetrics.REQUEST_ID)).hasSize(32);
        assertThat(record.property(ServerMetrics.OPERATION)).isEqualTo(SCALARS);
        assertThat(record.property(ServerMetrics.OUTCOME)).isNull();
    }

    @Test
    void aRequestThatFailsBeforeItHasACallIsMarkedAndDeliveredOnce() {
        var records = new ArrayList<MetricsRecord>();
        var pipeline = pipeline(writing(), b -> b.addMetricsSink(records::add));
        var exchange = new ObservedExchange(scalars("ok"), true) {
            @Override
            public String method() {
                throw new IllegalStateException("broken exchange");
            }
        };

        assertThatThrownBy(() -> pipeline.handle(exchange)).hasMessage("broken exchange");

        assertThat(records).hasSize(1);
        assertThat(records.get(0).metrics()).containsExactly(new Metric.Property("Abandoned", "true"));
    }
}
