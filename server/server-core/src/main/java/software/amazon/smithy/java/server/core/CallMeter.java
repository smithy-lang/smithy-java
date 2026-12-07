/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.java.framework.model.InternalFailureException;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.metrics.MetricKey;
import software.amazon.smithy.java.metrics.MetricsLayout;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.metrics.MetricsWriter;
import software.amazon.smithy.java.metrics.MetricsWriterFactory;
import software.amazon.smithy.java.metrics.PropertyKey;
import software.amazon.smithy.java.metrics.TimeKey;
import software.amazon.smithy.java.server.ServerMetrics;

/**
 * What the pipeline keeps for one request's metrics: the unit of work they are written to, where the time has gone
 * so far, and what had to be read from the exchange before it ended. One exists per request only when the server
 * has a metrics sink or a metrics factory, so a request without either carries a null reference and nothing else.
 *
 * <p>The unit of work is one of two things, decided when the pipeline is built:
 * <ul>
 * <li>With a sink, a {@link MetricsRecord} opened by the pipeline's layout. The server writes to it as the final
 *     class it is, into the places the layout gives its keys, holding the record's monitor around each batch:
 *     the request id when the request starts, the operation when it is routed, and everything at the end.
 * <li>With a {@link MetricsWriterFactory}, whatever the factory opened, behind a {@link GuardedWriter}. The
 *     server writes the same entries to it through {@link MetricsWriter}, each once, in one batch at the end,
 *     and ends it through the guard.
 * </ul>
 * The entries are therefore listed twice below. {@code ServerMetricsFactoryTest} holds both lists to one table.
 *
 * <p>Nothing here may disturb the request. The phase marks are arithmetic. Everything that touches the unit of
 * work, the exchange, a sink or a factory catches what it throws and logs it.
 *
 * <p>Confined to the request's thread, except for {@link #writer}, which the application may use from any thread.
 */
final class CallMeter {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(CallMeter.class);

    static final int ROUTING = 0;
    static final int AUTHENTICATION = 1;
    static final int DESERIALIZATION = 2;
    static final int HANDLER = 3;
    static final int SERIALIZATION = 4;
    static final int TRANSMIT = 5;

    /**
     * What the server writes into every request's record. {@link ServerMetrics#ABANDONED} is not among them: it
     * is written to one record in a great many.
     */
    private static final List<MetricKey> SERVER_KEYS = List.of(
            ServerMetrics.REQUEST_ID,
            ServerMetrics.SERVICE,
            ServerMetrics.OPERATION,
            ServerMetrics.PROTOCOL,
            ServerMetrics.HTTP_METHOD,
            ServerMetrics.PATH,
            ServerMetrics.REMOTE_ADDRESS,
            ServerMetrics.STATUS_CODE,
            ServerMetrics.OUTCOME,
            ServerMetrics.ERROR_TYPE,
            ServerMetrics.FAULT,
            ServerMetrics.ERROR,
            ServerMetrics.FAILURE,
            ServerMetrics.TRANSMIT_FAILURE,
            ServerMetrics.REQUEST_BODY_BYTES,
            ServerMetrics.RESPONSE_BODY_BYTES,
            ServerMetrics.TIME,
            ServerMetrics.ROUTING_TIME,
            ServerMetrics.AUTHENTICATION_TIME,
            ServerMetrics.DESERIALIZATION_TIME,
            ServerMetrics.HANDLER_TIME,
            ServerMetrics.SERIALIZATION_TIME,
            ServerMetrics.TRANSMIT_TIME);

    /**
     * The layout of a pipeline's request records: a place for each thing the server writes, then one for each key
     * the application registered, so that writing them searches nothing and the record is no larger than they
     * need. A key that is given more than once has the first place it was given. The layout also closes the
     * records, so that only the pipeline can.
     *
     * @param childGrace how long a record waits for its children once the pipeline has closed it
     */
    static MetricsLayout layout(List<MetricKey> registered, Duration childGrace) {
        var keys = new LinkedHashSet<>(SERVER_KEYS);
        keys.addAll(registered);
        return MetricsLayout.of(keys.toArray(MetricKey[]::new)).childGrace(childGrace);
    }

    /** The text of every status code, so that recording one allocates nothing. */
    private static final String[] STATUS_TEXT = new String[600];

