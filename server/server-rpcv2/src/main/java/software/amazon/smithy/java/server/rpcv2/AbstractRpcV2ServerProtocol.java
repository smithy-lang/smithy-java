/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import software.amazon.smithy.java.aws.events.AwsEventDecoderFactory;
import software.amazon.smithy.java.aws.events.AwsEventEncoderFactory;
import software.amazon.smithy.java.aws.events.AwsEventFrame;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.Codec;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.core.serde.event.EventStream;
import software.amazon.smithy.java.core.serde.event.EventStreamingException;
import software.amazon.smithy.java.core.serde.event.ProtocolEventStreamReader;
import software.amazon.smithy.java.core.serde.event.ProtocolEventStreamWriter;
import software.amazon.smithy.java.http.api.HeaderName;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.server.core.OperationPlan;
import software.amazon.smithy.java.server.core.ServerCall;
import software.amazon.smithy.java.server.core.ServerProtocol;
import software.amazon.smithy.utils.SmithyInternalApi;

/**
 * Shared base for RPC v2 server protocol implementations.
 *
 * <p>Subclasses provide the codec, media type and protocol id that distinguish the wire format (CBOR or JSON).
 * Claiming, routing, deserialization and serialization are handled here.
 *
 * <p>A request is claimed on its {@code smithy-protocol} header alone; one with the wrong method or an unknown
 * path is this protocol's to reject. Routing is one map lookup on the request path:
 * every path the protocol accepts for an operation is computed when the protocol is created.
 */
@SmithyInternalApi
public abstract class AbstractRpcV2ServerProtocol implements ServerProtocol {

    private static final String SMITHY_PROTOCOL_PREFIX = "rpc-v2-";
    // length of "application/"
    private static final int MEDIA_TYPE_PREFIX_LENGTH = 12;
    private static final String SERVICE_SEGMENT = "/service/";
    private static final String EVENT_STREAM_MEDIA_TYPE = "application/vnd.amazon.eventstream";

    private final String payloadMediaType;
    private final String smithyProtocolValue;
    private final HttpHeaders responseHeaders;
    private final HttpHeaders eventStreamHeaders;
    private final Map<String, OperationPlan<?, ?>> plansByPath;

    /**
     * @param plans the plans of the operations this protocol serves
     * @param payloadMediaType the media type for request and response payloads, such as "application/cbor"
     * @param allowFullyQualifiedService whether to accept fully qualified service names in the path
     */
    protected AbstractRpcV2ServerProtocol(
            List<OperationPlan<?, ?>> plans,
            String payloadMediaType,
            boolean allowFullyQualifiedService
    ) {
        this.payloadMediaType = payloadMediaType;
        this.smithyProtocolValue = SMITHY_PROTOCOL_PREFIX + payloadMediaType.substring(MEDIA_TYPE_PREFIX_LENGTH);
        this.responseHeaders = HttpHeaders.of(Map.of(
                "smithy-protocol",
                List.of(smithyProtocolValue),
                "content-type",
                List.of(payloadMediaType)));
        this.eventStreamHeaders = HttpHeaders.of(Map.of(
                "smithy-protocol",
                List.of(smithyProtocolValue),
                "content-type",
                List.of(EVENT_STREAM_MEDIA_TYPE)));
        Map<String, OperationPlan<?, ?>> byPath = new HashMap<>();
        for (var plan : plans) {
            var serviceId = plan.service().schema().id();
            var operation = plan.operation().name();
            register(byPath, SERVICE_SEGMENT + serviceId.getName() + "/operation/" + operation, plan);
            if (allowFullyQualifiedService) {
                register(byPath, SERVICE_SEGMENT + serviceId + "/operation/" + operation, plan);
            }
        }
        this.plansByPath = byPath;
    }

    private static void register(Map<String, OperationPlan<?, ?>> byPath, String path, OperationPlan<?, ?> plan) {
        var existing = byPath.putIfAbsent(path, plan);
        if (existing != null && existing != plan) {
            throw new IllegalStateException("Two operations are served at " + path + ": "
                    + existing.apiOperation().schema().id() + " and " + plan.apiOperation().schema().id());
        }
    }

