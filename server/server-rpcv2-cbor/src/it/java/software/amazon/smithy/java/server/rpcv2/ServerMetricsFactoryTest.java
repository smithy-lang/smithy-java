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
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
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
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.metrics.Metric;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsGroup;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsWriter;
import software.amazon.smithy.java.metrics.MetricsWriterFactory;
import software.amazon.smithy.java.metrics.PropertyKey;
import software.amazon.smithy.java.metrics.TimeKey;
import software.amazon.smithy.java.metrics.acmeshaped.AcmeMetrics;
import software.amazon.smithy.java.metrics.acmeshaped.AcmeUnit;
import software.amazon.smithy.java.metrics.acmeshaped.AcmeWriter;
import software.amazon.smithy.java.metrics.acmeshaped.RecordingAcmeMetrics;
import software.amazon.smithy.java.metrics.acmeshaped.WriterBackedAcmeMetrics;
import software.amazon.smithy.java.server.OperationHandler;
import software.amazon.smithy.java.server.RequestContext;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerBuilder;
import software.amazon.smithy.java.server.ServerMetrics;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.interceptors.CompletionHook;
import software.amazon.smithy.java.server.interceptors.OperationRequestHook;
import software.amazon.smithy.java.server.interceptors.OutputHook;
import software.amazon.smithy.java.server.interceptors.RequestHook;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.rpcv2.ServerMetricsTest.FedStream;
import software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.ObservedExchange;
import software.amazon.smithy.java.server.rpcv2.ServerPipelineTest.Recorder;

/**
 * A server whose requests' metrics are written to what a {@link MetricsWriterFactory} opens, in place of a record
 * handed to sinks: one unit of work per request, closed once on every path, written with what the server writes to
 * a record, and never able to disturb the request, whatever the factory and its writers do.
 */
@Timeout(60)
class ServerMetricsFactoryTest {

    private static final List<TimeKey> PHASES = List.of(
            ServerMetrics.ROUTING_TIME,
            ServerMetrics.AUTHENTICATION_TIME,
            ServerMetrics.DESERIALIZATION_TIME,
            ServerMetrics.HANDLER_TIME,
            ServerMetrics.SERIALIZATION_TIME,
            ServerMetrics.TRANSMIT_TIME);

    /** Every name the server writes at the end of a request. */
    private static final Set<String> SERVER_NAMES = Set.of(
            "RequestId",
            "Service",
            "Operation",
            "Protocol",
            "HttpMethod",
            "Path",
            "RemoteAddress",
            "StatusCode",
            "Outcome",
            "ErrorType",
            "Fault",
            "Error",
            "Failure",
            "TransmitFailure",
            "RequestBodyBytes",
            "ResponseBodyBytes",
            "Time",
            "RoutingTime",
            "AuthenticationTime",
            "DeserializationTime",
            "HandlerTime",
            "SerializationTime",
            "TransmitTime");

    // ---- a factory that keeps everything it is told

    /** One call on a unit of work, as it was made. */
    record Raw(long sequence, String kind, String name, MetricUnit unit, Object value, int samples, Thread thread) {
        @Override
        public String toString() {
            return kind + " " + name + "=" + value + (unit == null ? "" : " " + unit) + " x" + samples;
        }
    }

    /**
     * A writer as a factory may make one: the eight methods, no lock, no memory of having been closed. It keeps
     * each call as it was made and notes every way in which it is misused.
     */
    static class Unit implements MetricsWriter {
        final Recording factory;
        final List<Raw> raw = new CopyOnWriteArrayList<>();
        final List<Unit> children = new CopyOnWriteArrayList<>();
        final AtomicInteger inside = new AtomicInteger();
        final AtomicInteger overlaps = new AtomicInteger();
        final AtomicInteger afterClose = new AtomicInteger();
        final AtomicInteger closes = new AtomicInteger();
        volatile long closedAt;
        volatile Thread closedBy;
        /** The group this unit was made a child with, or null. */
        volatile MetricsGroup group;

        Unit(Recording factory) {
            this.factory = factory;
        }

        private void call(String kind, String name, MetricUnit unit, Object value, int samples) {
            if (closes.get() != 0) {
                afterClose.incrementAndGet();
            }
            if (inside.incrementAndGet() != 1) {
                overlaps.incrementAndGet();
            }
            try {
                raw.add(new Raw(factory.sequence.incrementAndGet(),
                        kind,
                        name,
                        unit,
                        value,
                        samples,
                        Thread.currentThread()));
                factory.onWrite(this, name);
            } finally {
                inside.decrementAndGet();
            }
        }

        @Override
        public void addCount(String name, double sum, MetricUnit unit, int samples) {
            call("count", name, unit, sum, samples);
        }

        @Override
        public void addTimeNanos(String name, long totalNanos, int samples) {
            call("time", name, null, totalNanos, samples);
        }

        @Override
        public void addLevel(String name, double sum, MetricUnit unit, int samples) {
            call("level", name, unit, sum, samples);
        }

        @Override
        public void addProperty(String name, Object value) {
            call("property", name, null, value, 1);
        }

        @Override
        public MetricsWriter newChild() {
            if (closes.get() != 0) {
                afterClose.incrementAndGet();
            }
            return factory.child(this);
        }

        @Override
        public MetricsWriter newChild(MetricsGroup group) {
            Unit child = (Unit) newChild();
            if (child != null) {
                child.group = group;
            }
            return child;
        }

        /** The server asks the factory for a unit of work of its own, never a unit. */
        @Override
        public MetricsWriter newUnitOfWork() {
            throw new AssertionError("newUnitOfWork() was called on a factory's writer");
        }

        @Override
        public void close() {
            if (inside.get() != 0) {
                overlaps.incrementAndGet();
            }
            closes.incrementAndGet();
            closedAt = factory.sequence.incrementAndGet();
            closedBy = Thread.currentThread();
            factory.onClose(this);
        }

        /** The calls on names the server writes. */
        List<Raw> server() {
            return raw.stream().filter(r -> SERVER_NAMES.contains(r.name())).toList();
        }

