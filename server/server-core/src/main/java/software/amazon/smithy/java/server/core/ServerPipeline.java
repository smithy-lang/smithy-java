/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicInteger;
import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.java.core.schema.ValidationError;
import software.amazon.smithy.java.core.schema.Validator;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.framework.model.InternalFailureException;
import software.amazon.smithy.java.framework.model.MalformedRequestException;
import software.amazon.smithy.java.framework.model.NotAuthorizedException;
import software.amazon.smithy.java.framework.model.ThrottlingException;
import software.amazon.smithy.java.framework.model.UnknownOperationException;
import software.amazon.smithy.java.framework.model.ValidationException;
import software.amazon.smithy.java.http.api.HeaderName;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.http.api.ModifiableHttpHeaders;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.metrics.MetricsLayout;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.server.HealthCheck;
import software.amazon.smithy.java.server.HealthStatus;
import software.amazon.smithy.java.server.Operation;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.auth.Authenticator;
import software.amazon.smithy.java.server.auth.Authorizer;
import software.amazon.smithy.java.server.core.InterceptorSet.Hook;
import software.amazon.smithy.java.server.interceptors.CompletionHook;
import software.amazon.smithy.java.server.interceptors.InputHook;
import software.amazon.smithy.java.server.interceptors.NextCall;
import software.amazon.smithy.java.server.interceptors.OperationRequestHook;
import software.amazon.smithy.java.server.interceptors.Outcome;
import software.amazon.smithy.java.server.interceptors.OutputHook;
import software.amazon.smithy.java.server.interceptors.RequestHook;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.traits.OptionalAuthTrait;

/**
 * Turns an exchange into a handler call and a response: claim, route, authenticate, deserialize, validate, invoke,
 * serialize, transmit, with interceptor hooks between the steps.
 *
 * <p>Everything that can be decided ahead of time is decided in {@link #create}: which protocols serve which
 * services, and an {@link OperationPlan} per operation and protocol. A request runs on the calling thread from
 * start to finish, with no hand-off.
 */
public final class ServerPipeline implements ExchangeHandler {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(ServerPipeline.class);
    private static final ShapeId NO_AUTH = ShapeId.from("smithy.api#noAuth");
    private static final TraitKey<OptionalAuthTrait> OPTIONAL_AUTH = TraitKey.get(OptionalAuthTrait.class);
    static final String FRAMEWORK_NAMESPACE = "smithy.framework";
    private static final HttpHeaders PLAIN_TEXT = HttpHeaders.of(Map.of("content-type", List.of("text/plain")));
    private static final Validator VALIDATOR = Validator.builder().build();

    private final ServerProtocol[] protocols;
    private final List<OperationPlan<?, ?>> plans;
    /** Every interceptor regardless of scope, for hooks that run without an operation. */
    final InterceptorSet serverInterceptors;
    /**
     * Where each request's metrics record goes, or null if the server has no metrics sink. Everything a request does
     * for metrics is behind a test of this, or of the request's {@link CallMeter}, which is null when this is:
     * without a sink a request reads no clock, allocates nothing and records nothing for metrics.
     */
    private final MetricsSink metricsSink;
    /** The shape of each request's metrics record, and the only thing that can close one. Null without a sink. */
    private final MetricsLayout metricsLayout;
    private final Authorizer authorizer;
    private final AtomicInteger inFlight;
    private final int maxConcurrentRequests;
    final long maxRequestBodyBytes;
    final long requestTimeoutNanos;
    /** The header a request's id is taken from and every response has, or null for none. */
    final HeaderName requestIdHeader;

    /** What answers a load balancer, by path, or null if nothing does. */
    private final Map<String, HealthCheck> healthChecks;
    /** Set when the server is told to shut down, which can be long before it stops accepting. */
    private volatile boolean stopping;

    private ServerPipeline(
            ServerConfig config,
            ServerProtocol[] protocols,
            List<OperationPlan<?, ?>> plans,
            InterceptorSet serverInterceptors
    ) {
        this.protocols = protocols;
        this.plans = List.copyOf(plans);
        this.serverInterceptors = serverInterceptors;
        this.metricsSink = MetricsSinks.of(config.metricsSinks());
        // Only with a sink: a server that records nothing does not make the server's metric keys either, so it
        // cannot disagree about a name with whatever else in the process uses the metrics API.
        this.metricsLayout =
                metricsSink == null ? null
                        : CallMeter.layout(config.metricKeys(), config.metricsChildGrace())
                                .keepCallsFor(metricsSink);
        this.authorizer = config.authorizer();
        this.maxConcurrentRequests = config.maxConcurrentRequests();
        this.inFlight = maxConcurrentRequests > 0 ? new AtomicInteger() : null;
        this.maxRequestBodyBytes = config.maxRequestBodyBytes();
        this.requestIdHeader = config.requestIdHeader() == null ? null
                : HeaderName.of(HeaderName.canonicalize(config.requestIdHeader()));
        this.healthChecks = config.healthChecks().isEmpty() ? null : Map.copyOf(config.healthChecks());
        this.requestTimeoutNanos = config.requestTimeout() == null ? 0 : config.requestTimeout().toNanos();
    }