    static {
        for (int status = 100; status < STATUS_TEXT.length; status++) {
            STATUS_TEXT[status] = Integer.toString(status);
        }
    }

    /**
     * The request's record, opened by the pipeline's layout so that only the pipeline can close it; null if the
     * unit of work came from a factory.
     */
    private final MetricsRecord record;
    /** What the application writes to: the record, or the {@link GuardedWriter} of the factory's unit of work. */
    final MetricsWriter writer;

    /** The phase in progress, when it began being timed, which phases were entered and the time each has taken. */
    private int phase = ROUTING;
    private int entered;
    private long last;
    private long routingNanos;
    private long authenticationNanos;
    private long deserializationNanos;
    private long handlerNanos;
    private long serializationNanos;
    private long transmitNanos;

    // Read from the exchange while it could still be read.
    private String remoteAddress;
    private long requestBodyBytes = -1;
    private long responseBodyBytes = -1;

    CallMeter(MetricsSink sink, MetricsLayout layout) {
        this.record = layout.open(sink);
        this.writer = record;
        this.last = record.startNanos();
    }

    private CallMeter(GuardedWriter guard, long startNanos) {
        this.record = null;
        this.writer = guard;
        this.last = startNanos;
    }

    /**
     * Opens a request's unit of work with a factory. Whatever the factory hands over is closed exactly once: here
     * and now if the request is to run without metrics, otherwise by {@link #close} or {@link #abandonIfOpen}.
     *
     * @param startNanos {@link System#nanoTime()} at the start of the request, read before this call
     * @return the meter, or null if the request is to run without metrics: the factory failed, or it returned a
     *         writer that records nothing
     */
    static CallMeter open(GuardedWriter.Settings settings, long startNanos) {
        MetricsWriterFactory factory = settings.factory;
        MetricsWriter unit;
        try {
            unit = factory.open();
        } catch (Throwable t) {
            // Nothing was handed over.
            warn("Could not open the request's metrics with {}", factory, t);
            return null;
        }
        if (unit == null) {
            warn("{}.open() returned null: the request has no metrics", factory, null);
            return null;
        }
        // From here the unit is ours to close. A writer that records nothing is the factory's way to leave a
        // request out; it is closed like any other.
        GuardedWriter guard = GuardedWriter.adopt(unit, false, settings);
        if (guard == null) {
            return null;
        }
        try {
            return new CallMeter(guard, startNanos);
        } catch (Throwable t) {
            guard.end();
            warn("Could not set up the request's metrics from {}", factory, t);
            return null;
        }
    }

    /** Best effort, like everything the guard says: a request must not fail because a warning could not be given. */
    private static void warn(String message, MetricsWriterFactory factory, Throwable failure) {
        try {
            GuardedWriter.reporter.warn(message, factory.getClass().getName(), failure);
        } catch (Throwable ignored) {
            // The request runs without metrics either way.
        }
    }

    /** {@link System#nanoTime()} at the start of the request, for a request whose unit of work is a record. */
    long recordStartNanos() {
        return record.startNanos();
    }

    // ---- phases

    /**
     * Ends the phase in progress, charging it the time since the last mark, and starts {@code next}. Called where
     * a phase completes and where the request fails, so a phase that fails is charged up to its failure and a
     * phase that is never reached is never charged.
     */
    void next(int next) {
        charge(System.nanoTime());
        phase = next;
    }

    /**
     * Ends a phase in which nothing was done, without reading the clock for it: the phase was entered and took
     * no time worth measuring, and what little it took goes to the next.
     */
    void skip(int next) {
        entered |= 1 << phase;
        phase = next;
    }

    /**
     * Ends the last phase at {@code endNanos}: the moment the exchange was terminated, before any cleanup and
     * before the completion hooks.
     */
    void end(long endNanos) {
        charge(endNanos);
    }

    private void charge(long now) {
        long nanos = now - last;
        switch (phase) {
            case ROUTING -> routingNanos += nanos;
            case AUTHENTICATION -> authenticationNanos += nanos;
            case DESERIALIZATION -> deserializationNanos += nanos;
            case HANDLER -> handlerNanos += nanos;
            case SERIALIZATION -> serializationNanos += nanos;
            default -> transmitNanos += nanos;
        }
        entered |= 1 << phase;
        last = now;
    }

