/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.server.restjson;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aws.protocoltests.restjson.model.DuplexStream;
import aws.protocoltests.restjson.model.DuplexStreamInput;
import aws.protocoltests.restjson.model.DuplexStreamOutput;
import aws.protocoltests.restjson.model.DuplexStreamWithInitialMessages;
import aws.protocoltests.restjson.model.DuplexStreamWithInitialMessagesInput;
import aws.protocoltests.restjson.model.DuplexStreamWithInitialMessagesOutput;
import aws.protocoltests.restjson.model.StringPayloadEvent;
import aws.protocoltests.restjson.service.RestJson;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.smithy.aws.traits.protocols.RestJson1Trait;
import software.amazon.smithy.java.aws.client.restjson.RestJsonClientProtocol;
import software.amazon.smithy.java.client.core.ClientProtocol;
import software.amazon.smithy.java.client.rpcv2.RpcV2CborProtocol;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.java.core.serde.event.EventStream;
import software.amazon.smithy.java.core.serde.event.EventStreamingException;
import software.amazon.smithy.java.core.serde.event.ProtocolEventStreamWriter;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.http.client.connection.HttpVersionPolicy;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.metrics.Metric;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.server.OperationHandler;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerMetrics;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.ServerPipeline;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.protocol.traits.Rpcv2CborTrait;