    /**
     * Builds the pipeline for a server configuration, discovering protocol implementations with
     * {@link ServiceLoader}.
     *
     * <p>A pipeline on its own starts nothing: for a configuration whose plugins contribute lifecycles, use
     * {@link InProcessServer#start}, which starts them and gives the pipeline.
     *
     * @throws IllegalStateException if a service has no usable protocol, or an operation requires an auth scheme
     *         that has no authenticator and authentication has not been disabled, or the configuration has
     *         lifecycles
     */
    public static ServerPipeline create(ServerConfig config) {
        ServerOwner.refuseLifecycles(config);
        var providers = new ArrayList<ServerProtocolProvider>();
        for (var provider : ServiceLoader.load(ServerProtocolProvider.class, ServerPipeline.class.getClassLoader())) {
            providers.add(provider);
        }
        return build(config, providers);
    }

    /**
     * Builds the pipeline with the given protocol implementations instead of discovering them.
     */
    public static ServerPipeline create(ServerConfig config, List<ServerProtocolProvider> providers) {
        ServerOwner.refuseLifecycles(config);
        return build(config, providers);
    }

    /** The pipeline of a configuration whose lifecycles, if it has any, the caller starts and stops. */
    static ServerPipeline build(ServerConfig config, List<ServerProtocolProvider> providers) {
        var sorted = new ArrayList<>(providers);
        sorted.sort(Comparator.comparingInt(ServerProtocolProvider::precedence)
                .thenComparing(p -> p.protocolId().toString()));

        var interceptorSets = new InterceptorSets(config);
        var serverInterceptors = interceptorSets.withoutOperation();

        Map<ShapeId, Authenticator> authenticators = new LinkedHashMap<>();
        for (var authenticator : config.authenticators()) {
            authenticators.put(authenticator.schemeId(), authenticator);
        }

        var protocols = new ArrayList<ServerProtocol>();
        var allPlans = new ArrayList<OperationPlan<?, ?>>();
        var served = new HashMap<Service, Boolean>();
        var missingAuth = new ArrayList<String>();
        for (var provider : sorted) {
            var plans = new ArrayList<OperationPlan<?, ?>>();
            for (var service : config.services()) {
                if (!service.protocols().contains(provider.protocolId())
                        && !config.additionalProtocols().contains(provider.protocolId())) {
                    continue;
                }
                served.put(service, true);
                for (var operation : service.getAllOperations()) {
                    plans.add(plan(config,
                            provider.protocolId(),
                            operation,
                            authenticators,
                            interceptorSets.of(service, operation),
                            missingAuth));
                }
            }
            if (plans.isEmpty()) {
                continue;
            }
            var protocol = provider.create(List.copyOf(plans));
            for (var plan : plans) {
                plan.protocol = protocol;
            }
            protocols.add(protocol);
            allPlans.addAll(plans);
        }

        for (var service : config.services()) {
            if (!served.containsKey(service)) {
                throw new IllegalStateException("No protocol implementation is available for service "
                        + service.schema().id() + ". Its model declares " + service.protocols()
                        + "; implementations found: "
                        + sorted.stream().map(p -> p.protocolId().toString()).toList()
                        + ". Add a server protocol dependency, or enable one with additionalProtocols().");
            }
        }
        if (!missingAuth.isEmpty()) {
            throw new IllegalStateException("These operations require authentication but no Authenticator is "
                    + "registered for any of their auth schemes: " + missingAuth.stream().distinct().toList()
                    + ". Register one with addAuthenticator(), or call disableAuthentication() to serve them "
                    + "without authentication.");
        }
        return new ServerPipeline(config, protocols.toArray(ServerProtocol[]::new), allPlans, serverInterceptors);
    }

    private static <I extends SerializableStruct, O extends SerializableStruct> OperationPlan<I, O> plan(
            ServerConfig config,
            ShapeId protocolId,
            Operation<I, O> operation,
            Map<ShapeId, Authenticator> authenticators,
            InterceptorSet interceptors,
            List<String> missingAuth
    ) {
        var api = operation.getApiOperation();

        var schemes = api.effectiveAuthSchemes();
        // The model itself says the operation needs no credentials.
        boolean unauthenticated = schemes.isEmpty() || schemes.contains(NO_AUTH);
        boolean optional = api.schema().hasTrait(OPTIONAL_AUTH);
        boolean anonymousAllowed = unauthenticated || optional;
        var selected = new ArrayList<Authenticator>();
        if (!config.authenticationDisabled()) {
            for (var scheme : schemes) {
                var authenticator = authenticators.get(scheme);
                if (authenticator != null) {
                    selected.add(authenticator);
                }
            }
            if (selected.isEmpty() && !unauthenticated) {
                missingAuth.add(api.schema().id() + " " + schemes);
            } else if (optional && !unauthenticated) {
                // With optional auth, credentials for a scheme nobody can verify would be ignored and the request
                // would run as anonymous. So every scheme the operation advertises needs an authenticator.
                for (var scheme : schemes) {
                    if (!scheme.equals(NO_AUTH) && !authenticators.containsKey(scheme)) {
                        missingAuth.add(api.schema().id() + " (optional auth) " + scheme);
                    }
                }
            }
        } else {
            anonymousAllowed = true;
        }

        var serviceSchema = operation.getOwningService().schema();
        boolean cors = serviceSchema != null && serviceSchema.hasTrait(TraitKey.CORS_TRAIT);
        return new OperationPlan<>(
                operation,
                protocolId,
                interceptors,
                selected.toArray(Authenticator[]::new),
                anonymousAllowed,
                cors);
    }