    // ---- written while the request runs, so that a child record delivered early can be matched to its request

    void started(ServerCall call) {
        try {
            // A unit of work from a factory is written once, at the end.
            var record = this.record;
            if (record != null) {
                record.addProperty(ServerMetrics.REQUEST_ID, call.requestId());
            }
        } catch (Throwable t) {
            LOGGER.warn("Could not record the request id", t);
        }
    }

    void routed(OperationPlan<?, ?> plan) {
        next(AUTHENTICATION);
        try {
            var record = this.record;
            if (record != null) {
                synchronized (record) {
                    record.addProperty(ServerMetrics.SERVICE, plan.serviceName);
                    record.addProperty(ServerMetrics.OPERATION, plan.operationName);
                    record.addProperty(ServerMetrics.PROTOCOL, plan.protocolName);
                }
            }
        } catch (Throwable t) {
            LOGGER.warn("Could not record the operation", t);
        }
    }

    // ---- read from the exchange before it is too late

    /** Before each attempt to respond: the size of the buffered body about to be handed to the transport. */
    void captureResponse(ServerCall call) {
        var body = call.responseBody;
        responseBodyBytes = body != null && call.responseStream == null ? body.remaining() : -1;
    }

    /** Before the exchange is terminated. Each read stands alone: one that fails does not cost the other. */
    void captureExchange(ServerExchange exchange) {
        try {
            requestBodyBytes = exchange.contentLength();
        } catch (Throwable t) {
            LOGGER.warn("Could not read the request's length for its metrics", t);
        }
        try {
            // Rendering a transport's address runs the transport's code. If that fails the request is recorded
            // without it; it must not cost the rest.
            remoteAddress = exchange.remoteAddressText();
        } catch (Throwable t) {
            LOGGER.warn("Could not read the peer's address for the request's metrics", t);
        }
    }

    // ---- the end

