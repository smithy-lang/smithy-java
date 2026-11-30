/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.java.framework.model.InternalFailureException;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.server.ServerMetrics;

/**
 * What the pipeline keeps for one request's metrics: its {@link MetricsRecord}, where the time has gone so far, and
 * what had to be read from the exchange before it ended. One exists per request only when the server has a metrics
 * sink, so a request without one carries a null reference and nothing else.
 *
 * <p>Nothing here may disturb the request. The phase marks are arithmetic. Everything that touches the record, the
 * exchange or a sink catches what it throws and logs it.
 *
 * <p>Confined to the request's thread, except for {@link #record}, which the application may use from any thread.
 */
final class CallMeter {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(CallMeter.class);

    static final int ROUTING = 0;
    static final int AUTHENTICATION = 1;
    static final int DESERIALIZATION = 2;
    static final int HANDLER = 3;
    static final int SERIALIZATION = 4;
    static final int TRANSMIT = 5;

    private static final String[] PHASE_NAMES = {
            ServerMetrics.ROUTING_TIME,
            ServerMetrics.AUTHENTICATION_TIME,
            ServerMetrics.DESERIALIZATION_TIME,
            ServerMetrics.HANDLER_TIME,
            ServerMetrics.SERIALIZATION_TIME,
            ServerMetrics.TRANSMIT_TIME
    };

    /** The text of every status code, so that recording one allocates nothing. */
    private static final String[] STATUS_TEXT = new String[600];

    static {
        for (int status = 100; status < STATUS_TEXT.length; status++) {
            STATUS_TEXT[status] = Integer.toString(status);
        }
    }

    /** The request's record. Opened with this meter as its key, so only the pipeline can close it. */
    final MetricsRecord record;

    /** The phase in progress, when it began being timed, and the time each phase has taken. */
    private int phase = ROUTING;
    private long last;
    private int entered;
    private final long[] phaseNanos = new long[PHASE_NAMES.length];
    private long totalNanos;

    // Read from the exchange while it could still be read.
    private SocketAddress remoteAddress;
    private long requestBodyBytes = -1;
    private long responseBodyBytes = -1;

    CallMeter(MetricsSink sink) {
        this.record = MetricsRecord.open(sink, this);
        this.last = record.startNanos();
    }

    /** {@link System#nanoTime()} at the start of the request. */
    long startNanos() {
        return record.startNanos();
    }

    // ---- phases

    /**
     * Ends the phase in progress, charging it the time since the last mark, and starts {@code next}. Called where
     * a phase completes and where the request fails, so a phase that fails is charged up to its failure and a
     * phase that is never reached is never charged.
     */
    void next(int next) {
        long now = System.nanoTime();
        charge(now);
        phase = next;
    }

    /**
     * Ends the last phase at {@code endNanos}: the moment the exchange was terminated, before any cleanup and
     * before the completion hooks.
     */
    void end(long endNanos) {
        charge(endNanos);
        totalNanos = endNanos - record.startNanos();
    }

    private void charge(long now) {
        phaseNanos[phase] += now - last;
        entered |= 1 << phase;
        last = now;
    }

    // ---- written while the request runs, so that a child record delivered early can be matched to its request

    void started(ServerCall call) {
        try {
            record.addProperty(ServerMetrics.REQUEST_ID, call.requestId());
        } catch (Throwable t) {
            LOGGER.warn("Could not record the request id", t);
        }
    }