    /** The protocols this pipeline serves, in claim order. */
    public List<ShapeId> protocols() {
        var ids = new ArrayList<ShapeId>(protocols.length);
        for (var protocol : protocols) {
            ids.add(protocol.id());
        }
        return ids;
    }

    /** Every operation plan, for diagnostics and tests. */
    public List<OperationPlan<?, ?>> plans() {
        return plans;
    }

    @Override
    public void handle(ServerExchange exchange) {
        var sink = metricsSink;
        if (sink == null) {
            handle(exchange, null, requestTimeoutNanos > 0 ? System.nanoTime() : 0);
            return;
        }
        // The request's record is open from here. Whatever happens below, it is ended exactly once: by finish() on
        // every path the pipeline knows, and by the finally if something escapes them all.
        var meter = new CallMeter(sink, metricsLayout);
        try {
            handle(exchange, meter, meter.recordStartNanos());
        } finally {
            meter.abandonIfOpen(metricsLayout);
        }
    }

    private void handle(ServerExchange exchange, CallMeter meter, long startNanos) {
        var call = new ServerCall(this, exchange, startNanos, meter);
        try {
            serve(call, meter);
        } finally {
            // A response in a pooled buffer is given back when it has been handed to the transport. If the
            // request got out some other way, the buffer is dropped, not recycled.
            if (call.responseLeased()) {
                call.abandonResponse();
            }
        }
    }

    private void serve(ServerCall call, CallMeter meter) {
        if (meter != null) {
            meter.started(call);
        }
        if (healthChecks != null) {
            var check = healthCheck(call.exchange());
            if (check != null) {
                answerHealthCheck(call, check);
                return;
            }
        }
        OperationPlan<?, ?> plan;
        try {
            var early = serverInterceptors;
            if ((early.mask & (Hook.READ_BEFORE_EXECUTION.bit | Hook.MODIFY_BEFORE_ROUTING.bit)) != 0) {
                beforeRouting(early, call);
            }
            plan = route(call);
            if (meter != null) {
                meter.routed(plan);
            }
        } catch (Throwable t) {
            failBeforeOperation(call, t);
            return;
        }
        try {
            execute(plan, call);
        } finally {
            // Normally released when the exchange terminates; this covers a failure nothing else caught.
            releasePermit(call);
        }
    }

    private void releasePermit(ServerCall call) {
        if (call.admitted) {
            call.admitted = false;
            inFlight.decrementAndGet();
        }
    }

    /** From here the health checks fail. Everything else is served as before. */
    void stopping() {
        stopping = true;
    }

    private HealthCheck healthCheck(ServerExchange exchange) {
        return "GET".equals(exchange.method()) && exchange.rawQuery() == null
                ? healthChecks.get(exchange.path())
                : null;
    }

    /** A request of a load balancer: no operation, no protocol, no authentication. */
    private void answerHealthCheck(ServerCall call, HealthCheck check) {
        var interceptors = serverInterceptors;
        try {
            if (interceptors.has(Hook.READ_BEFORE_EXECUTION)) {
                var hook = new RequestHook<>(call, call.httpRequest());
                for (var interceptor : interceptors.of(Hook.READ_BEFORE_EXECUTION)) {
                    interceptor.readBeforeExecution(hook);
                }
            }
        } catch (Throwable t) {
            failBeforeOperation(call, t);
            return;
        }
        HealthStatus status;
        try {
            status = stopping ? check.stopping() : check.check();
            Objects.requireNonNull(status, "The health check returned null");
        } catch (Throwable t) {
            LOGGER.warn("The health check at {} failed", call.exchange().path(), t);
            status = HealthStatus.unhealthy();
        }
        renderPlain(call, status.statusCode(), status.body());
        call.healthCheck = true;
        var meter = call.meter;
        if (meter != null) {
            meter.next(CallMeter.TRANSMIT);
        }
        finish(interceptors, call, null, null, null);
    }

    private void beforeRouting(InterceptorSet interceptors, ServerCall call) {
        var hook = new RequestHook<>(call, call.httpRequest());
        for (var interceptor : interceptors.of(Hook.READ_BEFORE_EXECUTION)) {
            interceptor.readBeforeExecution(hook);
        }
        var request = hook.request();
        for (var interceptor : interceptors.of(Hook.MODIFY_BEFORE_ROUTING)) {
            request = interceptor.modifyBeforeRouting(hook.withRequest(request));
        }
        call.replaceRequest(request);
    }