    /**
     * Writes what the server knows about the finished request. Called last, so the server's value stands for every
     * property it writes.
     *
     * @param status the status sent, or 0 if no response was committed
     * @param failure what failed the request, or null
     * @param transmitError what went wrong sending the response, or null
     * @param responseComplete whether the whole response was handed to the transport
     */
    void publish(
            ServerCall call,
            OperationPlan<?, ?> plan,
            int status,
            Throwable failure,
            Throwable transmitError,
            boolean responseComplete
    ) {
        try {
            String outcome = classify(plan, failure, transmitError);
            Throwable error = failure != null ? failure : transmitError;
            String errorType = error == null
                    ? null
                    : error instanceof ModeledException modeled
                            ? modeled.schema().id().toString()
                            : error.getClass().getName();
            String protocol = plan != null
                    ? plan.protocolName
                    : call.protocol == null ? null : call.protocol.id().toString();
            String statusText = status == 0
                    ? null
                    : status >= 100 && status < STATUS_TEXT.length ? STATUS_TEXT[status] : Integer.toString(status);
            boolean failed = ServerMetrics.OUTCOME_FRAMEWORK_FAILURE.equals(outcome);
            boolean fault = failed || ServerMetrics.OUTCOME_SERVER_FAULT.equals(outcome);
            boolean clientError = ServerMetrics.OUTCOME_CLIENT_ERROR.equals(outcome);
            var record = this.record;
            if (record == null) {
                var guard = (GuardedWriter) writer;
                Throwable thrown = null;
                int after = 0;
                // One acquisition of the guard's monitor for the whole batch, admitted as one call on the unit,
                // which is then written to directly.
                synchronized (guard) {
                    if (guard.begin()) {
                        try {
                            publish(guard.unit,
                                    call,
                                    plan,
                                    protocol,
                                    statusText,
                                    outcome,
                                    errorType,
                                    fault,
                                    clientError,
                                    failed,
                                    responseComplete);
                        } catch (Throwable t) {
                            // The rest of the batch is lost; the unit is still closed.
                            thrown = guard.fail(t);
                        }
                        after = guard.finish();
                    }
                }
                if (thrown != null || after != 0) {
                    guard.after(thrown, after);
                }
                return;
            }
            // One acquisition of the record's monitor for the whole batch. Every key has its place in the record,
            // so each line is a store; a null value is one that is skipped. What was written while the request
            // ran is written again: the server has the last word on its own properties.
            synchronized (record) {
                record.addProperty(ServerMetrics.REQUEST_ID, call.requestId());
                if (plan != null) {
                    record.addProperty(ServerMetrics.SERVICE, plan.serviceName);
                    record.addProperty(ServerMetrics.OPERATION, plan.operationName);
                }
                record.addProperty(ServerMetrics.PROTOCOL, protocol);
                record.addProperty(ServerMetrics.HTTP_METHOD, call.method());
                record.addProperty(ServerMetrics.PATH, call.path());
                record.addProperty(ServerMetrics.REMOTE_ADDRESS, remoteAddress);
                record.addProperty(ServerMetrics.STATUS_CODE, statusText);
                record.addProperty(ServerMetrics.OUTCOME, outcome);
                record.addProperty(ServerMetrics.ERROR_TYPE, errorType);
                record.addCount(ServerMetrics.FAULT, fault ? 1 : 0);
                record.addCount(ServerMetrics.ERROR, clientError ? 1 : 0);
                record.addCount(ServerMetrics.FAILURE, failed ? 1 : 0);
                record.addCount(ServerMetrics.TRANSMIT_FAILURE, responseComplete ? 0 : 1);
                if (requestBodyBytes >= 0) {
                    record.addCount(ServerMetrics.REQUEST_BODY_BYTES, requestBodyBytes);
                }
                if (responseBodyBytes >= 0) {
                    record.addCount(ServerMetrics.RESPONSE_BODY_BYTES, responseBodyBytes);
                }
                // After end(), the last mark is the moment the exchange was terminated.
                record.addTimeNanos(ServerMetrics.TIME, last - call.startNanos);
                int entered = this.entered;
                time(record, entered, ROUTING, ServerMetrics.ROUTING_TIME, routingNanos);
                time(record, entered, AUTHENTICATION, ServerMetrics.AUTHENTICATION_TIME, authenticationNanos);
                time(record, entered, DESERIALIZATION, ServerMetrics.DESERIALIZATION_TIME, deserializationNanos);
                time(record, entered, HANDLER, ServerMetrics.HANDLER_TIME, handlerNanos);
                time(record, entered, SERIALIZATION, ServerMetrics.SERIALIZATION_TIME, serializationNanos);
                time(record, entered, TRANSMIT, ServerMetrics.TRANSMIT_TIME, transmitNanos);
            }
        } catch (Throwable t) {
            LOGGER.warn("Could not record the request's metrics", t);
        }
    }

    private static void time(MetricsRecord record, int entered, int phase, TimeKey key, long nanos) {
        if ((entered & (1 << phase)) != 0) {
            record.addTimeNanos(key, nanos);
        }
    }

    /**
     * The end of a request, for a unit of work from a factory: every entry {@link #publish} and the earlier
     * batches write to a record, through the interface, each once. Called with the guard's monitor held.
     */
    private void publish(
            MetricsWriter unit,
            ServerCall call,
            OperationPlan<?, ?> plan,
            String protocol,
            String statusText,
            String outcome,
            String errorType,
            boolean fault,
            boolean clientError,
            boolean failed,
            boolean responseComplete
    ) {
        unit.addProperty(ServerMetrics.REQUEST_ID, call.requestId());
        if (plan != null) {
            unit.addProperty(ServerMetrics.SERVICE, plan.serviceName);
            unit.addProperty(ServerMetrics.OPERATION, plan.operationName);
        }
        // What is absent is not written: a writer need not ignore a null as a record does.
        property(unit, ServerMetrics.PROTOCOL, protocol);
        unit.addProperty(ServerMetrics.HTTP_METHOD, call.method());
        unit.addProperty(ServerMetrics.PATH, call.path());
        property(unit, ServerMetrics.REMOTE_ADDRESS, remoteAddress);
        property(unit, ServerMetrics.STATUS_CODE, statusText);
        unit.addProperty(ServerMetrics.OUTCOME, outcome);
        property(unit, ServerMetrics.ERROR_TYPE, errorType);
        unit.addCount(ServerMetrics.FAULT, fault ? 1 : 0);
        unit.addCount(ServerMetrics.ERROR, clientError ? 1 : 0);
        unit.addCount(ServerMetrics.FAILURE, failed ? 1 : 0);
        unit.addCount(ServerMetrics.TRANSMIT_FAILURE, responseComplete ? 0 : 1);
        if (requestBodyBytes >= 0) {
            unit.addCount(ServerMetrics.REQUEST_BODY_BYTES, requestBodyBytes);
        }
        if (responseBodyBytes >= 0) {
            unit.addCount(ServerMetrics.RESPONSE_BODY_BYTES, responseBodyBytes);
        }
        unit.addTimeNanos(ServerMetrics.TIME, last - call.startNanos);
        int entered = this.entered;
        time(unit, entered, ROUTING, ServerMetrics.ROUTING_TIME, routingNanos);
        time(unit, entered, AUTHENTICATION, ServerMetrics.AUTHENTICATION_TIME, authenticationNanos);
        time(unit, entered, DESERIALIZATION, ServerMetrics.DESERIALIZATION_TIME, deserializationNanos);
        time(unit, entered, HANDLER, ServerMetrics.HANDLER_TIME, handlerNanos);
        time(unit, entered, SERIALIZATION, ServerMetrics.SERIALIZATION_TIME, serializationNanos);
        time(unit, entered, TRANSMIT, ServerMetrics.TRANSMIT_TIME, transmitNanos);
    }