    void routed(OperationPlan<?, ?> plan) {
        next(AUTHENTICATION);
        try {
            synchronized (record) {
                record.addProperty(ServerMetrics.SERVICE, plan.serviceName);
                record.addProperty(ServerMetrics.OPERATION, plan.operationName);
                record.addProperty(ServerMetrics.PROTOCOL, plan.protocolName);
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
            remoteAddress = exchange.connection().remoteAddress();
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
            // Rendering a transport's address runs the transport's code. If that fails the request is recorded
            // without it; it must not cost the rest.
            String address = null;
            try {
                address = remoteAddress == null ? null : text(remoteAddress);
            } catch (Throwable t) {
                LOGGER.warn("Could not record the peer's address", t);
            }
            String protocol = plan != null
                    ? plan.protocolName
                    : call.protocol == null ? null : call.protocol.id().toString();
            synchronized (record) {
                record.addProperty(ServerMetrics.REQUEST_ID, call.requestId());
                if (plan != null) {
                    record.addProperty(ServerMetrics.SERVICE, plan.serviceName);
                    record.addProperty(ServerMetrics.OPERATION, plan.operationName);
                }
                record.addProperty(ServerMetrics.PROTOCOL, protocol);
                record.addProperty(ServerMetrics.HTTP_METHOD, call.method());
                record.addProperty(ServerMetrics.PATH, call.path());
                record.addProperty(ServerMetrics.REMOTE_ADDRESS, address);
                if (status != 0) {
                    record.addProperty(ServerMetrics.STATUS_CODE,
                            status >= 100 && status < STATUS_TEXT.length
                                    ? STATUS_TEXT[status]
                                    : Integer.toString(status));
                }
                record.addProperty(ServerMetrics.OUTCOME, outcome);
                if (error != null) {
                    record.addProperty(ServerMetrics.ERROR_TYPE,
                            error instanceof ModeledException modeled
                                    ? modeled.schema().id().toString()
                                    : error.getClass().getName());
                }
                boolean failed = ServerMetrics.OUTCOME_FRAMEWORK_FAILURE.equals(outcome);
                count(ServerMetrics.FAULT,
                        failed || ServerMetrics.OUTCOME_SERVER_FAULT.equals(outcome) ? 1 : 0,
                        MetricUnit.ONE);
                count(ServerMetrics.ERROR, ServerMetrics.OUTCOME_CLIENT_ERROR.equals(outcome) ? 1 : 0, MetricUnit.ONE);
                count(ServerMetrics.FAILURE, failed ? 1 : 0, MetricUnit.ONE);
                count(ServerMetrics.TRANSMIT_FAILURE, responseComplete ? 0 : 1, MetricUnit.ONE);
                if (requestBodyBytes >= 0) {
                    count(ServerMetrics.REQUEST_BODY_BYTES, requestBodyBytes, MetricUnit.BYTES);
                }
                if (responseBodyBytes >= 0) {
                    count(ServerMetrics.RESPONSE_BODY_BYTES, responseBodyBytes, MetricUnit.BYTES);
                }
                record.addTimeNanos(ServerMetrics.TIME, totalNanos);
                for (int i = 0; i < PHASE_NAMES.length; i++) {
                    if ((entered & (1 << i)) != 0) {
                        record.addTimeNanos(PHASE_NAMES[i], phaseNanos[i]);
                    }
                }
            }
        } catch (Throwable t) {
            LOGGER.warn("Could not record the request's metrics", t);
        }
    }

    /**
     * Adds one of the server's counts. If the application has used the name for something in another unit, this
     * count is lost and the rest are still written.
     */
    private void count(String name, double value, MetricUnit unit) {
        try {
            record.addCount(name, value, unit);
        } catch (IllegalArgumentException e) {
            LOGGER.warn("{} is reserved for the server and was not recorded: {}", name, e.getMessage());
        }
    }

    /** Hands the record to the sinks. */
    void close() {
        try {
            record.close(this);
        } catch (Throwable t) {
            LOGGER.warn("Could not deliver the request's metrics", t);
        }
    }

    /**
     * The last resort, for a request that left the pipeline without being finished. The record is marked and
     * closed so that there is one for every request, but it does not say how the exchange ended.
     */
    void abandonIfOpen() {
        if (!record.isOpen()) {
            return;
        }
        try {
            record.addProperty(ServerMetrics.ABANDONED, "true");
        } catch (Throwable t) {
            LOGGER.warn("Could not mark an abandoned request's metrics", t);
        } finally {
            close();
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

    /**
     * An address as text that does not change: numeric, never the host name an {@code InetAddress} may have cached
     * since.
     */
    static String text(SocketAddress address) {
        if (address instanceof InetSocketAddress inet) {
            var ip = inet.getAddress();
            if (ip == null) {
                return inet.getHostString() + ':' + inet.getPort();
            }
            String host = ip.getHostAddress();
            return ip instanceof Inet6Address ? "[" + host + "]:" + inet.getPort() : host + ':' + inet.getPort();
        }
        return address.toString();
    }
}