    private OperationPlan<?, ?> route(ServerCall call) {
        for (var protocol : protocols) {
            if (protocol.claim(call)) {
                call.protocol = protocol;
                var plan = protocol.route(call);
                if (plan == null) {
                    throw UnknownOperationException.builder()
                            .withoutStackTrace()
                            .message("Unknown operation")
                            .build();
                }
                call.plan = plan;
                return plan;
            }
        }
        throw new ServerHttpException(404, "No operation matches the request");
    }

    /** A failure with no operation: before routing or during it. */
    private void failBeforeOperation(ServerCall call, Throwable error) {
        var meter = call.meter;
        if (meter != null) {
            // Routing ends here, by failing.
            meter.next(CallMeter.SERIALIZATION);
        }
        try {
            renderError(null, call, error);
        } catch (Throwable t) {
            renderMinimalFailure(null, call, t);
        }
        if (meter != null) {
            meter.next(CallMeter.TRANSMIT);
        }
        finish(serverInterceptors, call, null, null, error);
    }

    private <I extends SerializableStruct, O extends SerializableStruct> void execute(
            OperationPlan<I, O> plan,
            ServerCall call
    ) {
        var interceptors = plan.interceptors;
        long mask = interceptors.mask;
        var meter = call.meter;
        I input = null;
        O output = null;
        Throwable error = null;
        try {
            // Admission. A rejected request is routed, so it fails through the operation's own hooks.
            if (inFlight != null) {
                if (inFlight.incrementAndGet() > maxConcurrentRequests) {
                    inFlight.decrementAndGet();
                    throw ThrottlingException.builder()
                            .withoutStackTrace()
                            .message("Too many concurrent requests")
                            .build();
                }
                call.admitted = true;
            }

            if (mask != 0 && interceptors.has(Hook.READ_AFTER_ROUTING)) {
                var hook = operationHook(plan, call);
                for (var interceptor : interceptors.of(Hook.READ_AFTER_ROUTING)) {
                    interceptor.readAfterRouting(hook);
                }
            }

            boolean authenticates = plan.authenticators.length != 0 || !plan.anonymousAllowed
                    || (mask & (Hook.READ_BEFORE_AUTHENTICATION.bit | Hook.READ_AFTER_AUTHENTICATION.bit)) != 0;
            if (authenticates) {
                authenticate(plan, call);
            }
            if (meter != null) {
                if (authenticates || inFlight != null || (mask & Hook.READ_AFTER_ROUTING.bit) != 0) {
                    meter.next(CallMeter.DESERIALIZATION);
                } else {
                    // Nothing was done since routing: not worth a look at the clock.
                    meter.skip(CallMeter.DESERIALIZATION);
                }
            }

            if (mask != 0 && interceptors.has(Hook.READ_BEFORE_DESERIALIZATION)) {
                var hook = operationHook(plan, call);
                for (var interceptor : interceptors.of(Hook.READ_BEFORE_DESERIALIZATION)) {
                    interceptor.readBeforeDeserialization(hook);
                }
            }

            try {
                input = plan.protocol.deserializeInput(plan, call);
            } catch (SerializationException e) {
                // Only a failure to parse the request is the caller's fault. The same exception type thrown later,
                // by a handler or a hook, is an internal failure and must not reach the caller.
                throw MalformedRequestException.builder()
                        .withoutStackTrace()
                        .message(e.getMessage())
                        .build();
            }

            if ((mask & INPUT_HOOKS_BEFORE_VALIDATION) != 0) {
                input = beforeValidation(plan, call, input);
            }

            var errors = VALIDATOR.validate(input);
            if (!errors.isEmpty()) {
                throw validationFailure(errors);
            }
            if (meter != null) {
                meter.next(CallMeter.HANDLER);
            }

            if ((mask & INPUT_HOOKS_AFTER_VALIDATION) != 0 || authorizer != null) {
                afterValidation(plan, call, input);
            }

            if ((mask & InterceptorSet.INTERCEPT_CALL) == 0) {
                call.handlerInvoked = true;
                output = plan.handler.handle(input, call);
            } else {
                output = new CallChain<>(plan, call, interceptors.wrappers).proceed(input);
            }
            if (output == null) {
                throw new IllegalStateException(
                        "The handler for " + plan.apiOperation().schema().id() + " returned null");
            }
        } catch (Throwable t) {
            error = t;
        }
        if (meter != null) {
            // Ends whichever phase was in progress: the handler's, or the one that failed before it.
            meter.next(CallMeter.SERIALIZATION);
        }

        if ((mask & InterceptorSet.OUTCOME_HOOKS) != 0) {
            Outcome<O> outcome = outcomeHooks(
                    plan,
                    call,
                    input,
                    error == null ? Outcome.success(output) : Outcome.failure(error),
                    call.handlerInvoked);
            output = outcome.output();
            error = outcome.error();
        }

        try {
            if (error == null) {
                plan.protocol.serializeOutput(plan, call, output);
            } else {
                renderError(plan, call, error);
            }
        } catch (Throwable t) {
            // One minimal fallback before commit, without re-entering the hooks.
            output = null;
            error = t;
            renderMinimalFailure(plan, call, t);
        }
        if (meter != null) {
            meter.next(CallMeter.TRANSMIT);
        }
        finish(interceptors, call, input, output, error);
    }

