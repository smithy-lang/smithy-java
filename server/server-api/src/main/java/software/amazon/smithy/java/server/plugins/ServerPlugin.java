/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

/**
 * A named unit that hands the server a list of contributions when the server is resolved. A plugin never touches
 * the builder: it declares what it contributes and where, and one resolver puts the contributions of all plugins
 * and the application's own registrations in order.
 *
 * <p>Given to the builder with {@code ServerBuilder.addPlugin}.
 */
public interface ServerPlugin {

    /** Constant metadata. Must not start threads, open connections or read the environment. */
    PluginDescriptor descriptor();

    /**
     * Called once each time a server is resolved with this plugin. Constructs objects and declares them, and
     * acquires nothing. Everything it constructs must be new on each call, so that two servers resolved from one
     * builder share nothing of the plugin's but the plugin object. It must depend only on what it is given.
     */
    void assemble(PluginContext context, Contributions out);
}
