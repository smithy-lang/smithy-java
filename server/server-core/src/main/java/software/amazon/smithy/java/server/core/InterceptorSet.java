/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.util.Arrays;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;

/**
 * The interceptors that apply to one operation, split by the hooks each one overrides.
 *
 * <p>Resolved once when the server is built. At request time a hook nobody overrides costs one bit test.
 */
final class InterceptorSet {

    enum Hook {
        READ_BEFORE_EXECUTION,
        MODIFY_BEFORE_ROUTING,
        READ_AFTER_ROUTING,
        READ_BEFORE_AUTHENTICATION,
        READ_AFTER_AUTHENTICATION,
        READ_BEFORE_DESERIALIZATION,
        READ_AFTER_DESERIALIZATION,
        MODIFY_BEFORE_VALIDATION,
        READ_AFTER_VALIDATION,
        READ_BEFORE_AUTHORIZATION,
        READ_AFTER_AUTHORIZATION,
        READ_AFTER_INVOCATION,
        MODIFY_BEFORE_SERIALIZATION,
        READ_BEFORE_SERIALIZATION,
        READ_AFTER_SERIALIZATION,
        MODIFY_BEFORE_TRANSMIT,
        READ_BEFORE_TRANSMIT,
        READ_AFTER_TRANSMIT,
        READ_AFTER_EXECUTION;

        final long bit;

        Hook() {
            this.bit = 1L << ordinal();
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

    static final InterceptorSet EMPTY = new InterceptorSet(noHooks(), NONE);

    /** Union of the hooks any interceptor in this set overrides, plus {@link #INTERCEPT_CALL}. */
    final long mask;
    private final ServerInterceptor[][] byHook;
    /** Interceptors that wrap the handler, outermost first. */
    final ServerInterceptor[] wrappers;

    /**
     * @param byHook for each hook by ordinal, the interceptors that run there, already in order; a hook nobody
     *        overrides has an empty array
     * @param wrappers the interceptors that wrap the handler, outermost first
     */
    InterceptorSet(ServerInterceptor[][] byHook, ServerInterceptor[] wrappers) {
        long union = 0;
        for (var hook : Hook.values()) {
            if (byHook[hook.ordinal()].length != 0) {
                union |= hook.bit;
            }
        }
        if (wrappers.length != 0) {
            union |= INTERCEPT_CALL;
        }
        this.byHook = byHook;
        this.wrappers = wrappers;
        this.mask = union;
    }

    /** The shared empty array, which every hook nobody overrides has. */
    static ServerInterceptor[] none() {
        return NONE;
    }

    static ServerInterceptor[][] noHooks() {
        var byHook = new ServerInterceptor[Hook.values().length][];
        Arrays.fill(byHook, NONE);
        return byHook;
    }

    boolean has(Hook hook) {
        return (mask & hook.bit) != 0;
    }

    ServerInterceptor[] of(Hook hook) {
        return byHook[hook.ordinal()];
    }
}