    private static final long INPUT_HOOKS_BEFORE_VALIDATION =
            Hook.READ_AFTER_DESERIALIZATION.bit | Hook.MODIFY_BEFORE_VALIDATION.bit;
    private static final long INPUT_HOOKS_AFTER_VALIDATION = Hook.READ_AFTER_VALIDATION.bit
            | Hook.READ_BEFORE_AUTHORIZATION.bit
            | Hook.READ_AFTER_AUTHORIZATION.bit;

    private static <I extends SerializableStruct,
            O extends SerializableStruct> OperationRequestHook<I, O, HttpRequest> operationHook(
                    OperationPlan<I, O> plan,
                    ServerCall call
            ) {
        return new OperationRequestHook<>(call, call.httpRequest(), plan.apiOperation(), plan.protocolId());
    }

    private <I extends SerializableStruct, O extends SerializableStruct> void authenticate(
            OperationPlan<I, O> plan,
            ServerCall call
    ) {
        var interceptors = plan.interceptors;
        if (interceptors.has(Hook.READ_BEFORE_AUTHENTICATION)) {
            var hook = operationHook(plan, call);
            for (var interceptor : interceptors.of(Hook.READ_BEFORE_AUTHENTICATION)) {
                interceptor.readBeforeAuthentication(hook);
            }
        }
        Identity identity = null;
        var request = plan.authenticators.length == 0 ? null : call.authenticationRequest();
        for (var authenticator : plan.authenticators) {
            try {
                identity = authenticator.authenticate(request);
            } catch (ModeledException e) {
                throw e;
            } catch (RuntimeException e) {
                // Present but malformed or invalid credentials fail the request, even with optional auth.
                LOGGER.debug("Authentication failed", e);
                throw NotAuthorizedException.builder()
                        .withoutStackTrace()
                        .message("Authentication failed")
                        .build();
            }
            if (identity != null) {
                break;
            }
        }
        if (identity == null && !plan.anonymousAllowed) {
            throw NotAuthorizedException.builder()
                    .withoutStackTrace()
                    .message("Authentication required")
                    .build();
        }
        call.identity(identity);
        if (interceptors.has(Hook.READ_AFTER_AUTHENTICATION)) {
            var hook = operationHook(plan, call);
            for (var interceptor : interceptors.of(Hook.READ_AFTER_AUTHENTICATION)) {
                interceptor.readAfterAuthentication(hook);
            }
        }
    }

    private static <I extends SerializableStruct, O extends SerializableStruct> I beforeValidation(
            OperationPlan<I, O> plan,
            ServerCall call,
            I input
    ) {
        var interceptors = plan.interceptors;
        var hook = new InputHook<>(call, call.httpRequest(), plan.apiOperation(), plan.protocolId(), input);
        for (var interceptor : interceptors.of(Hook.READ_AFTER_DESERIALIZATION)) {
            interceptor.readAfterDeserialization(hook);
        }
        for (var interceptor : interceptors.of(Hook.MODIFY_BEFORE_VALIDATION)) {
            input = interceptor.modifyBeforeValidation(hook.withInput(input));
            if (input == null) {
                throw new IllegalStateException(interceptor.getClass().getName()
                        + ".modifyBeforeValidation returned null");
            }
        }
        return input;
    }

    private <I extends SerializableStruct, O extends SerializableStruct> void afterValidation(
            OperationPlan<I, O> plan,
            ServerCall call,
            I input
    ) {
        var interceptors = plan.interceptors;
        var hook = new InputHook<>(call, call.httpRequest(), plan.apiOperation(), plan.protocolId(), input);
        for (var interceptor : interceptors.of(Hook.READ_AFTER_VALIDATION)) {
            interceptor.readAfterValidation(hook);
        }
        for (var interceptor : interceptors.of(Hook.READ_BEFORE_AUTHORIZATION)) {
            interceptor.readBeforeAuthorization(hook);
        }
        if (authorizer != null) {
            authorizer.authorize(hook);
        }
        for (var interceptor : interceptors.of(Hook.READ_AFTER_AUTHORIZATION)) {
            interceptor.readAfterAuthorization(hook);
        }
    }