    private static void property(MetricsWriter unit, PropertyKey key, String value) {
        if (value != null) {
            unit.addProperty(key, value);
        }
    }

    private static void time(MetricsWriter writer, int entered, int phase, TimeKey key, long nanos) {
        if ((entered & (1 << phase)) != 0) {
            writer.addTimeNanos(key, nanos);
        }
    }

    /**
     * Ends the unit of work for the server. With no child open, that hands the record to the sinks, or closes
     * the factory's writer, here. With a child open, the record or the writer waits for the child's close, and
     * for no longer than the grace period. Never called with a monitor held. A factory's writer is closed once,
     * whatever it does with the call.
     */
    void close(MetricsLayout layout) {
        try {
            var record = this.record;
            if (record != null) {
                layout.close(record);
            } else {
                ((GuardedWriter) writer).end();
            }
        } catch (Throwable t) {
            LOGGER.warn("Could not deliver the request's metrics", t);
        }
    }

    /**
     * The last resort, for a request that left the pipeline without being finished. The unit of work is marked
     * and ended so that there is one for every request, but it does not say how the exchange ended.
     */
    void abandonIfOpen(MetricsLayout layout) {
        var record = this.record;
        if (record != null ? !record.isOpen() : ((GuardedWriter) writer).isEnded()) {
            return;
        }
        try {
            if (record != null) {
                record.addProperty(ServerMetrics.ABANDONED, "true");
            } else {
                // Through the guard: what a factory's writer throws stays there.
                writer.addProperty(ServerMetrics.ABANDONED, "true");
            }
        } catch (Throwable t) {
            LOGGER.warn("Could not mark an abandoned request's metrics", t);
        } finally {
            close(layout);
        }
    }

    /**
     * How the request ended, from the error's model and not from the status code.
     */
    static String classify(OperationPlan<?, ?> plan, Throwable error, Throwable transmitError) {
        if (error == null) {
            return transmitError == null ? ServerMetrics.OUTCOME_SUCCESS : ServerMetrics.OUTCOME_FRAMEWORK_FAILURE;
        }
        if (error instanceof ServerHttpException http) {
            return http.statusCode() < 500
                    ? ServerMetrics.OUTCOME_CLIENT_ERROR
                    : ServerMetrics.OUTCOME_FRAMEWORK_FAILURE;
        }
        if (error instanceof ModeledException modeled && !(error instanceof InternalFailureException)) {
            var id = modeled.schema().id();
            boolean known = ServerPipeline.FRAMEWORK_NAMESPACE.equals(id.getNamespace())
                    || (plan != null && (plan.apiOperation().errorRegistry().contains(id)
                            || plan.service().typeRegistry().contains(id)));
            if (known) {
                var trait = modeled.schema().getTrait(TraitKey.ERROR_TRAIT);
                return trait != null && trait.isServerError()
                        ? ServerMetrics.OUTCOME_SERVER_FAULT
                        : ServerMetrics.OUTCOME_CLIENT_ERROR;
            }
        }
        return ServerMetrics.OUTCOME_FRAMEWORK_FAILURE;
    }
}
