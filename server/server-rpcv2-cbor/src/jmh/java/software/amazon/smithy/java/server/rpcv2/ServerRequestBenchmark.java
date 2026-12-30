/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2;

import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarProperties;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesInput;
import smithy.protocoltests.rpcv2Cbor.model.SimpleScalarPropertiesOutput;
import smithy.protocoltests.rpcv2Cbor.service.RpcV2Protocol;
import software.amazon.smithy.java.cbor.Rpcv2CborCodec;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.metrics.MetricsGroup;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.metrics.MetricsWriter;
import software.amazon.smithy.java.metrics.PropertyKey;
import software.amazon.smithy.java.metrics.TimeKey;
import software.amazon.smithy.java.metrics.acmeshaped.AcmeWriter;
import software.amazon.smithy.java.metrics.acmeshaped.SummingAcmeMetrics;
import software.amazon.smithy.java.server.ConnectionInfo;
import software.amazon.smithy.java.server.OperationHandler;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerMetrics;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.ServerExchange;
import software.amazon.smithy.java.server.core.ServerPipeline;
import software.amazon.smithy.protocol.traits.Rpcv2CborTrait;

/**
 * One small rpcv2Cbor request through {@link ServerPipeline} with no network: what the server's metrics cost a
 * request. The handler returns an output built ahead of time.
 *
 * <pre>
 * ./gradlew :server:server-rpcv2-cbor:jmh -Pjmh.includes=ServerRequestBenchmark -Pjmh.profilers=gc -Pjmh.fork=3
 * </pre>
 *
 * <p>The numbers include the in-process exchange and the protocol, so they mean something only next to each
 * other: no sink against a sink, and one commit against another.
 */
