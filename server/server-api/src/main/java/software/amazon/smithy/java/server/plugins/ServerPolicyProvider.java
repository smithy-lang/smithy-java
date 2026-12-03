/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

/**
 * Makes the {@link ServerPolicy} of one distribution. Found with {@link java.util.ServiceLoader}, or given in an
 * explicit {@link PluginEnvironment}.
 *
 * <p>A policy governs a server only because the server states the policy's id: being on the classpath gives a
 * policy no authority. Any number of providers with different ids may be present; the one whose id the server
 * states is asked for its policy, and the others are never called. Two providers with one id fail the build.
 */
public interface ServerPolicyProvider {

    /** The id of the policy this provider makes. Constant, and read without making the policy. */
    String id();

    /**
     * Called once for each resolution of a server that states this provider's id. Anything it reads (a property,
     * a file) it reads here, once. The policy it returns has the id of {@link #id()}.
     */
    ServerPolicy policy(PolicyContext context);
}