    /** Hooks 13 to 15. A throwing read hook becomes the failure only if the request does not already have one. */
    private static <I extends SerializableStruct, O extends SerializableStruct> Outcome<O> outcomeHooks(
            OperationPlan<I, O> plan,
            ServerCall call,
            I input,
            Outcome<O> outcome,
            boolean invoked
    ) {
        var interceptors = plan.interceptors;
        var hook = new OutputHook<>(call, call.httpRequest(), plan.apiOperation(), plan.protocolId(), input, outcome);
        if (invoked) {
            for (var interceptor : interceptors.of(Hook.READ_AFTER_INVOCATION)) {
                try {
                    interceptor.readAfterInvocation(hook);
                } catch (Throwable t) {
                    outcome = readHookFailed("readAfterInvocation", interceptor, outcome, t);
                }
            }
        }
        for (var interceptor : interceptors.of(Hook.MODIFY_BEFORE_SERIALIZATION)) {
            try {
                Outcome<O> modified = interceptor.modifyBeforeSerialization(hook.withOutcome(outcome));
                if (modified == null) {
                    throw new IllegalStateException(interceptor.getClass().getName()
                            + ".modifyBeforeSerialization returned null");
                }
                outcome = modified;
            } catch (Throwable t) {
                outcome = Outcome.failure(t);
            }
        }
        var finalHook = hook.withOutcome(outcome);
        for (var interceptor : interceptors.of(Hook.READ_BEFORE_SERIALIZATION)) {
            try {
                interceptor.readBeforeSerialization(finalHook);
            } catch (Throwable t) {
                outcome = readHookFailed("readBeforeSerialization", interceptor, outcome, t);
            }
        }
        return outcome;
    }

    private static <O extends SerializableStruct> Outcome<O> readHookFailed(
            String hook,
            ServerInterceptor interceptor,
            Outcome<O> outcome,
            Throwable thrown
    ) {
        if (outcome.isSuccess()) {
            return Outcome.failure(thrown);
        }
        LOGGER.warn("{}.{} failed after the request had already failed; keeping the first failure",
                interceptor.getClass().getName(),
                hook,
                thrown);
        return outcome;
    }

    /**
     * Renders an error into the call's response: the claiming protocol renders modeled and framework errors, and
     * everything without a protocol gets a plain status response.
     */
    private void renderError(OperationPlan<?, ?> plan, ServerCall call, Throwable error) {
        if (error instanceof ServerHttpException http) {
            renderPlain(call, http.statusCode(), http.getMessage());
            return;
        }
        var protocol = call.protocol;
        var modeled = toModeled(plan, error);
        if (protocol == null) {
            renderPlain(call, ModeledException.getHttpStatusCode(modeled.schema()), modeled.getMessage());
            return;
        }
        protocol.serializeError(plan, call, modeled);
    }

    private static ModeledException toModeled(OperationPlan<?, ?> plan, Throwable error) {
        if (error instanceof ModeledException modeled) {
            var id = modeled.schema().id();
            if (FRAMEWORK_NAMESPACE.equals(id.getNamespace())
                    || (plan != null && (plan.apiOperation().errorRegistry().contains(id)
                            || plan.service().typeRegistry().contains(id)))) {
                return modeled;
            }
            LOGGER.error("The handler threw {}, which is not an error of the operation", id, error);
        } else {
            LOGGER.error("Request failed with an unmodeled error", error);
        }
        // Never carries detail.
        return InternalFailureException.builder().withoutStackTrace().build();
    }

    private static void renderPlain(ServerCall call, int status, String message) {
        byte[] body = (message == null ? "" : message).getBytes(StandardCharsets.UTF_8);
        call.response(status, PLAIN_TEXT, ByteBuffer.wrap(body));
    }

    private static void renderMinimalFailure(OperationPlan<?, ?> plan, ServerCall call, Throwable cause) {
        LOGGER.error("Could not render the response", cause);
        try {
            if (call.protocol != null) {
                call.protocol
                        .serializeError(plan, call, InternalFailureException.builder().withoutStackTrace().build());
                return;
            }
        } catch (Throwable t) {
            LOGGER.error("Could not render an internal failure", t);
        }
        renderPlain(call, 500, "");
    }