    /** An error raised while writing events that is not one of the stream's modeled errors: no detail leaves. */
    private static EventStreamingException eventError(Throwable error) {
        return new EventStreamingException("InternalFailure", "Internal Server Error");
    }

    /** Returns the codec used for serialization and deserialization. */
    protected abstract Codec codec();

    @Override
    public final boolean claim(ServerCall call) {
        // The header alone decides: a request that carries it is never left for another protocol to claim.
        return smithyProtocolValue.equals(call.headers().firstValue(HeaderName.SMITHY_PROTOCOL));
    }

    @Override
    public final OperationPlan<?, ?> route(ServerCall call) {
        if (!"POST".equals(call.method())) {
            return null;
        }
        String path = call.path();
        var plan = plansByPath.get(path);
        if (plan == null) {
            // The path may carry a prefix before "/service/".
            int start = path.lastIndexOf(SERVICE_SEGMENT);
            if (start > 0) {
                plan = plansByPath.get(path.substring(start));
            }
        }
        return plan;
    }

    @Override
    public final <I extends SerializableStruct> I deserializeInput(OperationPlan<I, ?> plan, ServerCall call) {
        var operation = plan.apiOperation();
        if (operation.inputEventBuilderSupplier() != null) {
            // An event stream: the first event carries the rest of the input, and the stream member reads the
            // events that follow from the connection as the handler asks for them.
            if (!EVENT_STREAM_MEDIA_TYPE.equals(call.headers().contentType())) {
                throw new SerializationException("Invalid content type");
            }
            var body = DataStream.ofInputStream(call.bodyStream(), EVENT_STREAM_MEDIA_TYPE, -1);
            var reader = ProtocolEventStreamReader.<I, SerializableStruct, AwsEventFrame>newReader(
                    body,
                    AwsEventDecoderFactory.forInputStream(operation, codec(), frame -> frame)
                            .withMaxMessageBytes(call.maxEventBytes()),
                    true);
            try {
                return reader.readInitialEvent();
            } catch (SerializationException e) {
                throw e;
            } catch (RuntimeException e) {
                throw SerializationException.wrap(e);
            }
        }
        var body = call.body();
        if (body.hasRemaining() && !payloadMediaType.equals(call.headers().contentType())) {
            throw new SerializationException("Invalid content type");
        }
        // Without error correction, which is for clients: it would make up a value for a required member that the
        // caller left out, and the handler would be given that.
        try {
            return plan.apiOperation().inputBuilder().deserialize(codec().createDeserializer(body)).build();
        } catch (RuntimeException e) {
            throw SerializationException.wrap(e);
        }
    }

    @Override
    public final <O extends SerializableStruct> void serializeOutput(
            OperationPlan<?, O> plan,
            ServerCall call,
            O output
    ) {
        var operation = plan.apiOperation();
        if (operation.outputEventBuilderSupplier() != null) {
            // The output is the first event; the events the handler writes afterwards follow as it writes them.
            EventStream<?> stream = output.getMemberValue(operation.outputStreamMember());
            ProtocolEventStreamWriter<SerializableStruct, SerializableStruct, AwsEventFrame> writer =
                    ProtocolEventStreamWriter.of(stream);
            writer.setEventEncoderFactory(AwsEventEncoderFactory.forOutputStream(
                    operation,
                    codec(),
                    payloadMediaType,
                    true,
                    AbstractRpcV2ServerProtocol::eventError));
            writer.setInitialEvent(output);
            writer.sendFailuresAsEvents();
            // Encodes the first event and lets the handler's writes through.
            writer.activate();
            call.response(200, eventStreamHeaders, writer.toDataStream());
            return;
        }
        call.response(200, responseHeaders, codec(), output);
    }

    @Override
    public final void serializeError(OperationPlan<?, ?> plan, ServerCall call, ModeledException error) {
        // As a document, which says its type: that is how a client knows which error this is.
        call.response(
                ModeledException.getHttpStatusCode(error.schema()),
                responseHeaders,
                codec(),
                Document.of(error));
    }
}