/**
 * Event streams in both directions, over restJson1 and rpcv2Cbor, with the client protocol implementations as the
 * peer: through the in-process transport, and over real connections with HTTP/2 (both directions at once) and
 * HTTP/1.1 (request, then response).
 */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class EventStreamTest {

    private static final ShapeId SERVICE_ID = ShapeId.from("aws.protocoltests.restjson#RestJson");
    private static SSLContext serverTls;
    private static SSLContext clientTls;

    @BeforeAll
    static void createCertificate(@TempDir Path dir) throws Exception {
        Path store = dir.resolve("server.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        var process = new ProcessBuilder(
                keytool,
                "-genkeypair",
                "-alias",
                "server",
                "-keyalg",
                "EC",
                "-groupname",
                "secp256r1",
                "-dname",
                "CN=localhost",
                "-ext",
                "SAN=dns:localhost,ip:127.0.0.1",
                "-validity",
                "2",
                "-storetype",
                "PKCS12",
                "-keystore",
                store.toString(),
                "-storepass",
                "changeit",
                "-keypass",
                "changeit").redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        assertThat(process.waitFor()).isZero();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            keys.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keys, "changeit".toCharArray());
        serverTls = SSLContext.getInstance("TLS");
        serverTls.init(factory.getKeyManagers(), null, null);
        clientTls = SSLContext.getInstance("TLS");
        clientTls.init(null, new TrustManager[] {new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }}, null);
    }

    private static aws.protocoltests.restjson.model.EventStream text(String value) {
        return new aws.protocoltests.restjson.model.EventStream.StringPayloadMember(
                StringPayloadEvent.builder().payload(value).build());
    }

    private static String text(aws.protocoltests.restjson.model.EventStream event) {
        return ((aws.protocoltests.restjson.model.EventStream.StringPayloadMember) event).stringPayload().getPayload();
    }

    /** Answers every event it reads with the same text in upper case, and ends when the input ends. */
    private static EventStream<aws.protocoltests.restjson.model.EventStream> shout(
            EventStream<aws.protocoltests.restjson.model.EventStream> input
    ) {
        EventStream<aws.protocoltests.restjson.model.EventStream> output = EventStream.newWriter();
        // The handler returns at once; the conversation continues on this thread.
        Thread.startVirtualThread(() -> {
            var writer = output.asWriter();
            try {
                for (var event : input.asReader()) {
                    if (text(event).equals("fail")) {
                        throw new IllegalStateException("a detail that must not leave the server");
                    }
                    writer.write(text(text(event).toUpperCase()));
                }
                writer.close();
            } catch (RuntimeException e) {
                // Ends the response with an error event instead of leaving the peer waiting.
                writer.closeWithError(e);
            }
        });
        return output;
    }

    private static final OperationHandler<DuplexStreamInput, DuplexStreamOutput> DUPLEX =
            (input, context) -> DuplexStreamOutput.builder().stream(shout(input.getStream())).build();

    private static final OperationHandler<DuplexStreamWithInitialMessagesInput,
            DuplexStreamWithInitialMessagesOutput> DUPLEX_WITH_INITIAL =
                    (input, context) -> DuplexStreamWithInitialMessagesOutput.builder()
                            .initialResponseMember("re: " + input.getInitialRequestMember())
                            .stream(shout(input.getStream()))
                            .build();

    private static Service service(ShapeId protocol) {
        var generated = RestJson.create((RestJson) Proxy.newProxyInstance(
                RestJson.class.getClassLoader(),
                new Class<?>[] {RestJson.class},
                (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                }));
        return Service.builder(generated.schema(), generated.typeRegistry(), generated.schemaIndex())
                .protocols(protocol)
                .operation(DuplexStream.instance(), DUPLEX)
                .operation(DuplexStreamWithInitialMessages.instance(), DUPLEX_WITH_INITIAL)
                .build();
    }

    /** One call's client side: the stream the client writes its events to and the request built from it. */
    private record Call<O extends SerializableStruct>(
            ClientProtocol<HttpRequest, HttpResponse> protocol,
            ApiOperation<?, O> operation,
            HttpRequest request) {
        O output(HttpResponse response) {
            return protocol.deserializeResponse(
                    operation,
                    Context.create(),
                    TypeRegistry.empty(),
                    request,
                    response);
        }
    }

    private static <I extends SerializableStruct, O extends SerializableStruct> Call<O> call(
            ClientProtocol<HttpRequest, HttpResponse> protocol,
            ApiOperation<I, O> operation,
            I input,
            String endpoint
    ) {
        var request = protocol.createRequest(operation, input, Context.create(), SmithyUri.of(endpoint));
        // The client pipeline does this once the request is signed; nothing is signed here.
        ProtocolEventStreamWriter.of((EventStream<?>) input.getMemberValue(operation.inputStreamMember())).activate();
        return new Call<>(protocol, operation, request);
    }

    /** Sends events and reads the replies one at a time, so each reply is to the event just sent. */
    private static void converse(
            EventStream<aws.protocoltests.restjson.model.EventStream> toServer,
            EventStream<aws.protocoltests.restjson.model.EventStream> fromServer
    ) {
        var writer = toServer.asWriter();
        var reader = fromServer.asReader();
        for (String word : List.of("one", "two", "three")) {
            writer.write(text(word));
            assertThat(text(reader.read())).isEqualTo(word.toUpperCase());
        }
        writer.close();
        assertThat(reader.read()).isNull();
    }

    @Test
    void restJsonEventStreamsInProcess() {
        var pipeline = ServerPipeline.create(
                Server.builder().addService(service(RestJson1Trait.ID)).disableAuthentication().toConfig());
        EventStream<aws.protocoltests.restjson.model.EventStream> toServer = EventStream.newWriter();
        var call = call(
                new RestJsonClientProtocol(SERVICE_ID),
                DuplexStream.instance(),
                DuplexStreamInput.builder().stream(toServer).build(),
                "http://localhost");
        var response = InProcessExchange.call(pipeline, call.request());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().contentType()).isEqualTo("application/vnd.amazon.eventstream");
        converse(toServer, call.output(response).getStream());
    }

    @Test
    void rpcV2CborEventStreamsWithInitialMessagesInProcess() {
        var pipeline = ServerPipeline.create(
                Server.builder().addService(service(Rpcv2CborTrait.ID)).disableAuthentication().toConfig());
        EventStream<aws.protocoltests.restjson.model.EventStream> toServer = EventStream.newWriter();
        var call = call(
                new RpcV2CborProtocol(SERVICE_ID),
                DuplexStreamWithInitialMessages.instance(),
                DuplexStreamWithInitialMessagesInput.builder().initialRequestMember("hello").stream(toServer).build(),
                "http://localhost");
        var response = InProcessExchange.call(pipeline, call.request());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("smithy-protocol")).isEqualTo("rpc-v2-cbor");
        var output = call.output(response);
        // The input's own members arrive in the first event, and so do the output's.
        assertThat(output.getInitialResponseMember()).isEqualTo("re: hello");
        converse(toServer, output.getStream());
    }

    @Test
    void aFailureWhileWritingEventsReachesThePeerAsAnErrorEvent() {
        var pipeline = ServerPipeline.create(
                Server.builder().addService(service(RestJson1Trait.ID)).disableAuthentication().toConfig());
        EventStream<aws.protocoltests.restjson.model.EventStream> toServer = EventStream.newWriter();
        var call = call(
                new RestJsonClientProtocol(SERVICE_ID),
                DuplexStream.instance(),
                DuplexStreamInput.builder().stream(toServer).build(),
                "http://localhost");
        var response = InProcessExchange.call(pipeline, call.request());
        var writer = toServer.asWriter();
        var reader = call.output(response).getStream().asReader();
        writer.write(text("one"));
        assertThat(text(reader.read())).isEqualTo("ONE");
        writer.write(text("fail"));
        // The stream ends with an event that says it failed, and nothing of why.
        assertThatThrownBy(reader::read)
                .isInstanceOf(EventStreamingException.class)
                .hasMessageContaining("Internal Server Error")
                .hasMessageNotContaining("detail");
        writer.close();
    }

    private static HttpResponse send(HttpClient client, HttpRequest request, URI base) throws Exception {
        var builder = java.net.http.HttpRequest.newBuilder(base.resolve(request.uri().getPath()))
                .method(
                        request.method(),
                        java.net.http.HttpRequest.BodyPublishers.ofInputStream(() -> request.body().asInputStream()));
        request.headers().forEachEntry((name, value) -> {
            if (!name.equals("content-length") && !name.equals("host")) {
                builder.header(name, value);
            }
        });
        // Returns when the response head has arrived; the body is read as the events come.
        var response = client.send(builder.build(), java.net.http.HttpResponse.BodyHandlers.ofInputStream());
        return HttpResponse.of(
                response.version() == HttpClient.Version.HTTP_2 ? HttpVersion.HTTP_2 : HttpVersion.HTTP_1_1,
                response.statusCode(),
                HttpHeaders.of(response.headers().map()),
                DataStream.ofInputStream(response.body(), response.headers().firstValue("content-type").orElse(null)));
    }

    @Test
    void eventStreamsInBothDirectionsAtOnceOverHttp2() throws Exception {
        var server = Server.builder()
                .engine("smithy")
                .addService(service(RestJson1Trait.ID))
                .disableAuthentication()
                .tls(serverTls)
                .listen(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
                .build();
        server.start();
        // The native client writes the request body while it reads the response; the JDK's client does not read
        // a response until its request has been sent in full.
        try (var client = software.amazon.smithy.java.http.client.HttpClient.builder()
                .sslContext(clientTls)
                .httpVersionPolicy(HttpVersionPolicy.ENFORCE_HTTP_2)
                .build()) {
            String base = "https://localhost:" + server.localAddresses().get(0).getPort();
            EventStream<aws.protocoltests.restjson.model.EventStream> toServer = EventStream.newWriter();
            var call = call(
                    new RestJsonClientProtocol(SERVICE_ID),
                    DuplexStream.instance(),
                    DuplexStreamInput.builder().stream(toServer).build(),
                    base);
            var response = client.send(call.request());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.httpVersion()).isEqualTo(HttpVersion.HTTP_2);
            // Each reply is read before the next event is sent: the two directions are open together.
            converse(toServer, call.output(response).getStream());
        } finally {
            server.shutdown().get(20, TimeUnit.SECONDS);
        }
    }

    @Test
    void theMetricsRecordOfAnEventStreamClosesWhenTheStreamEndsOverHttp2() throws Exception {
        var delivered = new LinkedBlockingQueue<MetricsRecord>();
        // Like DUPLEX, and the thread that writes the events also counts them in the request's record.
        OperationHandler<DuplexStreamInput, DuplexStreamOutput> counting = (input, context) -> {
            EventStream<aws.protocoltests.restjson.model.EventStream> output = EventStream.newWriter();
            var metrics = context.metrics();
            Thread.startVirtualThread(() -> {
                try (var writer = output.asWriter()) {
                    for (var event : input.getStream().asReader()) {
                        metrics.addCount("EventsAnswered", 1);
                        writer.write(text(text(event).toUpperCase()));
                    }
                }
            });
            return DuplexStreamOutput.builder().stream(output).build();
        };
        var generated = service(RestJson1Trait.ID);
        var service = Service.builder(generated.schema(), generated.typeRegistry(), generated.schemaIndex())
                .protocols(RestJson1Trait.ID)
                .operation(DuplexStream.instance(), counting)
                .build();
        var server = Server.builder()
                .engine("smithy")
                .addService(service)
                .disableAuthentication()
                .addMetricsSink(delivered::add)
                .tls(serverTls)
                .listen(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
                .build();
        server.start();
        try (var client = software.amazon.smithy.java.http.client.HttpClient.builder()
                .sslContext(clientTls)
                .httpVersionPolicy(HttpVersionPolicy.ENFORCE_HTTP_2)
                .build()) {
            String base = "https://localhost:" + server.localAddresses().get(0).getPort();
            EventStream<aws.protocoltests.restjson.model.EventStream> toServer = EventStream.newWriter();
            var call = call(
                    new RestJsonClientProtocol(SERVICE_ID),
                    DuplexStream.instance(),
                    DuplexStreamInput.builder().stream(toServer).build(),
                    base);
            var response = client.send(call.request());
            var writer = toServer.asWriter();
            var reader = call.output(response).getStream().asReader();
            for (String word : List.of("one", "two", "three")) {
                writer.write(text(word));
                assertThat(text(reader.read())).isEqualTo(word.toUpperCase());
                // The handler returned before the first event; the response is not over, so neither is the record.
                assertThat(delivered).isEmpty();
            }
            writer.close();
            assertThat(reader.read()).isNull();

            var record = delivered.poll(10, TimeUnit.SECONDS);
            assertThat(record).isNotNull();
            assertThat(record.isOpen()).isFalse();
            assertThat(record.find(Metric.Count.class, "EventsAnswered"))
                    .isEqualTo(new Metric.Count("EventsAnswered", 3, 3, MetricUnit.ONE));
            assertThat(record.property(ServerMetrics.OPERATION)).isEqualTo("DuplexStream");
            assertThat(record.property(ServerMetrics.OUTCOME)).isEqualTo(ServerMetrics.OUTCOME_SUCCESS);
            assertThat(record.property(ServerMetrics.STATUS_CODE)).isEqualTo("200");
            assertThat(record.count(ServerMetrics.TRANSMIT_FAILURE)).isZero();
            assertThat(record.property(ServerMetrics.REMOTE_ADDRESS)).startsWith("127.0.0.1:");
            // The life of the stream is transmit time; the handler only started it.
            assertThat(record.time(ServerMetrics.TRANSMIT_TIME)).isGreaterThan(record.time(ServerMetrics.HANDLER_TIME));
            assertThat(record.find(Metric.Count.class, ServerMetrics.RESPONSE_BODY_BYTES)).isNull();
            assertThat(delivered).isEmpty();
        } finally {
            server.shutdown().get(20, TimeUnit.SECONDS);
        }
    }

    @Test
    void eventStreamsOverHttp1RequestThenResponse() throws Exception {
        var server = Server.builder()
                .engine("smithy")
                .addService(service(Rpcv2CborTrait.ID))
                .disableAuthentication()
                .listen(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
                .build();
        server.start();
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            URI base = URI.create("http://localhost:" + server.localAddresses().get(0).getPort());
            EventStream<aws.protocoltests.restjson.model.EventStream> toServer = EventStream.newWriter();
            var call = call(
                    new RpcV2CborProtocol(SERVICE_ID),
                    DuplexStreamWithInitialMessages.instance(),
                    DuplexStreamWithInitialMessagesInput.builder().initialRequestMember("hi").stream(toServer).build(),
                    base.toString());
            // An HTTP/1.1 client sends its whole request before it reads the response, so the events are
            // written first, on another thread, and the replies are read afterwards.
            var sender = Thread.startVirtualThread(() -> {
                try (var writer = toServer.asWriter()) {
                    for (String word : List.of("one", "two", "three")) {
                        writer.write(text(word));
                    }
                }
            });
            var response = send(client, call.request(), base);
            sender.join(Duration.ofSeconds(10));
            assertThat(response.statusCode()).isEqualTo(200);
            var output = call.output(response);
            assertThat(output.getInitialResponseMember()).isEqualTo("re: hi");
            var replies = new ArrayList<String>();
            for (var event : output.getStream().asReader()) {
                replies.add(text(event));
            }
            assertThat(replies).containsExactly("ONE", "TWO", "THREE");
        } finally {
            server.shutdown().get(20, TimeUnit.SECONDS);
        }
    }
}