@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class ServerRequestBenchmark {

    /**
     * {@code none}: no metrics sink. {@code noop}: a sink that does nothing. {@code accessLog}: a sink that reads
     * what an access log line is made of. {@code factory}: no sink, and a metrics factory whose writer writes
     * straight through to a Acme-shaped object that adds up what it is given.
     */
    @Param({"none", "noop", "accessLog", "factory"})
    public String sink;

    HttpRequest request;
    private ConnectionInfo peer;
    private String peerText;
    private final AccessLog accessLog = new AccessLog();

    private static final CountKey ITEMS = CountKey.of("ItemsOrdered");
    private static final MetricsGroup DEPENDENCY = MetricsGroup.of("Dependency");
    private static final TimeKey INVENTORY = TimeKey.of("InventoryTime");
    private static final PropertyKey TIER = PropertyKey.of("CustomerTier");

    /** The handler returns its output and touches nothing else. */
    private ServerPipeline pipeline;
    /** The handler reads the request id, as one that logs it or returns it does. */
    private ServerPipeline readsId;
    /** The handler closes a child record, whose sink reads the request's id, and then reads the id itself. */
    private ServerPipeline childReadsId;
    /** The handler writes three metrics of its own by key. */
    private ServerPipeline writesKeys;
    /** The same, with the three keys registered with the server. */
    private ServerPipeline writesRegisteredKeys;
    /** The plain handler, with three registered keys that nothing writes. */
    private ServerPipeline unusedRegisteredKeys;
    /** The handler times something. */
    private ServerPipeline timesSomething;
    /** The handler writes one count to a child of its own. */
    private ServerPipeline writesAChild;
    private ServerPipeline writesAGroupChild;
    private ServerPipeline startsAUnitOfWork;
    /** The handler gives a method of its own the request's metrics, and then a child of them. */
    private ServerPipeline writesToBoth;

    private final SummingAcmeMetrics.Factory acme = new SummingAcmeMetrics.Factory();
    OperationHandler<SimpleScalarPropertiesInput, SimpleScalarPropertiesOutput> writer;

    @Setup
    public void setup() throws UnknownHostException {
        var output = SimpleScalarPropertiesOutput.builder().stringValue("x").build();
        OperationHandler<SimpleScalarPropertiesInput, SimpleScalarPropertiesOutput> plain = (input, context) -> output;
        writer = (input, context) -> {
            var metrics = context.metrics();
            metrics.addCount(ITEMS, 3);
            metrics.addTimeNanos(INVENTORY, 1500);
            metrics.addProperty(TIER, "Gold");
            return output;
        };
        pipeline = pipeline(plain, false);
        readsId = pipeline((input, context) -> {
            accessLog.checksum += context.requestId().length();
            return output;
        }, false);
        childReadsId = pipeline((input, context) -> {
            context.metrics().newUnitOfWork().close();
            accessLog.checksum += context.requestId().length();
            return output;
        }, false);
        writesKeys = pipeline(writer, false);
        writesRegisteredKeys = pipeline(writer, true);
        unusedRegisteredKeys = pipeline(plain, true);
        timesSomething = pipeline((input, context) -> {
            try (var timer = context.metrics().startTimer(INVENTORY)) {
                return output;
            }
        }, false);
        writesAChild = pipeline((input, context) -> {
            try (var child = context.metrics().newChild()) {
                child.addCount(ITEMS, 1);
            }
            return output;
        }, false);
        writesAGroupChild = pipeline((input, context) -> {
            try (var child = context.metrics().newChild(DEPENDENCY)) {
                child.addCount(ITEMS, 1);
            }
            return output;
        }, false);
        startsAUnitOfWork = pipeline((input, context) -> {
            try (var unit = context.metrics().newUnitOfWork()) {
                unit.addCount(ITEMS, 1);
            }
            return output;
        }, false);

        writesToBoth = pipeline((input, context) -> {
            writeKeys(context.metrics());
            try (var child = context.metrics().newChild()) {
                writeKeys(child);
            }
            return output;
        }, false);

        ByteBuffer body = Rpcv2CborCodec.builder()
                .build()
                .serialize(SimpleScalarPropertiesInput.builder().stringValue("x").build());
        request = HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("http://localhost/service/RpcV2Protocol/operation/SimpleScalarProperties"))
                .setHeaders(HttpHeaders.of(Map.of(
                        "smithy-protocol",
                        List.of("rpc-v2-cbor"),
                        "content-type",
                        List.of("application/cbor"))))
                .setBody(DataStream.ofByteBuffer(body, "application/cbor"))
                .toUnmodifiable();

        var remote = new InetSocketAddress(InetAddress.getByAddress(new byte[] {10, 0, 12, 34}), 51234);
        var local = new InetSocketAddress(InetAddress.getByAddress(new byte[] {10, 0, 0, 1}), 8080);
        peerText = ServerExchange.addressText(remote);
        peer = new ConnectionInfo() {
            @Override
            public SocketAddress remoteAddress() {
                return remote;
            }

            @Override
            public SocketAddress localAddress() {
                return local;
            }
        };
    }

    private static void writeKeys(MetricsWriter metrics) {
        metrics.addCount(ITEMS, 3);
        metrics.addTimeNanos(INVENTORY, 1500);
        metrics.addProperty(TIER, "Gold");
    }

    private ServerPipeline pipeline(
            OperationHandler<SimpleScalarPropertiesInput, SimpleScalarPropertiesOutput> handler,
            boolean registerKeys
    ) {
        return pipeline(handler, registerKeys, sink);
    }

    ServerPipeline pipeline(
            OperationHandler<SimpleScalarPropertiesInput, SimpleScalarPropertiesOutput> handler,
            boolean registerKeys,
            String sink
    ) {
        var implementation = (RpcV2Protocol) Proxy.newProxyInstance(
                RpcV2Protocol.class.getClassLoader(),
                new Class<?>[] {RpcV2Protocol.class},
                (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                });
        var generated = RpcV2Protocol.create(implementation);
        var service = Service.builder(generated.schema(), generated.typeRegistry(), generated.schemaIndex())
                .protocols(Rpcv2CborTrait.ID)
                .operation(SimpleScalarProperties.instance(), handler)
                .build();
        var builder = Server.builder().addService(service);
        switch (sink) {
            case "none" -> {
            }
            case "noop" -> builder.addMetricsSink(record -> {});
            case "accessLog" -> builder.addMetricsSink(accessLog);
            case "factory" -> builder.metricsFactory(AcmeWriter.factory(acme));
            default -> throw new IllegalArgumentException(sink);
        }
        if (registerKeys) {
            builder.addMetricKeys(ITEMS, INVENTORY, TIER);
        }
        return ServerPipeline.create(builder.toConfig());
    }

    /** Over {@link InProcessExchange}, which has no peer. */
    @Benchmark
    public HttpResponse inProcess() {
        return InProcessExchange.call(pipeline, request);
    }

    /**
     * Over an exchange that has a peer address, as a network engine's has. Like the HTTP engine, it makes the
     * address's text once for the connection, not for every request.
     */
    @Benchmark
    public HttpResponse withPeerAddress() {
        var exchange = new PeerExchange(new InProcessExchange(request), peer, peerText);
        pipeline.handle(exchange);
        return exchange.delegate.response();
    }

    @Benchmark
    public HttpResponse handlerReadsId() {
        return InProcessExchange.call(readsId, request);
    }

    @Benchmark
    public HttpResponse childThenHandlerReadId() {
        return InProcessExchange.call(childReadsId, request);
    }

    @Benchmark
    public HttpResponse handlerWritesKeys() {
        return InProcessExchange.call(writesKeys, request);
    }

    @Benchmark
    public HttpResponse handlerWritesRegisteredKeys() {
        return InProcessExchange.call(writesRegisteredKeys, request);
    }

    @Benchmark
    public HttpResponse registeredKeysNotWritten() {
        return InProcessExchange.call(unusedRegisteredKeys, request);
    }

    @Benchmark
    public HttpResponse handlerTimesSomething() {
        return InProcessExchange.call(timesSomething, request);
    }

    @Benchmark
    public HttpResponse handlerWritesAChild() {
        return InProcessExchange.call(writesAChild, request);
    }

    /** One method writes three metrics by key to the request's metrics and then to a child: it sees both classes. */
    @Benchmark
    public HttpResponse handlerWritesKeysToTheRecordAndAChild() {
        return InProcessExchange.call(writesToBoth, request);
    }

    /** The child writes to a group, which the request's record has to make room for. */
    @Benchmark
    public HttpResponse handlerWritesAGroupChild() {
        return InProcessExchange.call(writesAGroupChild, request);
    }

    /** A unit of work of its own, delivered on its own: what a child was before children wrote to their parent. */
    @Benchmark
    public HttpResponse handlerStartsAUnitOfWork() {
        return InProcessExchange.call(startsAUnitOfWork, request);
    }

    /**
     * A second server in the same JVM that keeps its metrics the other way, and that has served many requests
     * with the very handler {@link #handlerWritesKeysBesideAnotherKindOfServer} is measured with: a factory if
     * the measured server has a sink or nothing, a sink if it has a factory. The handler's calls on
     * {@code context.metrics()} have then seen both of the classes a server hands out.
     */
    @State(Scope.Thread)
    public static class Mixed {
        ServerPipeline measured;

        @Setup
        public void setup(ServerRequestBenchmark benchmark) {
            measured = benchmark.pipeline(benchmark.writer, false);
            String other = benchmark.sink.equals("factory") ? "noop" : "factory";
            ServerPipeline otherKind = benchmark.pipeline(benchmark.writer, false, other);
            for (int i = 0; i < 300_000; i++) {
                InProcessExchange.call(otherKind, benchmark.request);
                InProcessExchange.call(measured, benchmark.request);
            }
        }
    }

    /**
     * {@link #handlerWritesKeys}, in a JVM where the same handler has also served a server of the other kind,
     * which is then idle. For the two kinds serving turn about while they are measured, see
     * {@link ServerRequestMixBenchmark}.
     */
    @Benchmark
    public HttpResponse handlerWritesKeysBesideAnotherKindOfServer(Mixed mixed) {
        return InProcessExchange.call(mixed.measured, request);
    }

    /** Reads what an access log line needs and keeps it from being optimized away, without formatting a line. */
    private static final class AccessLog implements MetricsSink {
        long checksum;

        @Override
        public void accept(MetricsRecord record) {
            if (record.parent() != null) {
                // A unit of work started from a request: what a sink reads to tie it to its request.
                checksum += length(record.root().property(ServerMetrics.REQUEST_ID));
                return;
            }
            checksum += length(record.property(ServerMetrics.REMOTE_ADDRESS))
                    + length(record.property(ServerMetrics.HTTP_METHOD))
                    + length(record.property(ServerMetrics.PATH))
                    + length(record.property(ServerMetrics.OPERATION))
                    + length(record.property(ServerMetrics.STATUS_CODE))
                    + length(record.property(ServerMetrics.OUTCOME))
                    + record.timeNanos(ServerMetrics.TIME)
                    + length(record.property(ServerMetrics.REQUEST_ID));
        }

        private static int length(String value) {
            return value == null ? 0 : value.length();
        }
    }

    /** An in-process exchange on a connection that has addresses. */
    private static final class PeerExchange implements ServerExchange {
        private final InProcessExchange delegate;
        private final ConnectionInfo connection;
        private final String remoteAddressText;

        PeerExchange(InProcessExchange delegate, ConnectionInfo connection, String remoteAddressText) {
            this.delegate = delegate;
            this.connection = connection;
            this.remoteAddressText = remoteAddressText;
        }

        @Override
        public String remoteAddressText() {
            return remoteAddressText;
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
            return connection;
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
            delegate.respond(status, headers, body);
        }

        @Override
        public void respond(int status, HttpHeaders headers, DataStream body) {
            delegate.respond(status, headers, body);
        }

        @Override
        public boolean isCommitted() {
            return delegate.isCommitted();
        }
    }
}
