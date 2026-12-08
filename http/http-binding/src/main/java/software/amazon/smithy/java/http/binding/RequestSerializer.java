/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.binding;

import java.util.Objects;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableShape;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.Codec;
import software.amazon.smithy.java.core.serde.RuntimeCodegenMode;
import software.amazon.smithy.java.core.serde.event.EventEncoderFactory;
import software.amazon.smithy.java.core.serde.event.Frame;
import software.amazon.smithy.java.core.serde.event.ProtocolEventStreamWriter;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;

/**
 * Serializes an HTTP request from an input shape that uses HTTP binding traits.
 */
public final class RequestSerializer {

    private Codec payloadCodec;
    private ApiOperation<?, ?> operation;
    private String payloadMediaType;
    private SmithyUri endpoint;
    private SerializableShape shapeValue;
    private EventEncoderFactory<?> eventStreamEncodingFactory;
    private boolean omitEmptyPayload = false;
    private boolean allowEmptyStructPayload = false;
    private final RuntimeCodegenMode runtimeCodegen;

    RequestSerializer(RuntimeCodegenMode runtimeCodegen) {
        this.runtimeCodegen = runtimeCodegen;
    }

    /**
     * Schema of the operation to serialize.
     *
     * @param operation the operation
     * @return Returns the serializer.
     */
    public RequestSerializer operation(ApiOperation<?, ?> operation) {
        this.operation = operation;
        return this;
    }

    /**
     * Codec to use in the payload of requests.
     *
     * @param payloadCodec Payload codec.
     * @return Returns the serializer.
     */
    public RequestSerializer payloadCodec(Codec payloadCodec) {
        this.payloadCodec = payloadCodec;
        return this;
    }

    /**
     * Set the required media typed used in payloads serialized by the provided codec.
     *
     * @param payloadMediaType Media type to use in the payload.
     * @return the serializer.
     */
    public RequestSerializer payloadMediaType(String payloadMediaType) {
        this.payloadMediaType = payloadMediaType;
        return this;
    }

    /**
     * Set the endpoint of the request.
     *
     * @param endpoint Request endpoint.
     * @return Returns the serializer.
     */
    public RequestSerializer endpoint(SmithyUri endpoint) {
        this.endpoint = endpoint;
        return this;
    }

    /**
     * Set the value of the request shape.
     *
     * @param shapeValue Request shape value to serialize.
     * @return Returns the serializer.
     */
    public RequestSerializer shapeValue(SerializableShape shapeValue) {
        this.shapeValue = shapeValue;
        return this;
    }

    /**
     * Enables event streaming support.
     *
     * @param eventStreamEncodingFactory a factory for event stream encoding.
     * @return Returns the serializer.
     */
    public <F extends Frame<?>> RequestSerializer eventEncoderFactory(
            EventEncoderFactory<F> eventStreamEncodingFactory
    ) {
        this.eventStreamEncodingFactory = eventStreamEncodingFactory;
        return this;
    }

    /**
     * Set to true to not serialize any payload when no members are part of the body or bound to the payload.
     *
     * @param omitEmptyPayload True to omit an empty payload.
     * @return the serializer.
     */
    public RequestSerializer omitEmptyPayload(boolean omitEmptyPayload) {
        this.omitEmptyPayload = omitEmptyPayload;
        return this;
    }

    public RequestSerializer allowEmptyStructPayload(boolean allowEmptyStructPayload) {
        this.allowEmptyStructPayload = allowEmptyStructPayload;
        return this;
    }

    /**
     * Finishes setting up the serializer and creates an HTTP request.
     *
     * @return Returns the created request.
     */
    @SuppressWarnings("unchecked")
    public HttpRequest serializeRequest() {
        Objects.requireNonNull(shapeValue, "shapeValue is not set");
        Objects.requireNonNull(operation, "operation is not set");
        Objects.requireNonNull(payloadCodec, "payloadCodec is not set");
        Objects.requireNonNull(endpoint, "endpoint is not set");
        Objects.requireNonNull(payloadMediaType, "payloadMediaType is not set");

        var operationBinding = HttpBindingSchemaExtensions.operationBindingOf(operation.schema());
        var serializer = new HttpBindingSerializer(
                operationBinding,
                payloadCodec,
                payloadMediaType,
                false, // isResponse
                omitEmptyPayload,
                false,
                allowEmptyStructPayload,
                HeaderErrorSerializer.NONE,
                Context.empty(),
                runtimeCodegen);
        shapeValue.serialize(serializer);
        serializer.flush();

        var resolvedUri = endpoint.withConcatPath(serializer.getPath());

        if (serializer.hasQueryString()) {
            resolvedUri = resolvedUri.withQuery(serializer.getQueryString());
        }

        DataStream body = null;
        var eventStream = serializer.getEventStream();
        if (eventStream != null && operation.inputEventBuilderSupplier() != null) {
            ProtocolEventStreamWriter<SerializableStruct, SerializableStruct, Frame<?>> writer =
                    ProtocolEventStreamWriter.of(eventStream);
            writer.setEventEncoderFactory((EventEncoderFactory) eventStreamEncodingFactory);
            body = writer.toDataStream();
            serializer.setContentType(eventStreamEncodingFactory.contentType());
        } else if (serializer.hasBody()) {
            body = serializer.getBody();
            // A known length is authoritative; for a body of unknown length, a modeled Content-Length is kept or the
            // transport frames it.
            if (body.hasKnownLength()) {
                serializer.setContentLength(body.contentLength());
            }
        }

        // The serializer's headers go first, so setBody only adds what they lack: a streaming blob's own Content-Type
        // when none is modeled or set.
        var request = HttpRequest.create()
                .setMethod(operationBinding.httpTrait().getMethod())
                .setUri(resolvedUri)
                .setHeaders(serializer.getHeaders());
        return body == null ? request : request.setBody(body);
    }
}
