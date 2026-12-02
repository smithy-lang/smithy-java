/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.binding;

import java.util.Objects;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableShape;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.Codec;
import software.amazon.smithy.java.core.serde.RuntimeCodegenMode;
import software.amazon.smithy.java.core.serde.event.EventEncoderFactory;
import software.amazon.smithy.java.core.serde.event.Frame;
import software.amazon.smithy.java.core.serde.event.ProtocolEventStreamWriter;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.datastream.PooledDataStream;

/**
 * Serializes HTTP responses.
 */
public final class ResponseSerializer {

    private Codec payloadCodec;
    private String payloadMediaType;
    private ApiOperation<?, ?> operation;
    private SerializableShape shapeValue;
    private EventEncoderFactory<Frame<?>> eventEncoderFactory;
    private Schema errorSchema;
    private boolean omitEmptyPayload = false;
    private HeaderErrorSerializer headerErrorSerializer = HeaderErrorSerializer.AMZN_ERROR_HEADER;
    private Context context = Context.empty();
    private boolean leaseBody;
    private PooledDataStream leasedBody;
    private final RuntimeCodegenMode runtimeCodegen;

    ResponseSerializer(RuntimeCodegenMode runtimeCodegen) {
        this.runtimeCodegen = runtimeCodegen;
    }

    /**
     * Schema of the operation response to serialize.
     *
     * @param operation Operation schema.
     * @return Returns the serializer.
     */
    public ResponseSerializer operation(ApiOperation<?, ?> operation) {
        this.operation = operation;
        return this;
    }

    /**
     * Codec to use in the payload of the response.
     *
     * @param payloadCodec Payload codec.
     * @return Returns the serializer.
     */
    public ResponseSerializer payloadCodec(Codec payloadCodec) {
        this.payloadCodec = payloadCodec;
        return this;
    }

    /**
     * Set the required media typed used in payloads serialized by the provided codec.
     *
     * @param payloadMediaType Media type to use in the payload.
     * @return the serializer.
     */
    public ResponseSerializer payloadMediaType(String payloadMediaType) {
        this.payloadMediaType = payloadMediaType;
        return this;
    }

    /**
     * Set the value of the response shape.
     *
     * @param shapeValue Response shape value to serialize.
     * @return Returns the serializer.
     */
    public ResponseSerializer shapeValue(SerializableShape shapeValue) {
        this.shapeValue = shapeValue;
        return this;
    }

    /**
     * Enables event streaming support.
     *
     * @param encoderFactory the encoder factory for the protocol
     * @return Returns the serializer.
     */
    public ResponseSerializer eventEncoderFactory(
            EventEncoderFactory<Frame<?>> encoderFactory
    ) {
        this.eventEncoderFactory = encoderFactory;
        return this;
    }

    /**
     * Set to true to not serialize any payload when no members are part of the body or bound to the payload.
     *
     * @param omitEmptyPayload True to omit an empty payload.
     * @return the serializer.
     */
    public ResponseSerializer omitEmptyPayload(boolean omitEmptyPayload) {
        this.omitEmptyPayload = omitEmptyPayload;
        return this;
    }

    /**
     * Set the strategy for writing the error type discriminator header on error responses.
     *
     * <p>Defaults to {@link HeaderErrorSerializer#AMZN_ERROR_HEADER}.
     *
     * @param headerErrorSerializer Strategy for writing the error type header.
     * @return the serializer.
     */
    public ResponseSerializer headerErrorSerializer(HeaderErrorSerializer headerErrorSerializer) {
        this.headerErrorSerializer = headerErrorSerializer;
        return this;
    }

    /**
     * Set the context for the current request.
     *
     * @param context Request context.
     * @return the serializer.
     */
    public ResponseSerializer context(Context context) {
        this.context = context;
        return this;
    }

    /**
     * Set to true to let the body of the response be a
     * {@link software.amazon.smithy.java.io.datastream.PooledDataStream}, whose storage is the payload codec's
     * pooled buffer instead of a copy of it.
     *
     * <p>The caller then owns the stream that {@link #leasedBody()} returns after {@link #serializeResponse()}:
     * it must call {@code release()} on it once nothing reads it any more, and must not let it reach code that
     * can keep it. A response whose serialization fails releases its own body. A pooled stream that the
     * application supplied as a payload is not a leased body: it stays the application's. Defaults to false:
     * the body is an unpooled copy.
     *
     * @param leaseBody true to allow a pooled body.
     * @return the serializer.
     */
    public ResponseSerializer leaseBody(boolean leaseBody) {
        this.leaseBody = leaseBody;
        return this;
    }

    /**
     * The body of the response that {@link #serializeResponse()} last returned, if this serializer made it as a
     * pooled stream because {@link #leaseBody} allowed it. The caller owns it and must release it.
     *
     * @return the pooled body the caller must release, or null if the response has none.
     */
    public PooledDataStream leasedBody() {
        return leasedBody;
    }

    /**
     * Used to serialize an error instead of the response.
     *
     * @param errorSchema Schema of the error to serialize.
     * @return the serializer.
     */
    public ResponseSerializer errorSchema(Schema errorSchema) {
        this.errorSchema = errorSchema;
        return this;
    }

    /**
     * Finishes setting up the serializer and creates an HTTP response.
     *
     * @return Returns the created response.
     */
    public HttpResponse serializeResponse() {
        Objects.requireNonNull(shapeValue, "shapeValue is not set");
        Objects.requireNonNull(operation, "operation is not set");
        Objects.requireNonNull(payloadCodec, "payloadCodec is not set");
        Objects.requireNonNull(payloadMediaType, "payloadMediaType is not set");

        var isFailure = errorSchema != null;

        var operationBinding = HttpBindingSchemaExtensions.operationBindingOf(operation.schema());
        var serializer = new HttpBindingSerializer(
                operationBinding,
                payloadCodec,
                payloadMediaType,
                true, // isResponse
                omitEmptyPayload,
                isFailure,
                false,
                headerErrorSerializer,
                context,
                runtimeCodegen);
        if (leaseBody) {
            serializer.leaseResponseBody();
        }
        DataStream body = null;
        leasedBody = null;
        try {
            shapeValue.serialize(serializer);
            serializer.flush();

            var builder = HttpResponse.create().setStatusCode(serializer.getResponseStatus());

            var eventStream = serializer.getEventStream();
            if (eventStream != null && operation.outputEventBuilderSupplier() != null) {
                ProtocolEventStreamWriter<SerializableStruct, SerializableStruct, Frame<?>> writer =
                        ProtocolEventStreamWriter.of(eventStream);
                writer.setEventEncoderFactory(eventEncoderFactory);
                // A response is written by a service, which reports a failure to the peer as an event.
                writer.sendFailuresAsEvents();
                writer.activate();
                builder.setBody(writer.toDataStream());
                serializer.setContentType(eventEncoderFactory.contentType());
            } else if (serializer.hasBody()) {
                body = serializer.getBody();
                builder.setBody(body);
            }

            var response = builder.setHeaders(serializer.getHeaders());
            // A pooled body that the response does not carry has no owner but this method.
            serializer.releaseBodyUnless(body);
            var lease = serializer.leasedBody();
            leasedBody = lease == body ? lease : null;
            return response;
        } catch (Throwable t) {
            // The body is serialized before the headers are bound: nobody else can release it now.
            serializer.releaseBodyUnless(null);
            throw t;
        }
    }
}
