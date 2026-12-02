/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;
import software.amazon.smithy.java.core.util.MethodOverrides;
import software.amazon.smithy.java.server.interceptors.CompletionHook;
import software.amazon.smithy.java.server.interceptors.InputHook;
import software.amazon.smithy.java.server.interceptors.OperationRequestHook;
import software.amazon.smithy.java.server.interceptors.OutputHook;
import software.amazon.smithy.java.server.interceptors.RequestHook;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;

/**
 * The places an interceptor can be bound, in the order the pipeline reaches them: the 19 hooks of
 * {@link ServerInterceptor} and its call wrapper.
 *
 * <p>The sequence is the pipeline's and nothing changes it. The steps between the points (routing, authentication,
 * deserialization, validation, authorization, the handler, serialization, transmit) are not points. At every
 * point interceptors run in the resolved order, also after the handler: nothing is reversed. At
 * {@link #INTERCEPT_CALL} the first is the outermost.
 *
 * <p>A request runs in one of three domains, and each reaches only some points: every request reaches the two
 * points {@linkplain #beforeRouting() before routing}; a request routed to an operation then reaches the
 * {@linkplain #routed() eighteen from routing on}; a request that failed before or during routing reaches the
 * {@linkplain #unrouted() five of its response and completion} instead.
 */
public enum Point {
    READ_BEFORE_EXECUTION("readBeforeExecution", RequestHook.class),
    MODIFY_BEFORE_ROUTING("modifyBeforeRouting", RequestHook.class),
    READ_AFTER_ROUTING("readAfterRouting", OperationRequestHook.class),
    READ_BEFORE_AUTHENTICATION("readBeforeAuthentication", OperationRequestHook.class),
    READ_AFTER_AUTHENTICATION("readAfterAuthentication", OperationRequestHook.class),
    READ_BEFORE_DESERIALIZATION("readBeforeDeserialization", OperationRequestHook.class),
    READ_AFTER_DESERIALIZATION("readAfterDeserialization", InputHook.class),
    MODIFY_BEFORE_VALIDATION("modifyBeforeValidation", InputHook.class),
    READ_AFTER_VALIDATION("readAfterValidation", InputHook.class),
    READ_BEFORE_AUTHORIZATION("readBeforeAuthorization", InputHook.class),
    READ_AFTER_AUTHORIZATION("readAfterAuthorization", InputHook.class),
    /** The wrapper around the handler: {@link ServerInterceptor#interceptCall}. */
    INTERCEPT_CALL("interceptCall", null),
    READ_AFTER_INVOCATION("readAfterInvocation", OutputHook.class),
    MODIFY_BEFORE_SERIALIZATION("modifyBeforeSerialization", OutputHook.class),
    READ_BEFORE_SERIALIZATION("readBeforeSerialization", OutputHook.class),
    READ_AFTER_SERIALIZATION("readAfterSerialization", ResponseHook.class),
    MODIFY_BEFORE_TRANSMIT("modifyBeforeTransmit", ResponseHook.class),
    READ_BEFORE_TRANSMIT("readBeforeTransmit", ResponseHook.class),
    READ_AFTER_TRANSMIT("readAfterTransmit", ResponseHook.class),
    READ_AFTER_EXECUTION("readAfterExecution", CompletionHook.class);

    private static final Point[] VALUES = values();

    /** For each interceptor class, the hooks it overrides, as bits by ordinal. Found once per class. */
    private static final ClassValue<Long> OVERRIDES = new ClassValue<>() {
        @Override
        protected Long computeValue(Class<?> type) {
            long overrides = 0;
            for (var point : VALUES) {
                if (point.method != null
                        && MethodOverrides.overrides(type, ServerInterceptor.class, point.method)) {
                    overrides |= 1L << point.ordinal();
                }
            }
            return overrides;
        }
    };

    private final String hookName;
    /** The hook's method, or null for the call wrapper, which an interceptor takes by {@code interceptCalls()}. */
    private final Method method;

    Point(String hookName, Class<?> parameter) {
        this.hookName = hookName;
        if (parameter == null) {
            this.method = null;
            return;
        }
        try {
            this.method = ServerInterceptor.class.getMethod(hookName, parameter);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("ServerInterceptor has no hook " + hookName, e);
        }
    }

    /** The name of the method of {@link ServerInterceptor} that runs at this point. */
    public String hookName() {
        return hookName;
    }

    /** Whether this is one of the two points every request reaches before its operation is known. */
    public boolean beforeRouting() {
        return this == READ_BEFORE_EXECUTION || this == MODIFY_BEFORE_ROUTING;
    }

    /** Whether a request that was routed to an operation reaches this point from routing on. */
    public boolean routed() {
        return !beforeRouting();
    }

    /** Whether a request that failed before or during routing reaches this point. */
    public boolean unrouted() {
        return ordinal() >= READ_AFTER_SERIALIZATION.ordinal();
    }

    /**
     * The points an interceptor takes part in: those whose hook its class overrides, and {@link #INTERCEPT_CALL}
     * if its {@link ServerInterceptor#interceptCalls()} is true.
     */
    public static Set<Point> of(ServerInterceptor interceptor) {
        long overrides = OVERRIDES.get(interceptor.getClass());
        var points = EnumSet.noneOf(Point.class);
        for (var point : VALUES) {
            if ((overrides & (1L << point.ordinal())) != 0) {
                points.add(point);
            }
        }
        if (interceptor.interceptCalls()) {
            points.add(INTERCEPT_CALL);
        }
        return Collections.unmodifiableSet(points);
    }
}