    /** Hooks 16 to 20, commit and termination. Never throws. */
    private <I extends SerializableStruct, O extends SerializableStruct> void finish(
            InterceptorSet interceptors,
            ServerCall call,
            I input,
            O output,
            Throwable failure
    ) {
        @SuppressWarnings("unchecked")
        OperationPlan<I, O> plan = (OperationPlan<I, O>) call.plan;
        long mask = interceptors.mask;
        var meter = call.meter;
        ResponseHook<I, O, HttpRequest, HttpResponse> hook = null;
        Throwable transmitError = null;
        var exchange = call.exchange();
        try {
            if (plan != null && plan.cors) {
                CorsHeaders.apply(call);
            }
            call.applyAddedHeaders();
            if ((mask & InterceptorSet.RESPONSE_HOOKS) != 0 && !call.healthCheck) {
                // The hooks may keep the response they are shown, so it must not be in a pooled buffer. The
                // protocols do not lease when there are response hooks; this holds whatever a protocol did.
                call.detachResponse();
                Outcome<O> outcome = failure == null ? Outcome.success(output) : Outcome.failure(failure);
                hook = beforeTransmit(interceptors, plan, call, input, outcome);
            }
            if (meter != null) {
                meter.captureResponse(call);
            }
            var stream = call.responseStream;
            if (stream != null) {
                exchange.respond(call.status, call.responseHeaders, stream);
            } else {
                exchange.respond(call.status, call.responseHeaders, call.responseBody);
            }
        } catch (Throwable t) {
            transmitError = t;
            if (!exchange.isCommitted()) {
                // A response hook failed, or the response could not be started: one minimal fallback.
                try {
                    renderMinimalFailure(plan, call, t);
                    call.applyAddedHeaders();
                    if (meter != null) {
                        meter.captureResponse(call);
                    }
                    exchange.respond(call.status, call.responseHeaders, call.responseBody);
                } catch (Throwable t2) {
                    LOGGER.debug("Could not send a failure response", t2);
                }
            } else {
                LOGGER.debug("The response could not be completed", t);
            }
        }
        // The transport has read the response, or has failed and will not: respond does not keep the buffer it
        // is given. A body in a pooled buffer goes back to the pool here, before anything else can wait.
        if (call.responseLeased()) {
            try {
                call.releaseResponse();
            } catch (Throwable t) {
                LOGGER.debug("Could not release the response's buffer", t);
            }
        }

        if (hook != null) {
            for (var interceptor : interceptors.of(Hook.READ_AFTER_TRANSMIT)) {
                try {
                    interceptor.readAfterTransmit(hook);
                } catch (Throwable t) {
                    LOGGER.warn("{}.readAfterTransmit failed", interceptor.getClass().getName(), t);
                }
            }
        }

        // Terminate the exchange: the rest of the request body is discarded or the connection given up, the
        // response is on the wire or has failed, and the permit is free. Only then is the request reported as
        // complete. A transport that writes asynchronously must wait for the write when someone will be told the
        // result, or when a concurrency limit is in force: a response still being written is still in flight.
        boolean completionHooks = (mask & Hook.READ_AFTER_EXECUTION.bit) != 0;
        boolean reported = completionHooks || meter != null;
        // Everything the report needs from the exchange is read before it is terminated. Copying attributes runs
        // application code, which must not be able to stop the exchange from being terminated or reported.
        CompletedContext context = null;
        if (meter != null) {
            meter.captureExchange(exchange);
        }
        if (completionHooks) {
            try {
                context = new CompletedContext(call, true);
            } catch (Throwable t) {
                LOGGER.warn("Could not copy the request's attributes for the completion report", t);
                context = new CompletedContext(call, false);
            }
        }
        int status = exchange.isCommitted() ? call.status : 0;
        boolean complete = false;
        try {
            complete = exchange.terminate(reported || call.admitted);
            if (!complete && transmitError == null) {
                transmitError = new IOException("The response was not completely written");
            }
        } catch (Throwable t) {
            LOGGER.debug("Could not terminate the exchange", t);
            if (transmitError == null) {
                transmitError = t;
            }
        }
        if (meter != null) {
            // The exchange has ended, cleanly or not: the request's time stops here, before the cleanup below
            // and before the completion hooks.
            meter.end(System.nanoTime());
        }
        try {
            call.releaseReplacement();
        } catch (Throwable t) {
            LOGGER.debug("Could not release a replaced request body", t);
        }
        releasePermit(call);
        if (!reported) {
            return;
        }
        boolean responseComplete = complete && transmitError == null;
        if (completionHooks) {
            var completion = new CompletionHook(
                    context,
                    plan == null ? null : plan.apiOperation(),
                    call.protocol == null ? null : call.protocol.id(),
                    status,
                    failure != null ? failure : transmitError,
                    responseComplete);
            for (var interceptor : interceptors.of(Hook.READ_AFTER_EXECUTION)) {
                try {
                    interceptor.readAfterExecution(completion);
                } catch (Throwable t) {
                    LOGGER.warn("{}.readAfterExecution failed", interceptor.getClass().getName(), t);
                }
            }
        }
        if (meter != null) {
            // After the completion hooks, which may still add to the record, and with the last word on what the
            // server itself records.
            meter.publish(call, plan, status, failure, transmitError, responseComplete);
            meter.close(metricsLayout);
        }
    }

