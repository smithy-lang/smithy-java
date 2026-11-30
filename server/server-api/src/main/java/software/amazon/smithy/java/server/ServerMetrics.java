/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

/**
 * The names of what the server writes into each request's
 * {@link software.amazon.smithy.java.metrics.MetricsRecord}. They are reserved for the server: a property an
 * application writes under one of them is overwritten when the request ends, and a count adds to the server's.
 *
 * <p>{@link #REQUEST_ID} is written when the request starts and {@link #SERVICE}, {@link #OPERATION} and
 * {@link #PROTOCOL} once it is routed, so that a child record delivered while the request runs can be matched to
 * it through {@code record.root()}. Everything else is written when the exchange has ended.
 */
public final class ServerMetrics {

    private ServerMetrics() {}

    // ---- properties

    /** The request id, as {@link RequestContext#requestId()}. */
    public static final String REQUEST_ID = "RequestId";

    /** The shape id of the service. Absent if the request was not routed. */
    public static final String SERVICE = "Service";

    /** The name of the operation, without its namespace. Absent if the request was not routed. */
    public static final String OPERATION = "Operation";

    /** The shape id of the protocol that claimed the request. Absent if none did. */
    public static final String PROTOCOL = "Protocol";

    /**
     * How the request ended, taken from the error's model ({@code @error}) and not from the status code: one of
     * {@link #OUTCOME_SUCCESS}, {@link #OUTCOME_CLIENT_ERROR}, {@link #OUTCOME_SERVER_FAULT} and
     * {@link #OUTCOME_FRAMEWORK_FAILURE}.
     */
    public static final String OUTCOME = "Outcome";

    public static final String OUTCOME_SUCCESS = "Success";

    /** A modeled error with {@code @error("client")}, or a framework error caused by the request. */
    public static final String OUTCOME_CLIENT_ERROR = "ClientError";

    /** A modeled error with {@code @error("server")}. */
    public static final String OUTCOME_SERVER_FAULT = "ServerFault";

    /** The server failed: an unmodeled exception, or the response could not be produced or sent. */
    public static final String OUTCOME_FRAMEWORK_FAILURE = "FrameworkFailure";

    /** The shape id of a modeled error, or the class name of any other. Absent if the request succeeded. */
    public static final String ERROR_TYPE = "ErrorType";

    /** The status code sent. Absent if no response was committed. */
    public static final String STATUS_CODE = "StatusCode";

    public static final String HTTP_METHOD = "HttpMethod";

    /** The request path, percent-encoded, without the query string. */
    public static final String PATH = "Path";

    /**
     * The peer's address in numeric form: {@code ip:port}, {@code [ip]:port} for IPv6. Absent if the transport has
     * none.
     */
    public static final String REMOTE_ADDRESS = "RemoteAddress";

    /**
     * Present, with the value {@code true}, only on a record the pipeline had to give up on: something failed
     * outside its error handling. Such a record has nothing of what is written at the end: no outcome, no status and
     * no times. It has the request id unless the request failed before it had one, and the service, operation and
     * protocol if the request was routed.
     */
    public static final String ABANDONED = "Abandoned";

    // ---- counts, each 0 or 1 and always present

    /** 1 if the outcome is a server fault or a framework failure. */
    public static final String FAULT = "Fault";

    /** 1 if the outcome is a client error. */
    public static final String ERROR = "Error";

    /** 1 if the outcome is a framework failure. */
    public static final String FAILURE = "Failure";

    /**
     * 1 if the response was not completely handed to the transport. Independent of the outcome: a client error
     * whose response could not be written is still a client error.
     */
    public static final String TRANSMIT_FAILURE = "TransmitFailure";

    // ---- counts in bytes

    /** The length the request declared for its body. Absent if it declared none. */
    public static final String REQUEST_BODY_BYTES = "RequestBodyBytes";

    /**
     * The size of the body prepared for the response. Absent for a streamed response. This is not bytes on the
     * wire: the transport sends none of it in answer to HEAD, or with a 204 or 304.
     */
    public static final String RESPONSE_BODY_BYTES = "ResponseBodyBytes";

    // ---- times. A phase is present if it was entered; a phase that failed runs up to its failure.

    /**
     * From the start of the exchange to the moment it was terminated. The phases below add up to it. It does not
     * include {@code readAfterExecution}, which runs afterwards; the record's own {@code duration()} does.
     */
    public static final String TIME = "Time";

    /** The hooks before routing, the protocol claim and routing. */
    public static final String ROUTING_TIME = "RoutingTime";

    /**
     * From the end of routing to the end of authentication: admission, {@code readAfterRouting}, authentication
     * and its hooks. A request refused by the concurrency limit ends here.
     */
    public static final String AUTHENTICATION_TIME = "AuthenticationTime";

    /** Deserialization and validation, with their hooks. */
    public static final String DESERIALIZATION_TIME = "DeserializationTime";

    /**
     * From the end of validation to the handler's return or failure: the hooks after validation, authorization,
     * the interceptors wrapped around the handler, and the handler.
     */
    public static final String HANDLER_TIME = "HandlerTime";

    /** The hooks after invocation and the serialization of the output or of the error. */
    public static final String SERIALIZATION_TIME = "SerializationTime";

    /**
     * The response hooks, handing the response to the transport, and ending the exchange. For a streamed response
     * this lasts as long as the stream.
     */
    public static final String TRANSMIT_TIME = "TransmitTime";
}
