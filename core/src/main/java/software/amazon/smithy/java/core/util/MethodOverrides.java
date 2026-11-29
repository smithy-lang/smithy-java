/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.core.util;

import java.lang.reflect.Method;

/**
 * Detects which default methods of an interface a class overrides.
 *
 * <p>Client and server interceptors have many hooks with empty defaults. Each runtime asks, once per interceptor
 * class, which hooks the class really implements, so that a hook nobody overrides is never called.
 */
public final class MethodOverrides {

    private MethodOverrides() {}

    /**
     * @param type the implementing class
     * @param declaring the interface that declares the method with a default
     * @param method the method as declared on {@code declaring}
     * @return true if {@code type} or one of its supertypes other than {@code declaring} implements the method
     */
    public static boolean overrides(Class<?> type, Class<?> declaring, Method method) {
        try {
            return type.getMethod(method.getName(), method.getParameterTypes()).getDeclaringClass() != declaring;
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(type.getName() + " has no " + method.getName(), e);
        }
    }
}