    private static <I extends SerializableStruct,
            O extends SerializableStruct> ResponseHook<I, O, HttpRequest, HttpResponse> beforeTransmit(
                    InterceptorSet interceptors,
                    OperationPlan<I, O> plan,
                    ServerCall call,
                    I input,
                    Outcome<O> outcome
            ) {
        var originalBody = call.responseStream != null
                ? call.responseStream
                : DataStream.ofByteBuffer(call.responseBody, call.responseHeaders.contentType());
        HttpResponse response = HttpResponse.of(
                call.exchange().version(),
                call.status,
                call.responseHeaders,
                originalBody);
        var hook = new ResponseHook<>(
                call,
                call.httpRequest(),
                plan == null ? null : plan.apiOperation(),
                call.protocol == null ? null : call.protocol.id(),
                input,
                outcome,
                response);
        boolean failed = !outcome.isSuccess();
        for (var interceptor : interceptors.of(Hook.READ_AFTER_SERIALIZATION)) {
            try {
                interceptor.readAfterSerialization(hook);
            } catch (Throwable t) {
                responseReadHookFailed("readAfterSerialization", interceptor, failed, t);
            }
        }
        for (var interceptor : interceptors.of(Hook.MODIFY_BEFORE_TRANSMIT)) {
            response = interceptor.modifyBeforeTransmit(hook.withResponse(response));
            if (response == null) {
                throw new IllegalStateException(interceptor.getClass().getName()
                        + ".modifyBeforeTransmit returned null");
            }
        }
        if (response != hook.response()) {
            hook = hook.withResponse(response);
            call.status = response.statusCode();
            call.responseHeaders = response.headers();
            call.responseHeadersOwned = false;
            var body = response.body();
            if (body != originalBody) {
                if (body == null) {
                    call.responseBody = ByteBuffer.allocate(0);
                    call.responseStream = null;
                } else if (body.hasKnownLength() && body.isReplayable()) {
                    call.responseBody = body.asByteBuffer();
                    call.responseStream = null;
                } else {
                    call.responseBody = null;
                    call.responseStream = body;
                }
            }
        }
        for (var interceptor : interceptors.of(Hook.READ_BEFORE_TRANSMIT)) {
            try {
                interceptor.readBeforeTransmit(hook);
            } catch (Throwable t) {
                responseReadHookFailed("readBeforeTransmit", interceptor, failed, t);
            }
        }
        return hook;
    }

    /**
     * A response read hook threw. If the request had already failed, its error response stands and the hook's
     * failure is only logged; otherwise the hook's failure fails the request.
     */
    private static void responseReadHookFailed(
            String hook,
            ServerInterceptor interceptor,
            boolean alreadyFailed,
            Throwable thrown
    ) {
        if (!alreadyFailed) {
            if (thrown instanceof RuntimeException e) {
                throw e;
            }
            if (thrown instanceof Error e) {
                throw e;
            }
            throw new IllegalStateException(thrown);
        }
        LOGGER.warn("{}.{} failed after the request had already failed; keeping the first failure",
                interceptor.getClass().getName(),
                hook,
                thrown);
    }

    private static ValidationException validationFailure(List<ValidationError> errors) {
        var message = new StringBuilder();
        message.append(errors.size()).append(" validation error(s) detected. ");
        for (var error : errors) {
            message.append(error.message()).append(" at ").append(error.path()).append(';');
        }
        return ValidationException.builder().withoutStackTrace().message(message.toString()).build();
    }

    /** Adds a header to the call's response, copying shared headers first. */
    static void addResponseHeader(ServerCall call, HeaderName name, String value) {
        ownResponseHeaders(call).addHeader(name, value);
    }

    /** The call's response headers as a copy of its own, which may be changed. */
    static ModifiableHttpHeaders ownResponseHeaders(ServerCall call) {
        if (call.responseHeadersOwned) {
            return (ModifiableHttpHeaders) call.responseHeaders;
        }
        var headers = HttpHeaders.ofModifiable(call.responseHeaders.size() + 4);
        headers.addHeaders(call.responseHeaders);
        call.responseHeaders = headers;
        call.responseHeadersOwned = true;
        return headers;
    }

    /**
     * The interceptors that wrap the handler, innermost last. Each link may be entered once.
     */
    private static final class CallChain<I extends SerializableStruct, O extends SerializableStruct>
            implements NextCall<I, O> {
        private final OperationPlan<I, O> plan;
        private final ServerCall call;
        private final ServerInterceptor[] wrappers;
        private int next;

        CallChain(OperationPlan<I, O> plan, ServerCall call, ServerInterceptor[] wrappers) {
            this.plan = plan;
            this.call = call;
            this.wrappers = wrappers;
        }

        @Override
        public O proceed(I input) {
            int index = next;
            if (index > wrappers.length) {
                throw new IllegalStateException("NextCall.proceed may be called at most once");
            }
            next = index + 1;
            if (index == wrappers.length) {
                call.handlerInvoked = true;
                return plan.handler.handle(input, call);
            }
            var hook = new InputHook<>(call, call.httpRequest(), plan.apiOperation(), plan.protocolId(), input);
            var single = new SingleUse<>(this, index + 1);
            return wrappers[index].interceptCall(hook, single);
        }
    }

    /** Guards one link of the chain so that an interceptor cannot run the rest of the call twice. */
    private static final class SingleUse<I extends SerializableStruct, O extends SerializableStruct>
            implements NextCall<I, O> {
        private final CallChain<I, O> chain;
        private final int expected;
        private boolean used;

        SingleUse(CallChain<I, O> chain, int expected) {
            this.chain = chain;
            this.expected = expected;
        }

        @Override
        public O proceed(I input) {
            if (used || chain.next != expected) {
                throw new IllegalStateException("NextCall.proceed may be called at most once");
            }
            used = true;
            return chain.proceed(input);
        }
    }
}