        /** What the calls add up to, as a record would hold them. */
        Map<String, Metric> entries() {
            var result = new LinkedHashMap<String, Metric>();
            for (Raw r : raw) {
                String id = r.kind() + " " + r.name();
                Metric before = result.get(id);
                result.put(id, switch (r.kind()) {
                    case "count" -> {
                        var b = (Metric.Count) before;
                        yield new Metric.Count(r.name(),
                                (b == null ? 0 : b.sum()) + (double) r.value(),
                                (b == null ? 0 : b.samples()) + r.samples(),
                                r.unit());
                    }
                    case "level" -> {
                        var b = (Metric.Level) before;
                        yield new Metric.Level(r.name(),
                                (b == null ? 0 : b.sum()) + (double) r.value(),
                                (b == null ? 0 : b.samples()) + r.samples(),
                                r.unit());
                    }
                    case "time" -> {
                        var b = (Metric.Time) before;
                        yield new Metric.Time(r.name(),
                                (b == null ? Duration.ZERO : b.total()).plusNanos((long) r.value()),
                                (b == null ? 0 : b.samples()) + r.samples());
                    }
                    default -> new Metric.Property(r.name(), String.valueOf(r.value()));
                });
            }
            return result;
        }

        void assertUsedProperly() {
            assertThat(overlaps).as("calls that overlapped").hasValue(0);
            assertThat(afterClose).as("calls after close").hasValue(0);
            assertThat(closes).as("closes").hasValue(1);
        }
    }

    /** Opens {@link Unit}s, and misbehaves as it is told. */
    static class Recording implements MetricsWriterFactory {
        final AtomicInteger sequence = new AtomicInteger();
        final List<Unit> units = new CopyOnWriteArrayList<>();
        final AtomicInteger opens = new AtomicInteger();

        @Override
        public MetricsWriter open() {
            opens.incrementAndGet();
            var unit = new Unit(this);
            units.add(unit);
            return unit;
        }

        MetricsWriter child(Unit parent) {
            var child = new Unit(this);
            parent.children.add(child);
            return child;
        }

        void onWrite(Unit unit, String name) {}

        void onClose(Unit unit) {}

        /** A mark in the order of things, to tell what came before what. */
        long now() {
            return sequence.incrementAndGet();
        }

        Unit only() {
            assertThat(units).hasSize(1);
            assertThat(opens).hasValue(1);
            return units.get(0);
        }

        int closes() {
            return units.stream().mapToInt(u -> u.closes.get()).sum();
        }
    }

    // ---- what the server writes: one table, checked against a record and against a factory's writer

    /**
     * What the server writes for one kind of request. Written down here from what the server is meant to record,
     * not read back from either of the two places in the pipeline that write it.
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
                        ServerMetricsFactoryTest::failing,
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
                        ServerMetricsFactoryTest::failing,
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
                        ServerMetricsFactoryTest::failing,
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
                        ServerMetricsFactoryTest::failing,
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
                        ServerMetricsFactoryTest::failing,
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
                        ServerMetricsFactoryTest::failing,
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
                        ServerMetricsFactoryTest::failing,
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
                        ServerMetricsFactoryTest::failing,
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
                        ServerMetricsFactoryTest::failing,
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
                        ServerMetricsFactoryTest::failing,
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

    /** Holds what was written for a request, whichever way, to the table's row. */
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
    void aFactorysWriterIsWrittenWhatTheTableSaysEachEntryOnceAtTheEndAndIsThenClosed() {
        for (Expect expect : table()) {
            var factory = new Recording();
            var marks = new long[2];
            var requestThread = Thread.currentThread();
            var marker = new ServerInterceptor() {
                @Override
                public void readBeforeTransmit(ResponseHook<?, ?, ?, ?> hook) {
                    // The response is about to be sent: routing, the handler and serialization are behind us.
                    marks[0] = factory.now();
                }

                @Override
                public void readAfterExecution(CompletionHook hook) {
                    marks[1] = factory.now();
                }
            };
            var pipeline = pipeline(expect.service().get(),
                    b -> expect.configure().apply(b.addInterceptor(marker)).metricsFactory(factory));
            pipeline.handle(expect.exchange().get());

            var unit = factory.only();
            assertWritten(expect, unit.entries());
            unit.assertUsedProperly();

            // Each entry was written once: a writer need not replace what it is given twice.
            var written = unit.raw.stream().map(r -> r.kind() + " " + r.name()).toList();
            assertThat(written).as(expect.name()).doesNotHaveDuplicates();
            assertThat(unit.raw).as(expect.name()).allSatisfy(r -> {
                assertThat(r.samples()).isEqualTo(1);
                assertThat(r.thread()).isSameAs(requestThread);
                // In one batch after the completion hooks, with nothing while the request ran.
                assertThat(r.sequence()).isGreaterThan(marks[1]).isGreaterThan(marks[0]);
                assertThat(r.sequence()).isLessThan(unit.closedAt);
                // A property is text, and is never absent.
                if (r.kind().equals("property")) {
                    assertThat(r.value()).isInstanceOf(String.class);
                }
            });
            assertThat(marks[1]).as(expect.name()).isPositive();
            assertThat(unit.closedBy).isSameAs(requestThread);
        }
    }

