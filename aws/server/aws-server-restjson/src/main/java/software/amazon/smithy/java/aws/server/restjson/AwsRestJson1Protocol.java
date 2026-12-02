/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.server.restjson;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import software.amazon.smithy.aws.traits.protocols.RestJson1Trait;
import software.amazon.smithy.java.aws.events.AwsEventDecoderFactory;
import software.amazon.smithy.java.aws.events.AwsEventEncoderFactory;
import software.amazon.smithy.java.aws.server.restjson.router.UriMatcherMap;
import software.amazon.smithy.java.aws.server.restjson.router.UriMatcherMapBuilder;
import software.amazon.smithy.java.aws.server.restjson.router.UriPattern;
import software.amazon.smithy.java.aws.server.restjson.router.UriTreeMatcherMap;
import software.amazon.smithy.java.aws.server.restjson.router.ValuedMatch;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.java.core.serde.Codec;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.core.serde.event.EventEncoderFactory;
import software.amazon.smithy.java.core.serde.event.EventStreamingException;
import software.amazon.smithy.java.core.serde.event.Frame;
import software.amazon.smithy.java.http.api.HeaderName;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.binding.HttpBinding;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.datastream.PooledDataStream;
import software.amazon.smithy.java.io.uri.URLEncoding;
import software.amazon.smithy.java.json.JsonCodec;
import software.amazon.smithy.java.server.core.OperationPlan;
import software.amazon.smithy.java.server.core.ServerCall;
import software.amazon.smithy.java.server.core.ServerProtocol;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Server protocol implementation for {@code aws.protocols#restJson1}.
 *
 * <p>restJson1 has no marker in the request, so a request is claimed when its method and URI match an operation.
 * The match is kept on the call and gives the operation and its label values.
 */
final class AwsRestJson1Protocol implements ServerProtocol {

    private static final String MEDIA_TYPE = "application/json";
    private static final ByteBuffer EMPTY = ByteBuffer.allocate(0).asReadOnlyBuffer();

    private final Codec codec;
    private final Map<String, UriMatcherMap<OperationPlan<?, ?>>> matchersByMethod;
    private final HttpBinding httpBinding = new HttpBinding();

    AwsRestJson1Protocol(List<OperationPlan<?, ?>> plans) {
        var builders = new HashMap<String, UriMatcherMapBuilder<OperationPlan<?, ?>>>();
        for (var plan : plans) {
            // Only operations with an HTTP trait can be served.
            var httpTrait = plan.apiOperation().schema().getTrait(TraitKey.HTTP_TRAIT);
            if (httpTrait == null) {
                continue;
            }
            // The label names never change, so resolve them once.
            var labels = httpTrait.getUri().getLabels();
            String[] labelNames = new String[labels.size()];
            for (int i = 0; i < labelNames.length; i++) {
                labelNames[i] = labels.get(i).getContent();
            }
            plan.attach(labelNames);
            builders.computeIfAbsent(httpTrait.getMethod(), k -> UriTreeMatcherMap.builder())
                    .add(UriPattern.forSpecificityRouting(httpTrait.getUri().toString()), plan);
        }
        var matchers = new HashMap<String, UriMatcherMap<OperationPlan<?, ?>>>();
        for (var entry : builders.entrySet()) {
            matchers.put(entry.getKey(), entry.getValue().build());
        }
        this.matchersByMethod = matchers;
        this.codec = JsonCodec.builder()
                .useJsonName(true)
                .useTimestampFormat(true)
                .build();
    }

    @Override
    public ShapeId id() {
        return RestJson1Trait.ID;
    }

    // The binding serializer is typed for frames in general; the frames here are AWS event stream frames.
    @SuppressWarnings("unchecked")
    private EventEncoderFactory<Frame<?>> eventEncoderFactory(OperationPlan<?, ?> plan) {
        return (EventEncoderFactory<Frame<?>>) (EventEncoderFactory<?>) AwsEventEncoderFactory.forOutputStream(
                plan.apiOperation(),
                codec,
                MEDIA_TYPE,
                AwsRestJson1Protocol::eventError);
    }

    /** An error raised while writing events that is not one of the stream's modeled errors: no detail leaves. */
    private static EventStreamingException eventError(Throwable error) {
        return new EventStreamingException("InternalFailure", "Internal Server Error");
    }

    @Override
    public boolean claim(ServerCall call) {
        var matcher = matchersByMethod.get(call.method());
        if (matcher == null) {
            return false;
        }
        String uri = call.path();
        String rawQuery = call.rawQuery();
        if (rawQuery != null) {
            uri = uri + '?' + rawQuery;
        }
        var match = matcher.match(uri);
        if (match == null) {
            return false;
        }
        call.routeState(match);
        return true;
    }

    @Override
    public OperationPlan<?, ?> route(ServerCall call) {
        ValuedMatch<OperationPlan<?, ?>> match = call.routeState();
        return match.getValue();
    }

    @Override
    public <I extends SerializableStruct> I deserializeInput(OperationPlan<I, ?> plan, ServerCall call) {
        ValuedMatch<OperationPlan<?, ?>> match = call.routeState();
        String[] labelNames = plan.attachment();
        Map<String, String> labelValues = labelNames.length == 0 ? Map.of() : new HashMap<>();
        for (String label : labelNames) {
            var values = match.getLabelValues(label);
            if (values != null) {
                labelValues.put(label, URLEncoding.urlDecode(values.get(0)));
            }
        }
        HttpHeaders headers = call.headers();
        String contentType = headers.contentType();
        var operation = plan.apiOperation();
        boolean events = operation.inputEventBuilderSupplier() != null;
        DataStream body;
        if (events) {
            // Events are read from the connection as the handler asks for them. Nothing is read ahead: the next
            // event may not be sent until the peer has seen a response to the last.
            body = DataStream.ofInputStream(call.bodyStream(), contentType, -1);
        } else if (plan.streamingInput()) {
            body = call.streamingBody(contentType);
        } else {
            body = DataStream.ofByteBuffer(call.body(), contentType);
        }
        var builder = operation.inputBuilder();
        try {
            var deserializer = httpBinding.requestDeserializer()
                    .inputShapeBuilder(builder)
                    .pathLabelValues(labelValues)
                    .request(headers, call.rawQuery(), body)
                    .payloadCodec(codec)
                    .payloadMediaType(MEDIA_TYPE);
            if (events) {
                deserializer.eventDecoderFactory(AwsEventDecoderFactory.forInputStream(operation, codec, f -> f)
                        .withMaxMessageBytes(call.maxEventBytes()));
            }
            deserializer.deserialize();
            return builder.build();
        } catch (RuntimeException e) {
            throw SerializationException.wrap(e);
        }
    }

    @Override
    public <O extends SerializableStruct> void serializeOutput(OperationPlan<?, O> plan, ServerCall call, O output) {
        serialize(plan, call, output, false);
    }

    @Override
    public void serializeError(OperationPlan<?, ?> plan, ServerCall call, ModeledException error) {
        if (plan == null) {
            // Not reachable today: claiming a request routes it. Kept so the protocol can render without a plan.
            call.response(
                    ModeledException.getHttpStatusCode(error.schema()),
                    HttpHeaders.of(Map.of("content-type", List.of(MEDIA_TYPE))),
                    codec.serialize(error));
            return;
        }
        serialize(plan, call, error, true);
    }

    private void serialize(OperationPlan<?, ?> plan, ServerCall call, SerializableStruct value, boolean isError) {
        var serializer = httpBinding.responseSerializer()
                .operation(plan.apiOperation())
                .payloadCodec(codec)
                .payloadMediaType(MEDIA_TYPE)
                .shapeValue(value);
        if (isError) {
            serializer.errorSchema(value.schema());
        } else if (plan.apiOperation().outputEventBuilderSupplier() != null) {
            serializer.eventEncoderFactory(eventEncoderFactory(plan));
        }
        // A structure body may stay in the codec's pooled buffer when the call can own it.
        if (call.leasesResponse()) {
            serializer.leaseBody(true);
        }
        var response = serializer.serializeResponse();
        var headers = response.headers();
        var body = response.body();
        if (body == null) {
            call.response(response.statusCode(), headers, EMPTY);
            return;
        }
        // Only a body the serializer made as a lease is the call's to release. A pooled stream that the
        // application returned as a payload stays the application's and is read like any other stream.
        PooledDataStream lease = serializer.leasedBody();
        if (lease != null) {
            try {
                if (body.contentType() != null && !headers.hasHeader(HeaderName.CONTENT_TYPE)) {
                    var withType = headers.toModifiable();
                    withType.setHeader(HeaderName.CONTENT_TYPE, body.contentType());
                    headers = withType;
                }
            } catch (Throwable t) {
                // Not the call's yet: nobody else would give it back.
                lease.release();
                throw t;
            }
            call.leasedResponse(response.statusCode(), headers, lease);
            return;
        }
        if (body.contentType() != null && !headers.hasHeader(HeaderName.CONTENT_TYPE)) {
            var withType = headers.toModifiable();
            withType.setHeader(HeaderName.CONTENT_TYPE, body.contentType());
            headers = withType;
        }
        if (body.hasKnownLength() && body.isReplayable()) {
            call.response(response.statusCode(), headers, body.asByteBuffer());
        } else {
            call.response(response.statusCode(), headers, body);
        }
    }
}
