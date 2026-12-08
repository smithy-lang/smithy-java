/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.PropertyKey;
import software.amazon.smithy.java.metrics.TimeKey;

/**
 * The keys of what the server writes for each request, to the request's
 * {@link software.amazon.smithy.java.metrics.MetricsRecord} or to the writer of the server's metrics factory. A
 * sink reads a record with them ({@code record.property(ServerMetrics.OPERATION)},
 * {@code record.timeNanos(ServerMetrics.TIME)}); the name of each, for a sink that works with names and for a
 * factory's writer, is its {@code name()}.
 *
 * <p>The names are reserved for the server.
 *
 * <p>In a record, a property an application writes under one of them is overwritten when the request ends, a
 * count or a time adds to the server's, and a count in another unit than the server's is refused with an
 * {@code IllegalArgumentException}. {@link #REQUEST_ID} is written when the request starts and {@link #SERVICE},
 * {@link #OPERATION} and {@link #PROTOCOL} once it is routed, so that a record the application started with
 * {@code newUnitOfWork()}, delivered while the request runs, can be matched to it through {@code record.root()}. Everything else is written when the exchange has
 * ended.
 *
 * <p>To a factory's writer the server writes each of them once, all when the request is over, after whatever the
 * application wrote; what becomes of a name written twice is then the rule of where the writer writes to.
 */
public final class ServerMetrics {

    private ServerMetrics() {}

    // ---- properties

    /** The request id, as {@link RequestContext#requestId()}. */
    public static final PropertyKey REQUEST_ID = PropertyKey.of("RequestId");

    /** The shape id of the service. Absent if the request was not routed. */
    public static final PropertyKey SERVICE = PropertyKey.of("Service");

    /** The name of the operation, without its namespace. Absent if the request was not routed. */
    public static final PropertyKey OPERATION = PropertyKey.of("Operation");

    /** The shape id of the protocol that claimed the request. Absent if none did. */
    public static final PropertyKey PROTOCOL = PropertyKey.of("Protocol");

    /**
     * How the request ended, taken from the error's model ({@code @error}) and not from the status code: one of
     * {@link #OUTCOME_SUCCESS}, {@link #OUTCOME_CLIENT_ERROR}, {@link #OUTCOME_SERVER_FAULT} and
     * {@link #OUTCOME_FRAMEWORK_FAILURE}.
     */
    public static final PropertyKey OUTCOME = PropertyKey.of("Outcome");

    public static final String OUTCOME_SUCCESS = "Success";

    /** A modeled error with {@code @error("client")}, or a framework error caused by the request. */
    public static final String OUTCOME_CLIENT_ERROR = "ClientError";

    /** A modeled error with {@code @error("server")}. */
    public static final String OUTCOME_SERVER_FAULT = "ServerFault";

    /** The server failed: an unmodeled exception, or the response could not be produced or sent. */
    public static final String OUTCOME_FRAMEWORK_FAILURE = "FrameworkFailure";

    /** The shape id of a modeled error, or the class name of any other. Absent if the request succeeded. */
    public static final PropertyKey ERROR_TYPE = PropertyKey.of("ErrorType");

    /** The status code sent. Absent if no response was committed. */
    public static final PropertyKey STATUS_CODE = PropertyKey.of("StatusCode");

    public static final PropertyKey HTTP_METHOD = PropertyKey.of("HttpMethod");

    /** The request path, percent-encoded, without the query string. */
    public static final PropertyKey PATH = PropertyKey.of("Path");

    /**
     * The peer's address in numeric form: {@code ip:port}, {@code [ip]:port} for IPv6. Absent if the transport has
     * none.
     */
    public static final PropertyKey REMOTE_ADDRESS = PropertyKey.of("RemoteAddress");

    /**
     * Present, with the value {@code true}, only on a record the pipeline had to give up on: something failed
     * outside its error handling. Such a record has nothing of what is written at the end: no outcome, no status and
     * no times. It has the request id unless the request failed before it had one, and the service, operation and
     * protocol if the request was routed.
     */
    public static final PropertyKey ABANDONED = PropertyKey.of("Abandoned");

    /**
     * With a metrics factory: the server tries to write this, with the value {@code true}, to a request's unit
     * of work if a child that the application made of it with {@code newChild} had not finished closing when
     * the server gave up waiting for it: when the request had ended and the grace period was over
     * ({@link ServerBuilder#metricsChildGrace}), or at once if there is no grace period or no deadline can be
     * set. The server then ends
     * the children that are still open, one after the other, and closes the request's unit. This is not one
     * moment for all of them: a child takes writes until the server ends it, a call that is under way
     * finishes, and a child's own close may finish after the request's unit has been closed.
     *
     * <p>With metrics sinks the server does not write this property: the request's record says the same with
     * {@link software.amazon.smithy.java.metrics.MetricsRecord#isComplete()}.
     */
    public static final PropertyKey INCOMPLETE = PropertyKey.of("Incomplete");

    // ---- counts, each 0 or 1 and always present

    /** 1 if the outcome is a server fault or a framework failure. */
    public static final CountKey FAULT = CountKey.of("Fault");

    /** 1 if the outcome is a client error. */
    public static final CountKey ERROR = CountKey.of("Error");

    /** 1 if the outcome is a framework failure. */
    public static final CountKey FAILURE = CountKey.of("Failure");

    /**
     * 1 if the response was not completely handed to the transport. Independent of the outcome: a client error
     * whose response could not be written is still a client error.
     */
    public static final CountKey TRANSMIT_FAILURE = CountKey.of("TransmitFailure");

    // ---- counts in bytes

    /** The length the request declared for its body. Absent if it declared none. */
    public static final CountKey REQUEST_BODY_BYTES = CountKey.of("RequestBodyBytes", MetricUnit.BYTES);

    /**
     * The size of the body prepared for the response. Absent for a streamed response. This is not bytes on the
     * wire: the transport sends none of it in answer to HEAD, or with a 204 or 304.
     */
    public static final CountKey RESPONSE_BODY_BYTES = CountKey.of("ResponseBodyBytes", MetricUnit.BYTES);

    // ---- times. A phase is present if it was entered; a phase that failed runs up to its failure.

    /**
     * From the start of the exchange to the moment it was terminated. The phases below add up to it. It does not
     * include {@code readAfterExecution}, which runs afterwards; the record's own {@code duration()} does.
     */
    public static final TimeKey TIME = TimeKey.of("Time");

    /** The hooks before routing, the protocol claim and routing. */
    public static final TimeKey ROUTING_TIME = TimeKey.of("RoutingTime");

    /**
     * From the end of routing to the end of authentication: admission, {@code readAfterRouting}, authentication
     * and its hooks. A request refused by the concurrency limit ends here.
     */
    public static final TimeKey AUTHENTICATION_TIME = TimeKey.of("AuthenticationTime");

    /** Deserialization and validation, with their hooks. */
    public static final TimeKey DESERIALIZATION_TIME = TimeKey.of("DeserializationTime");

    /**
     * From the end of validation to the handler's return or failure: the hooks after validation, authorization,
     * the interceptors wrapped around the handler, and the handler.
     */
    public static final TimeKey HANDLER_TIME = TimeKey.of("HandlerTime");

    /** The hooks after invocation and the serialization of the output or of the error. */
    public static final TimeKey SERIALIZATION_TIME = TimeKey.of("SerializationTime");

    /**
     * The response hooks, handing the response to the transport, and ending the exchange. For a streamed response
     * this lasts as long as the stream.
     */
    public static final TimeKey TRANSMIT_TIME = TimeKey.of("TransmitTime");
}