    @Test
    void aRequestRefusedByTheConcurrencyLimitIsWrittenTheSameBothWays() throws Exception {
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
        for (boolean withFactory : new boolean[] {false, true}) {
            var records = new CopyOnWriteArrayList<MetricsRecord>();
            var factory = new Recording();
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
                    b -> withFactory
                            ? b.maxConcurrentRequests(1).metricsFactory(factory)
                            : b.maxConcurrentRequests(1).addMetricsSink(records::add));
            var first = Thread.ofVirtual().start(() -> InProcessExchange.call(pipeline, scalars("x")));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(InProcessExchange.call(pipeline, greeting()).statusCode()).isEqualTo(429);
            if (withFactory) {
                // The first request's unit is open; the refused one's is written and closed.
                assertThat(factory.units).hasSize(2);
                assertThat(factory.units.get(0).closes).hasValue(0);
                assertWritten(expect, factory.units.get(1).entries());
                factory.units.get(1).assertUsedProperly();
            } else {
                assertThat(records).hasSize(1);
                assertWritten(expect, entries(records.get(0)));
            }

            release.countDown();
            first.join();
            // The permit was released.
            assertThat(InProcessExchange.call(pipeline, greeting()).statusCode()).isEqualTo(200);
            if (withFactory) {
                assertThat(factory.opens).hasValue(3);
                assertThat(factory.closes()).isEqualTo(3);
            }
        }
    }

    // ---- the application's writes

    private static final CountKey ITEMS = CountKey.of("ServerMetricsFactoryTest.Items");
    private static final TimeKey INVENTORY = TimeKey.of("ServerMetricsFactoryTest.Inventory");
    private static final PropertyKey TIER = PropertyKey.of("ServerMetricsFactoryTest.Tier");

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

    @Test
    void theHandlerAndTheInterceptorsWriteStraightIntoTheRequestsUnitOfWork() {
        var factory = new Recording();
        var seen = new CopyOnWriteArrayList<MetricsWriter>();
        var duringTheHandler = new AtomicReference<List<Raw>>();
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
            }

            @Override
            public void readAfterExecution(CompletionHook hook) {
                seen.add(hook.context().metrics());
                hook.context().metrics().addCount("Completed", 1);
            }
        };
        var pipeline = pipeline(service((input, context) -> {
            seen.add(context.metrics());
            var output = WRITES.handle(input, context);
            // Nothing is kept on the way: it is in the unit of work while the request is still running.
            duringTheHandler.set(List.copyOf(factory.units.get(0).raw));
            return output;
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.interceptors(interceptor).metricsFactory(factory));

        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);

        var unit = factory.only();
        unit.assertUsedProperly();
        // The same writer everywhere, and it is the server's guard, not the factory's unit.
        assertThat(seen).hasSize(4);
        assertThat(seen).allSatisfy(writer -> assertThat(writer).isSameAs(seen.get(0)).isNotSameAs(unit));
        assertThat(seen.get(0).isEnabled()).isTrue();

        assertThat(duringTheHandler.get().stream().map(Raw::toString)).containsExactly(
                "property Stage=before x1",
                "property Tenant=acme x1",
                "count ServerMetricsFactoryTest.Items=3.0 ONE x1",
                "count ByName=2.0 BYTES x1",
                "property ServerMetricsFactoryTest.Tier=Gold x1",
                "level QueueDepth=7.0 ONE x1",
                "property Attempt=2 x1",
                duringTheHandler.get().get(7).toString(),
                "count ServerMetricsFactoryTest.Items=1.0 ONE x1",
                "count ServerMetricsFactoryTest.Items=1.0 ONE x1");
        assertThat(duringTheHandler.get().get(7).toString()).startsWith("time ServerMetricsFactoryTest.Inventory=");

        var entries = unit.entries();
        assertThat(entries.get("count ServerMetricsFactoryTest.Items"))
                .isEqualTo(new Metric.Count(ITEMS.name(), 5, 3, MetricUnit.ONE));
        assertThat(entries.get("count Completed")).isEqualTo(new Metric.Count("Completed", 1, 1, MetricUnit.ONE));
        // The server's entries follow the application's, the completion hook's included.
        long lastOfTheApplication = unit.raw.stream()
                .filter(r -> !SERVER_NAMES.contains(r.name()))
                .mapToLong(Raw::sequence)
                .max()
                .orElseThrow();
        assertThat(unit.server()).isNotEmpty()
                .allSatisfy(r -> assertThat(r.sequence()).isGreaterThan(lastOfTheApplication));

        // The child was a unit of its own, closed by the handler.
        assertThat(unit.children).hasSize(1);
        var child = unit.children.get(0);
        assertThat(child.raw.stream().map(Raw::toString)).containsExactly("property Dependency=Payments x1");
        child.assertUsedProperly();
    }

    @Test
    void aWriteAfterTheRequestHasEndedNeverReachesTheUnitOfWork() {
        var factory = new Recording();
        var kept = new AtomicReference<MetricsWriter>();
        var late = new AtomicReference<MetricsWriter>();
        var pipeline = pipeline(service((input, context) -> {
            kept.set(context.metrics());
            late.set(context.metrics().newChild());
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()), b -> b.metricsFactory(factory));
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);

        var unit = factory.only();
        int written = unit.raw.size();
        kept.get().addCount(ITEMS, 1);
        kept.get().addProperty(TIER, new Object());
        kept.get().startTimer(INVENTORY).close();
        assertThat(kept.get().newChild()).isSameAs(MetricsWriter.disabled());
        assertThat(kept.get().unwrap(Unit.class)).isNull();
        assertThat(unit.raw).hasSize(written);

        // A child taken while the request ran outlives it, and is closed by whoever took it. The request's
        // unit is kept open for it, though nothing more of the application's reaches that unit.
        assertThat(unit.closes).hasValue(0);
        var child = unit.children.get(0);
        late.get().addProperty("Name", "after-the-request");
        assertThat(child.closes).hasValue(0);
        late.get().close();
        late.get().addProperty("Name", "too-late");
        assertThat(unit.raw).hasSize(written);
        unit.assertUsedProperly();
        assertThat(child.raw.stream().map(Raw::toString)).containsExactly("property Name=after-the-request x1");
        child.assertUsedProperly();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    @Test
    void aChildThatIsNeverClosedIsClosedByTheServerAndTheUnitOfWorkIsMarkedIncomplete() throws Exception {
        var factory = new Recording();
        var left = new AtomicReference<MetricsWriter>();
        var pipeline = pipeline(service((input, context) -> {
            var child = context.metrics().newChild(MetricsGroup.of("Dependency"));
            child.addCount(ITEMS, 1);
            left.set(child);
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.metricsChildGrace(Duration.ofMillis(30)).metricsFactory(factory));
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);

        var unit = factory.only();
        assertThat(unit.closes).hasValue(0);
        await(() -> unit.closes.get() == 1);

        unit.assertUsedProperly();
        var child = unit.children.get(0);
        await(() -> child.closes.get() == 1);
        child.assertUsedProperly();
        assertThat(child.group).isEqualTo(MetricsGroup.of("Dependency"));
        // The server's entries, written when the request ended, and then the mark, last before the close.
        assertThat(unit.entries().get("property Outcome")).isEqualTo(new Metric.Property("Outcome", "Success"));
        assertThat(unit.entries().get("property Incomplete")).isEqualTo(new Metric.Property("Incomplete", "true"));
        assertThat(unit.raw.get(unit.raw.size() - 1).name()).isEqualTo("Incomplete");
        assertThat(child.raw.stream().map(Raw::toString))
                .containsExactly("count ServerMetricsFactoryTest.Items=1.0 ONE x1");

        // Closing the child now, or writing to it, reaches nothing.
        left.get().addCount(ITEMS, 1);
        left.get().close();
        assertThat(child.closes).hasValue(1);
        assertThat(child.afterClose).hasValue(0);
    }

    @Test
    void anAcmeRecordIsReportedIncompleteForAChildLeftOpenButNotForAContributorMadeOnTheUnwrappedObject()
            throws Exception {
        var acme = new RecordingAcmeMetrics.Factory();
        var raw = new AtomicReference<AcmeMetrics>();
        var useTheAcmeObject = new AtomicBoolean();
        var pipeline = pipeline(service((input, context) -> {
            if (useTheAcmeObject.get()) {
                // On Acme's terms: the server does not see this contributor.
                raw.set(context.metrics().unwrap(AcmeMetrics.class).newMetrics());
            } else {
                context.metrics().newChild().addCount(ITEMS, 1);
            }
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.metricsChildGrace(Duration.ofMillis(30)).metricsFactory(AcmeWriter.factory(acme)));

        // A child made through the writer and never closed: the record is reported after the grace period.
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);
        assertThat(acme.reported).isEmpty();
        await(() -> acme.reported.size() == 1);
        assertThat(acme.reported.get(0)).contains("property Incomplete=true", "property Outcome=Success")
                .anyMatch(line -> line.startsWith("count ServerMetricsFactoryTest.Items=1.0"));
        assertThat(acme.usedAfterClose).hasValue(0);

        // A contributor made on the Acme object itself: Acme's record waits for it, as Acme has it, and the
        // server, which has closed everything it knows of, cannot end it.
        useTheAcmeObject.set(true);
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);
        Thread.sleep(150);
        assertThat(acme.reported).hasSize(1);
        raw.get().close();
        assertThat(acme.reported).hasSize(2);
        assertThat(acme.reported.get(1)).contains("property Outcome=Success")
                .doesNotContain("property Incomplete=true");
    }

    @Test
    void aUnitOfWorkOfItsOwnIsOpenedByTheFactoryAlsoOnceTheRequestHasEnded() {
        var factory = new Recording();
        var kept = new AtomicReference<MetricsWriter>();
        var pipeline = pipeline(service((input, context) -> {
            kept.set(context.metrics());
            try (var own = context.metrics().newUnitOfWork()) {
                own.addCount(ITEMS, 1);
            }
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()), b -> b.metricsFactory(factory));
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);

        // The request's unit and the one the handler started, each closed once, the handler's first.
        assertThat(factory.units).hasSize(2);
        var request = factory.units.get(0);
        var own = factory.units.get(1);
        request.assertUsedProperly();
        own.assertUsedProperly();
        assertThat(own.closedAt).isLessThan(request.closedAt);
        assertThat(own.raw.stream().map(Raw::toString))
                .containsExactly("count ServerMetricsFactoryTest.Items=1.0 ONE x1");
        assertThat(request.children).isEmpty();
        assertThat(request.entries()).doesNotContainKey("count ServerMetricsFactoryTest.Items");

        // After the request: the factory is asked again, and nothing is called on the request's closed unit.
        try (var late = kept.get().newUnitOfWork()) {
            assertThat(late).isNotSameAs(MetricsWriter.disabled());
            late.addCount(ITEMS, 2);
            try (var child = late.newChild()) {
                child.addCount(ITEMS, 3);
            }
        }
        assertThat(factory.units).hasSize(3);
        var late = factory.units.get(2);
        late.assertUsedProperly();
        assertThat(late.children).hasSize(1);
        late.children.get(0).assertUsedProperly();
        assertThat(request.afterClose).hasValue(0);
        assertThat(request.closes).hasValue(1);
    }

    @Test
    void unwrapReachesWhatTheFactorysWriterHasUnderneath() {
        var factory = new Recording();
        var unwrapped = new ArrayList<Object>();
        var pipeline = pipeline(service((input, context) -> {
            unwrapped.add(context.metrics().unwrap(Unit.class));
            unwrapped.add(context.metrics().unwrap(MetricsRecord.class));
            unwrapped.add(context.metrics().unwrap(String.class));
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()), b -> b.metricsFactory(factory));
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);

        // The unit says it is itself underneath; it has no record.
        assertThat(unwrapped).containsExactly(factory.only(), null, null);
    }

    @Test
    void aFactoryMayOpenRecordsAndThenARecordIsUnderneath() {
        var delivered = new CopyOnWriteArrayList<MetricsRecord>();
        var underneath = new AtomicReference<MetricsRecord>();
        var kept = new AtomicReference<MetricsWriter>();
        var pipeline = pipeline(service((input, context) -> {
            kept.set(context.metrics());
            underneath.set(context.metrics().unwrap(MetricsRecord.class));
            context.metrics().addCount(ITEMS, 3);
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.metricsFactory(() -> MetricsRecord.open(delivered::add)));
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);

        assertThat(delivered).containsExactly(underneath.get());
        assertThat(underneath.get().count(ITEMS)).isEqualTo(3);
        assertThat(underneath.get().property(ServerMetrics.OUTCOME)).isEqualTo("Success");
        assertThat(underneath.get().isOpen()).isFalse();
        // Once the request has ended the writer gives nothing up any more.
        assertThat(kept.get().unwrap(MetricsRecord.class)).isNull();
    }

    @Test
    void aServerHasSinksOrAFactoryNotBoth() {
        var builder =
                Server.builder().addService(failing()).addMetricsSink(record -> {}).metricsFactory(new Recording());
        assertThatThrownBy(builder::toConfig)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("a metrics sink cannot be combined with a metrics factory");
        // Keys registered for a record's layout mean nothing to a factory, and do no harm.
        var factory = new Recording();
        var pipeline = pipeline(writing(), b -> b.addMetricKeys(ITEMS, TIER).metricsFactory(factory));
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);
        factory.only().assertUsedProperly();
    }

    // ---- one unit per request, closed once

    @Test
    void requestsAtTheSameTimeEachHaveAUnitOfTheirOwnClosedInWhateverOrderTheyEnd() throws Exception {
        var factory = new Recording();
        var bothIn = new CountDownLatch(2);
        var releaseFirst = new CountDownLatch(1);
        var releaseSecond = new CountDownLatch(1);
        var pipeline = pipeline(service((input, context) -> {
            context.metrics().addProperty("Who", input.getStringValue());
            bothIn.countDown();
            try {
                ("first".equals(input.getStringValue()) ? releaseFirst : releaseSecond).await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()), b -> b.metricsFactory(factory));

        var first = Thread.ofPlatform().start(() -> InProcessExchange.call(pipeline, scalars("first")));
        var second = Thread.ofPlatform().start(() -> InProcessExchange.call(pipeline, scalars("second")));
        assertThat(bothIn.await(10, TimeUnit.SECONDS)).isTrue();
        // Both are open. The one that started second ends first.
        assertThat(factory.opens).hasValue(2);
        assertThat(factory.closes()).isZero();
        releaseSecond.countDown();
        second.join(10_000);
        assertThat(factory.closes()).isEqualTo(1);
        releaseFirst.countDown();
        first.join(10_000);

        assertThat(factory.units).hasSize(2);
        var ids = new LinkedHashSet<String>();
        for (Unit unit : factory.units) {
            unit.assertUsedProperly();
            var entries = unit.entries();
            // Its own request's entries, written by its own request's thread.
            String who = ((Metric.Property) entries.get("property Who")).value();
            assertThat(unit.closedBy).isSameAs(who.equals("first") ? first : second);
            assertThat(unit.raw).allSatisfy(r -> assertThat(r.thread()).isSameAs(unit.closedBy));
            assertThat(entries.get("property Outcome")).isEqualTo(new Metric.Property("Outcome", "Success"));
            ids.add(((Metric.Property) entries.get("property RequestId")).value());
        }
        assertThat(ids).hasSize(2);
        Unit closedFirst = factory.units.stream().min((a, b) -> Long.compare(a.closedAt, b.closedAt)).orElseThrow();
        assertThat(((Metric.Property) closedFirst.entries().get("property Who")).value()).isEqualTo("second");
    }

    @Test
    void theUnitOfAStreamedResponseIsClosedWhenTheStreamHasEndedAndTheCompletionHooksHaveRun() throws Exception {
        var factory = new Recording();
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
        };
        // Like the network engines: respond returns only when the whole body has been read.
        var exchange = new ObservedExchange(scalars("x"), true) {
            @Override
            public void respond(int status, HttpHeaders headers, DataStream stream) {
                events.add("respond");
                respondEntered.countDown();
                try (var in = stream.asInputStream()) {
                    byte[] buffer = new byte[64];
                    while (in.read(buffer) >= 0) {
                        Thread.onSpinWait();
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
        var completion = new ServerInterceptor() {
            @Override
            public void readAfterExecution(CompletionHook hook) {
                exchange.events.add("completion-hook");
                hook.context().metrics().addProperty("Completion", "seen");
            }
        };
        var closing = new Recording() {
            @Override
            void onClose(Unit unit) {
                // The request's own unit, not the child the test closes while the stream runs.
                if (units.contains(unit)) {
                    exchange.events.add("closed");
                }
            }
        };
        var pipeline = pipeline(service((input, ctx) -> {
            context.set(ctx);
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, ctx) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.interceptors(streamed, completion).metricsFactory(closing));
        var request = Thread.ofVirtual().start(() -> pipeline.handle(exchange));
        assertThat(respondEntered.await(5, TimeUnit.SECONDS)).isTrue();

        // The handler returned long ago; the response is still being written, and so the unit of work is open.
        var metrics = context.get().metrics();
        var unit = closing.units.get(0);
        for (int event = 0; event < 3; event++) {
            assertThat(unit.closes).hasValue(0);
            metrics.addCount("Events", 1);
            body.feed(new byte[] {(byte) event});
        }
        assertThat(unit.raw.stream().map(Raw::toString)).containsExactly(
                "count Events=1.0 ONE x1",
                "count Events=1.0 ONE x1",
                "count Events=1.0 ONE x1");
        try (var work = metrics.newChild()) {
            work.addProperty("Name", "work-during-the-stream");
        }
        body.feed(new byte[0]);
        request.join();

        assertThat(exchange.events)
                .containsExactly("respond", "stream-ended", "terminate:true", "completion-hook", "closed");
        unit.assertUsedProperly();
        var entries = unit.entries();
        assertThat(entries.get("count Events")).isEqualTo(new Metric.Count("Events", 3, 3, MetricUnit.ONE));
        assertThat(entries.get("property Completion")).isEqualTo(new Metric.Property("Completion", "seen"));
        assertThat(entries.get("property Outcome")).isEqualTo(new Metric.Property("Outcome", "Success"));
        // A streamed body has no size to report.
        assertThat(entries).doesNotContainKey("count ResponseBodyBytes");
        assertThat(((Metric.Time) entries.get("time TransmitTime")).total())
                .isGreaterThan(((Metric.Time) entries.get("time HandlerTime")).total());

        // A thread that outlived the response: its write is dropped.
        metrics.addCount("Events", 1);
        assertThat(unit.entries().get("count Events")).isEqualTo(new Metric.Count("Events", 3, 3, MetricUnit.ONE));
        unit.assertUsedProperly();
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
    void aRequestThatLeavesThePipelineByAnExceptionHasItsUnitMarkedAndClosedOnce() {
        var factory = new Recording();
        var pipeline = pipeline(writing(), b -> b.maxConcurrentRequests(1).metricsFactory(factory));

        assertThatThrownBy(() -> pipeline.handle(failsAfterResponding())).hasMessage("broken exchange");

        var unit = factory.only();
        unit.assertUsedProperly();
        var entries = unit.entries();
        assertThat(entries.get("property Abandoned")).isEqualTo(new Metric.Property("Abandoned", "true"));
        // What the application wrote is there. None of what the server writes at the end is: it does not claim
        // to know how the exchange ended, and it had written nothing before.
        assertThat(entries).containsKey("count ServerMetricsFactoryTest.Items");
        assertThat(unit.server()).isEmpty();
        assertThat(unit.raw.get(unit.raw.size() - 1).name()).isEqualTo("Abandoned");
        // The permit came back.
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);
    }

    @Test
    void aRequestThatIsGivenUpOnWithAChildOpenIsMarkedAndStillWaitsForTheChild() {
        var left = new AtomicReference<MetricsWriter>();
        Service leaving = service((input, context) -> {
            var child = context.metrics().newChild();
            child.addCount(ITEMS, 1);
            left.set(child);
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build());

        // With sinks: the record is marked and closed by the server at once, and delivered when the child closes.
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

        // With a factory: the unit is marked at once and closed, once, when the child has been closed.
        var factory = new Recording();
        var other = pipeline(leaving, b -> b.maxConcurrentRequests(1).metricsFactory(factory));
        assertThatThrownBy(() -> other.handle(failsAfterResponding())).hasMessage("broken exchange");
        var unit = factory.only();
        assertThat(unit.closes).hasValue(0);
        assertThat(unit.entries().get("property Abandoned")).isEqualTo(new Metric.Property("Abandoned", "true"));
        left.get().addCount(ITEMS, 2);
        left.get().close();
        unit.assertUsedProperly();
        var child = unit.children.get(0);
        child.assertUsedProperly();
        assertThat(child.raw).hasSize(2);
        assertThat(unit.entries()).doesNotContainKey("property Incomplete");
        assertThat(unit.raw.get(unit.raw.size() - 1).name()).isEqualTo("Abandoned");
    }

    @Test
    void aRecordOfSuchARequestHasWhatWasWrittenWhileItRan() {
        // The same request with a sink, for the difference: a record has the id and the route from the start.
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
    void aUnitThatCannotBeMarkedOrClosedIsStillClosedOnceAndTheRequestFailsAsItWould() {
        for (String broken : List.of("the mark", "the close", "both")) {
            var factory = new Recording() {
                @Override
                void onWrite(Unit unit, String name) {
                    if (name.equals("Abandoned") && !broken.equals("the close")) {
                        throw new IllegalStateException("cannot mark");
                    }
                }

                @Override
                void onClose(Unit unit) {
                    if (!broken.equals("the mark")) {
                        throw new IllegalStateException("cannot close");
                    }
                }
            };
            var pipeline = pipeline(writing(), b -> b.maxConcurrentRequests(1).metricsFactory(factory));

            // What the caller of the pipeline sees is the exchange's failure, not the metrics'.
            assertThatThrownBy(() -> pipeline.handle(failsAfterResponding())).as(broken).hasMessage("broken exchange");

            factory.only().assertUsedProperly();
            assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).as(broken).isEqualTo(200);
        }
    }

    @Test
    void aRequestThatFailsBeforeItHasACallHasItsUnitMarkedAndClosedOnce() {
        var factory = new Recording();
        var pipeline = pipeline(writing(), b -> b.metricsFactory(factory));
        var exchange = new ObservedExchange(scalars("ok"), true) {
            @Override
            public String method() {
                throw new IllegalStateException("broken exchange");
            }
        };

        assertThatThrownBy(() -> pipeline.handle(exchange)).hasMessage("broken exchange");

        var unit = factory.only();
        unit.assertUsedProperly();
        assertThat(unit.raw.stream().map(Raw::toString)).containsExactly("property Abandoned=true x1");
    }

    // ---- a factory or a writer that fails

    /** A way for a factory to misbehave, and what is then expected of its units. */
    private record Fault(String name, Supplier<Recording> factory, int closes) {}

    private static final class Resource extends Unit {
        Resource(Recording factory) {
            super(factory);
        }

        @Override
        public boolean isEnabled() {
            return false;
        }
    }

    private static List<Fault> faults() {
        return List.of(
                new Fault("open throws", () -> new Recording() {
                    @Override
                    public MetricsWriter open() {
                        opens.incrementAndGet();
                        throw new IllegalStateException("cannot open");
                    }
                }, 0),
                new Fault("open returns null", () -> new Recording() {
                    @Override
                    public MetricsWriter open() {
                        opens.incrementAndGet();
                        return null;
                    }
                }, 0),
                new Fault("open returns the writer that records nothing", () -> new Recording() {
                    @Override
                    public MetricsWriter open() {
                        opens.incrementAndGet();
                        return MetricsWriter.disabled();
                    }
                }, 0),
                new Fault("open returns a unit that records nothing and holds something", () -> new Recording() {
                    @Override
                    public MetricsWriter open() {
                        opens.incrementAndGet();
                        var unit = new Resource(this);
                        units.add(unit);
                        return unit;
                    }
                }, 1),
                new Fault("a unit that cannot say whether it records", () -> new Recording() {
                    @Override
                    public MetricsWriter open() {
                        opens.incrementAndGet();
                        var unit = new Unit(this) {
                            @Override
                            public boolean isEnabled() {
                                throw new IllegalStateException("cannot say");
                            }
                        };
                        units.add(unit);
                        return unit;
                    }
                }, 1),
                new Fault("a unit that cannot say whether it records, nor close", () -> new Recording() {
                    @Override
                    public MetricsWriter open() {
                        opens.incrementAndGet();
                        var unit = new Unit(this) {
                            @Override
                            public boolean isEnabled() {
                                throw new IllegalStateException("cannot say");
                            }
                        };
                        units.add(unit);
                        return unit;
                    }

                    @Override
                    void onClose(Unit unit) {
                        throw new IllegalStateException("cannot close");
                    }
                }, 1),
                new Fault("every write throws", () -> new Recording() {
                    @Override
                    void onWrite(Unit unit, String name) {
                        throw new IllegalArgumentException("cannot write " + name);
                    }
                }, 1),
                new Fault("every write of the application throws", () -> new Recording() {
                    @Override
                    void onWrite(Unit unit, String name) {
                        if (!SERVER_NAMES.contains(name)) {
                            throw new IllegalArgumentException("cannot write " + name);
                        }
                    }
                }, 1),
                new Fault("close throws", () -> new Recording() {
                    @Override
                    void onClose(Unit unit) {
                        throw new IllegalStateException("cannot close");
                    }
                }, 1),
                new Fault("newChild throws", () -> new Recording() {
                    @Override
                    MetricsWriter child(Unit parent) {
                        throw new IllegalStateException("no children");
                    }
                }, 1),
                new Fault("newChild returns null", () -> new Recording() {
                    @Override
                    MetricsWriter child(Unit parent) {
                        return null;
                    }
                }, 1),
                new Fault("newChild returns a child that records nothing", () -> new Recording() {
                    @Override
                    MetricsWriter child(Unit parent) {
                        var child = new Resource(this);
                        parent.children.add(child);
                        return child;
                    }
                }, 1),
                new Fault("everything throws an Error", () -> new Recording() {
                    @Override
                    void onWrite(Unit unit, String name) {
                        throw new StackOverflowError("write");
                    }

                    @Override
                    MetricsWriter child(Unit parent) {
                        throw new StackOverflowError("child");
                    }

                    @Override
                    void onClose(Unit unit) {
                        throw new StackOverflowError("close");
                    }
                }, 1));
    }

    @Test
    void aFactoryOrAWriterThatFailsCostsTheRequestNothingButItsMetrics() {
        for (Fault fault : faults()) {
            // The same request through a server without metrics.
            var plain = new Recorder();
            var plainExchange = new ObservedExchange(scalars("ok"), true);
            // A limit of one request at a time: a permit that is not released fails the request after it.
            var plainPipeline = pipeline(writing(), b -> b.addInterceptor(plain).maxConcurrentRequests(1));
            plainPipeline.handle(plainExchange);
            assertThat(plainExchange.delegateResponse().statusCode()).isEqualTo(200);

            var factory = fault.factory().get();
            var metered = new Recorder();
            var exchange = new ObservedExchange(scalars("ok"), true);
            var pipeline = pipeline(writing(),
                    b -> b.addInterceptor(metered).maxConcurrentRequests(1).metricsFactory(factory));
            pipeline.handle(exchange);

            var response = exchange.delegateResponse();
            var expected = plainExchange.delegateResponse();
            assertThat(response.statusCode()).as(fault.name()).isEqualTo(200);
            assertThat(response.headers().map()).as(fault.name()).isEqualTo(expected.headers().map());
            assertThat(response.body().asByteBuffer()).as(fault.name()).isEqualTo(expected.body().asByteBuffer());
            assertThat(metered.calls).as(fault.name()).isEqualTo(plain.calls);
            assertThat(exchange.events).as(fault.name()).isEqualTo(plainExchange.events);
            assertThat(metered.completion.statusCode()).as(fault.name()).isEqualTo(200);
            assertThat(metered.completion.responseComplete()).as(fault.name()).isTrue();
            assertThat(metered.completion.error()).as(fault.name()).isNull();

            // One open, and one close for whatever was handed over.
            assertThat(factory.opens).as(fault.name()).hasValue(1);
            assertThat(factory.units.stream().mapToInt(u -> u.closes.get()).sum()).as(fault.name())
                    .isEqualTo(fault.closes());
            for (Unit unit : factory.units) {
                assertThat(unit.overlaps).as(fault.name()).hasValue(0);
                assertThat(unit.afterClose).as(fault.name()).hasValue(0);
                for (Unit child : unit.children) {
                    assertThat(child.closes).as(fault.name()).hasValue(1);
                    assertThat(child.afterClose).as(fault.name()).hasValue(0);
                }
            }

            // The permit came back, and the next request is served, with a unit of its own.
            var again = new ObservedExchange(scalars("ok"), true);
            pipeline.handle(again);
            assertThat(again.delegateResponse().statusCode()).as(fault.name()).isEqualTo(200);
            assertThat(factory.opens).as(fault.name()).hasValue(2);
        }
    }

    @Test
    void withoutAUnitOfWorkTheRequestHasTheWriterThatRecordsNothing() {
        for (Fault fault : faults().subList(0, 6)) {
            var seen = new ArrayList<MetricsWriter>();
            var pipeline = pipeline(service((input, context) -> {
                seen.add(context.metrics());
                return SimpleScalarPropertiesOutput.builder().build();
            }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                    b -> b.metricsFactory(fault.factory().get()));
            assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).as(fault.name()).isEqualTo(200);
            assertThat(seen).as(fault.name()).containsExactly(MetricsWriter.disabled());
        }
    }

    @Test
    void aBatchThatFailsPartWayWritesWhatCameBeforeOnceAndNothingAfterAndTheUnitIsClosed() {
        var failed = new AtomicInteger();
        var factory = new Recording() {
            @Override
            void onWrite(Unit unit, String name) {
                // The third thing the server writes for a routed request.
                if (name.equals("Operation")) {
                    failed.incrementAndGet();
                    throw new IllegalArgumentException("cannot write " + name);
                }
            }
        };
        var pipeline = pipeline(failing(), b -> b.maxConcurrentRequests(1).metricsFactory(factory));
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);

        var unit = factory.only();
        unit.assertUsedProperly();
        assertThat(failed).hasValue(1);
        assertThat(unit.raw.stream().map(Raw::name)).containsExactly("RequestId", "Service", "Operation");
        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);
    }

    // ---- the Acme-shaped bridge, end to end

    @Test
    void aRequestsAcmeObjectIsWrittenStraightThroughAndReportedWhenTheRequestEnds() {
        var acme = new RecordingAcmeMetrics.Factory();
        var seenByTheHandler = new AtomicReference<List<String>>();
        var pipeline = pipeline(service((input, context) -> {
            var metrics = context.metrics();
            metrics.addCount(ITEMS, 3);
            metrics.addProperty(TIER, "Gold");
            metrics.addTimeNanos(INVENTORY, 1_500_000);
            // A reserved name, before the server writes it.
            metrics.addProperty("Operation", "Mine");
            // The real object, for a library that takes one; here it is already holding what was written.
            AcmeMetrics real = metrics.unwrap(AcmeMetrics.class);
            assertThat(real).isSameAs(acme.started.get(0));
            real.addDate("StartTime", 1000);
            seenByTheHandler.set(((RecordingAcmeMetrics) real).lines());
            // And a library that takes the Acme type from a service that does not know what is underneath.
            new WriterBackedAcmeMetrics(metrics).addCount("FromALibrary", 2, AcmeUnit.BYTE);
            assertThat(metrics.unwrap(MetricsRecord.class)).isNull();
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.metricsFactory(AcmeWriter.factory(acme)));

        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);

        assertThat(seenByTheHandler.get()).containsExactly(
                "count ServerMetricsFactoryTest.Items=3.0  x1",
                "property ServerMetricsFactoryTest.Tier=Gold",
                "time ServerMetricsFactoryTest.Inventory=1.5 ms x1",
                "property Operation=Mine",
                "date StartTime=1000");
        assertThat(acme.reported).hasSize(1);
        assertThat(acme.closes).hasValue(1);
        assertThat(acme.usedAfterClose).hasValue(0);
        var lines = acme.reported.get(0);
        assertThat(lines.subList(0, 6)).containsExactly(
                "count ServerMetricsFactoryTest.Items=3.0  x1",
                "property ServerMetricsFactoryTest.Tier=Gold",
                "time ServerMetricsFactoryTest.Inventory=1.5 ms x1",
                "property Operation=Mine",
                "date StartTime=1000",
                "count FromALibrary=2.0 B x1");
        // Then what the server knows, each once. Its Operation comes after the application's.
        assertThat(lines.subList(6, lines.size()).stream().map(line -> line.replaceAll("=.*", "")))
                .containsExactly(
                        "property RequestId",
                        "property Service",
                        "property Operation",
                        "property Protocol",
                        "property HttpMethod",
                        "property Path",
                        "property StatusCode",
                        "property Outcome",
                        "count Fault",
                        "count Error",
                        "count Failure",
                        "count TransmitFailure",
                        "count RequestBodyBytes",
                        "count ResponseBodyBytes",
                        "time Time",
                        "time RoutingTime",
                        "time AuthenticationTime",
                        "time DeserializationTime",
                        "time HandlerTime",
                        "time SerializationTime",
                        "time TransmitTime");
        assertThat(lines).contains(
                "property Operation=SimpleScalarProperties",
                "property Outcome=Success",
                "property StatusCode=200",
                "count Fault=0.0  x1");
        assertThat(lines).filteredOn(line -> line.startsWith("count RequestBodyBytes="))
                .singleElement()
                .asString()
                .endsWith(" B x1");
        assertThat(lines).filteredOn(line -> line.startsWith("time Time="))
                .singleElement()
                .asString()
                .endsWith(" ms x1");
    }

    @Test
    void aChildIsAContributorToTheRequestsAcmeRecordWhichWaitsForIt() {
        var acme = new RecordingAcmeMetrics.Factory();
        var late = new AtomicReference<MetricsWriter>();
        var pipeline = pipeline(service((input, context) -> {
            try (var child = context.metrics().newChild()) {
                child.addProperty("Dependency", "Payments");
                // A child shares its request's names: this adds to the request's own Time.
                child.addTimeNanos("Time", 2_000_000);
            }
            late.set(context.metrics().newChild());
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.metricsFactory(AcmeWriter.factory(acme)));

        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);

        // The request has ended. Its Acme object stays open with the child, and its record waits for both.
        assertThat(acme.started).hasSize(1);
        assertThat(acme.started.get(0).isClosed()).isFalse();
        assertThat(acme.reported).isEmpty();
        late.get().addCount("AfterTheRequest", 1);
        late.get().close();
        late.get().addCount("TooLate", 1);

        assertThat(acme.reported).hasSize(1);
        assertThat(acme.closes).hasValue(3);
        assertThat(acme.usedAfterClose).hasValue(0);
        var lines = acme.reported.get(0);
        assertThat(lines).contains("property Dependency=Payments", "count AfterTheRequest=1.0  x1");
        assertThat(lines).noneMatch(line -> line.contains("TooLate"));
        assertThat(lines).filteredOn(line -> line.startsWith("time Time=")).hasSize(2).contains("time Time=2.0 ms x1");
    }

    @Test
    void aUnitOfWorkOfItsOwnIsAAcmeRecordOfItsOwnReportedWhenItCloses() {
        var acme = new RecordingAcmeMetrics.Factory();
        var pipeline = pipeline(service((input, context) -> {
            try (var child = context.metrics().newUnitOfWork()) {
                child.addProperty("Dependency", "Payments");
                // Nothing ties it to its request but what the application writes into it.
                child.addProperty("RequestId", context.requestId());
            }
            assertThat(acme.reported).hasSize(1);
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.metricsFactory(AcmeWriter.factory(acme)));

        assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);

        assertThat(acme.reported).hasSize(2);
        assertThat(acme.reported.get(0)).hasSize(2).first().isEqualTo("property Dependency=Payments");
        assertThat(acme.reported.get(1)).contains("property Outcome=Success")
                .contains(acme.reported.get(0).get(1));
        assertThat(acme.usedAfterClose).hasValue(0);
    }

    @Test
    void aLibraryThatClosesTheAcmeObjectItWasGivenCostsTheRequestOnlyItsMetrics() {
        var acme = new RecordingAcmeMetrics.Factory();
        var pipeline = pipeline(service((input, context) -> {
            context.metrics().addCount(ITEMS, 1);
            // On Acme's terms: the object is the real one, and closing it ends it.
            context.metrics().unwrap(AcmeMetrics.class).close();
            // From here the Acme object refuses everything; the guard keeps that from the handler.
            context.metrics().addCount(ITEMS, 1);
            return SimpleScalarPropertiesOutput.builder().stringValue("served").build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.maxConcurrentRequests(1).metricsFactory(AcmeWriter.factory(acme)));

        for (int request = 1; request <= 2; request++) {
            var response = InProcessExchange.call(pipeline, scalars("ok"));
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(ServerPipelineTest.stringValue(response)).isEqualTo("served");
            assertThat(acme.reported).hasSize(request);
            assertThat(acme.reported.get(request - 1)).containsExactly("count ServerMetricsFactoryTest.Items=1.0  x1");
        }
        // The handler's second write and the server's batch, once per request, were refused by Acme.
        assertThat(acme.usedAfterClose).hasValue(4);
        assertThat(acme.closes).hasValue(2);
    }

    @Test
    void threadsThatWriteWhileARequestEndsNeverReachAAcmeObjectThatHasBeenClosed() throws Exception {
        var acme = new RecordingAcmeMetrics.Factory();
        var writers = new CopyOnWriteArrayList<Thread>();
        var pipeline = pipeline(service((input, context) -> {
            var metrics = context.metrics();
            for (int i = 0; i < 4; i++) {
                writers.add(Thread.ofPlatform().start(() -> {
                    for (int n = 0; n < 2_000; n++) {
                        metrics.addCount(ITEMS, 1);
                        metrics.newChild().close();
                    }
                }));
            }
            return SimpleScalarPropertiesOutput.builder().build();
        }, (input, context) -> GreetingWithErrorsOutput.builder().build()),
                b -> b.metricsFactory(AcmeWriter.factory(acme)));

        for (int round = 0; round < 20; round++) {
            assertThat(InProcessExchange.call(pipeline, scalars("ok")).statusCode()).isEqualTo(200);
        }
        for (Thread writer : writers) {
            writer.join(10_000);
        }

        // Acme's object throws when it is used once closed: it never was.
        assertThat(acme.usedAfterClose).hasValue(0);
        assertThat(acme.reported).hasSize(20);
        assertThat(acme.started).allSatisfy(started -> assertThat(started.isClosed()).isTrue());
    }

}
