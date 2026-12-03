/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.example;

import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.PolicyContext;
import software.amazon.smithy.java.server.plugins.ServerPolicy;
import software.amazon.smithy.java.server.plugins.ServerPolicyProvider;
import software.amazon.smithy.java.server.plugins.ServerSetting;

/**
 * A policy: what a platform decides for every server that runs on it. A real one ships in the platform's own
 * library, with the plugins it requires; here it sits beside the application to be read.
 *
 * <p>A policy governs a server only because the server states its id. This example's service states it: the
 * code generator is told {@code "policy": "example.standard"} in {@code smithy-build.json}, so the generated
 * {@code BeerService} carries the id and no server that hosts it builds without this policy. A builder can state
 * it too, with {@code policy("example.standard")}, and a deployment with
 * {@code -Dsmithy.java.server.policy=example.standard}. A policy that is on the classpath and that nothing states
 * has no authority.
 */
public final class ExamplePolicy implements ServerPolicyProvider {

    @Override
    public String id() {
        return "example.standard";
    }

    @Override
    public ServerPolicy policy(PolicyContext context) {
        return ServerPolicy.builder("example.standard", "1")
                // Always bound, and nothing on the application's builder takes it out.
                .require(ServedByPlugin.ID)
                // Last to touch the response, after every band: no other plugin's header replaces it.
                .pinLast(Point.MODIFY_BEFORE_TRANSMIT, ServedByPlugin.ID + "/header")
                // The application cannot serve these operations without authentication.
                .lock(ServerSetting.AUTHENTICATION_DISABLED, false)
                .build();
    }
}
