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
import software.amazon.smithy.java.http.api.HeaderName;
import software.amazon.smithy.java.http.api.HttpResponse;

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
        shapeValue.serialize(serializer);
        serializer.flush();

        int status = serializer.getResponseStatus();
        String method = operationBinding.httpTrait().getMethod();
        var builder = HttpResponse.create().setStatusCode(status);

        var eventStream = serializer.getEventStream();
        if (!canContainContent(status, method)) {
            // The body is dropped, so release what the output carried: close a payload stream, and fail an event
            // stream so its producer stops instead of waiting for an activation that won't happen.
            if (eventStream != null) {
                eventStream.closeWithError(new IllegalStateException(
                        "A " + method + " response with status " + status + " cannot contain content"));
            } else if (serializer.hasBody()) {
                var body = serializer.getBody();
                // On HEAD and 304 responses, Content-Length describes the representation (RFC 9110 Sections 9.3.2
                // and 15.4.5), so a payload the handler returned still provides it when none is modeled, as before.
                if (("HEAD".equals(method) || status == 304)
                        && body.hasKnownLength()
                        && !serializer.getHeaders().hasHeader(HeaderName.CONTENT_LENGTH)) {
                    serializer.setContentLength(body.contentLength());
                }
                body.close();
            }
            if (status < 200 || status == 204 || isSuccessfulConnect(status, method)) {
                // RFC 9110 Section 8.6: Content-Length is forbidden on 1xx, 204, and 2xx responses to CONNECT, even
                // if modeled. This takes precedence over 205 below.
                serializer.removeContentLength();
            } else if (status == 205) {
                // RFC 9110 Section 15.3.6: a 205 indicates its empty content with Content-Length: 0.
                serializer.setContentLength(0);
            }
            // On 304 and HEAD responses Content-Length describes the representation, so a modeled value stays.
        } else if (eventStream != null && operation.outputEventBuilderSupplier() != null) {
            ProtocolEventStreamWriter<SerializableStruct, SerializableStruct, Frame<?>> writer =
                    ProtocolEventStreamWriter.of(eventStream);
            writer.setEventEncoderFactory(eventEncoderFactory);
            writer.activate();
            builder.setBody(writer.toDataStream());
            serializer.setContentType(eventEncoderFactory.contentType());
        } else if (serializer.hasBody()) {
            builder.setBody(serializer.getBody());
        }

        return builder.setHeaders(serializer.getHeaders());
    }

    /**
     * Whether a response with this status, to a request with this method, can contain content. RFC 9110 forbids it
     * on 1xx (Section 15.2), 204 (15.3.5), 205 (15.3.6) and 304 (15.4.5) responses, on responses to HEAD (9.3.2),
     * and on 2xx responses to CONNECT (9.3.6).
     */
    static boolean canContainContent(int status, String method) {
        return status >= 200
                && status != 204
                && status != 205
                && status != 304
                && !"HEAD".equals(method)
                && !isSuccessfulConnect(status, method);
    }

    private static boolean isSuccessfulConnect(int status, String method) {
        return status >= 200 && status < 300 && "CONNECT".equals(method);
    }
}
