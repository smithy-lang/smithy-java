/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import software.amazon.smithy.java.server.interceptors.ServerInterceptor;

/** Where a plugin declares what it contributes, while it assembles. Closed when {@code assemble} returns. */
public interface Contributions {

    /**
     * Contributes an interceptor: a whole {@link ServerInterceptor}, which takes part in the points whose hook
     * it overrides and is ordered separately at each. Its full id is {@code <plugin id>/<local id>}.
     *
     * @param localId a name no other contribution of this plugin has: letters, digits, {@code .}, {@code _},
     *        {@code -}
     * @return the binding, to say where the interceptor goes
     */
    InterceptorBinding interceptor(String localId, ServerInterceptor interceptor);
}
