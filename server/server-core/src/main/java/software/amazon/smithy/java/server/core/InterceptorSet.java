/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import software.amazon.smithy.java.core.util.MethodOverrides;
import software.amazon.smithy.java.server.interceptors.CompletionHook;
import software.amazon.smithy.java.server.interceptors.InputHook;
import software.amazon.smithy.java.server.interceptors.OperationRequestHook;
import software.amazon.smithy.java.server.interceptors.OutputHook;
import software.amazon.smithy.java.server.interceptors.RequestHook;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;

/**
 * The interceptors that apply to one operation, split by the hooks each one overrides.
 *
 * <p>Resolved once when the server is built. At request time a hook nobody overrides costs one bit test.
 */
final class InterceptorSet {

    enum Hook {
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
        READ_AFTER_INVOCATION("readAfterInvocation", OutputHook.class),
        MODIFY_BEFORE_SERIALIZATION("modifyBeforeSerialization", OutputHook.class),
        READ_BEFORE_SERIALIZATION("readBeforeSerialization", OutputHook.class),
        READ_AFTER_SERIALIZATION("readAfterSerialization", ResponseHook.class),
        MODIFY_BEFORE_TRANSMIT("modifyBeforeTransmit", ResponseHook.class),
        READ_BEFORE_TRANSMIT("readBeforeTransmit", ResponseHook.class),
        READ_AFTER_TRANSMIT("readAfterTransmit", ResponseHook.class),
        READ_AFTER_EXECUTION("readAfterExecution", CompletionHook.class);

        final Method method;
        final long bit;

        Hook(String name, Class<?> parameter) {
            this.bit = 1L << ordinal();
            try {
                this.method = ServerInterceptor.class.getMethod(name, parameter);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException("ServerInterceptor has no hook " + name, e);
            }
        }
    }

    /** Set when any interceptor wraps the handler. */
    static final long INTERCEPT_CALL = 1L << 62;

    static final long INPUT_HOOKS = Hook.READ_AFTER_DESERIALIZATION.bit | Hook.MODIFY_BEFORE_VALIDATION.bit
            | Hook.READ_AFTER_VALIDATION.bit
            | Hook.READ_BEFORE_AUTHORIZATION.bit
            | Hook.READ_AFTER_AUTHORIZATION.bit
            | INTERCEPT_CALL;
    static final long OUTCOME_HOOKS = Hook.READ_AFTER_INVOCATION.bit | Hook.MODIFY_BEFORE_SERIALIZATION.bit
            | Hook.READ_BEFORE_SERIALIZATION.bit;
    static final long RESPONSE_HOOKS = Hook.READ_AFTER_SERIALIZATION.bit | Hook.MODIFY_BEFORE_TRANSMIT.bit
            | Hook.READ_BEFORE_TRANSMIT.bit
            | Hook.READ_AFTER_TRANSMIT.bit;

    private static final ServerInterceptor[] NONE = new ServerInterceptor[0];

    private static final ClassValue<Long> OVERRIDES = new ClassValue<>() {
        @Override
        protected Long computeValue(Class<?> type) {
            long overrides = 0;
            for (var hook : Hook.values()) {
                if (MethodOverrides.overrides(type, ServerInterceptor.class, hook.method)) {
                    overrides |= hook.bit;
                }
            }
            return overrides;
        }
    };

    static final InterceptorSet EMPTY = new InterceptorSet(List.of());

    /** Union of the hooks any interceptor in this set overrides, plus {@link #INTERCEPT_CALL}. */
    final long mask;
    private final ServerInterceptor[][] byHook;
    /** Interceptors that wrap the handler, outermost first. */
    final ServerInterceptor[] wrappers;

    InterceptorSet(List<ServerInterceptor> interceptors) {
        var hooks = Hook.values();
        this.byHook = new ServerInterceptor[hooks.length][];
        long union = 0;
        for (var hook : hooks) {
            var selected = new ArrayList<ServerInterceptor>();
            for (var interceptor : interceptors) {
                if ((OVERRIDES.get(interceptor.getClass()) & hook.bit) != 0) {
                    selected.add(interceptor);
                }
            }
            byHook[hook.ordinal()] = selected.isEmpty() ? NONE : selected.toArray(ServerInterceptor[]::new);
            if (!selected.isEmpty()) {
                union |= hook.bit;
            }
        }
        var wrapping = new ArrayList<ServerInterceptor>();
        for (var interceptor : interceptors) {
            if (interceptor.interceptCalls()) {
                wrapping.add(interceptor);
            }
        }
        this.wrappers = wrapping.isEmpty() ? NONE : wrapping.toArray(ServerInterceptor[]::new);
        if (!wrapping.isEmpty()) {
            union |= INTERCEPT_CALL;
        }
        this.mask = union;
    }

    boolean has(Hook hook) {
        return (mask & hook.bit) != 0;
    }

    ServerInterceptor[] of(Hook hook) {
        return byHook[hook.ordinal()];
    }
}
