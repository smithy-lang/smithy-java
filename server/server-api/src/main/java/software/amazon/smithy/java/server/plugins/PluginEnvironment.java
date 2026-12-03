/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.ServiceLoader;

/**
 * Where a resolution finds the plugins and the policy providers it may use. By default they are discovered with {@link ServiceLoader};
 * an explicit environment supplies them instead, for tests and for embedders. A plugin that is found is only
 * available: nothing is activated by being present.
 *
 * <p>An explicit environment is marked as such in the report. It gives its caller no authority: what the server
 * states applies to it exactly as to the classpath.
 */
public final class PluginEnvironment {

    private final List<ServerPlugin> plugins;
    private final List<ServerPolicyProvider> policyProviders;
    private final boolean explicit;

    private PluginEnvironment(
            List<ServerPlugin> plugins,
            List<ServerPolicyProvider> policyProviders,
            boolean explicit
    ) {
        this.plugins = List.copyOf(plugins);
        this.policyProviders = List.copyOf(policyProviders);
        this.explicit = explicit;
    }

    /** The plugins found with {@link ServiceLoader} through the class loader of {@link ServerPlugin}. */
    public static PluginEnvironment discovered() {
        var found = new ArrayList<ServerPlugin>();
        for (var plugin : ServiceLoader.load(ServerPlugin.class, ServerPlugin.class.getClassLoader())) {
            found.add(plugin);
        }
        var policies = new ArrayList<ServerPolicyProvider>();
        for (var provider : ServiceLoader.load(ServerPolicyProvider.class,
                ServerPolicyProvider.class.getClassLoader())) {
            policies.add(provider);
        }
        return new PluginEnvironment(found, policies, false);
    }

    /** These plugins and nothing discovered. With none: only what the builder was given. */
    public static PluginEnvironment isolated(ServerPlugin... plugins) {
        return isolated(List.of(plugins));
    }

    /** These plugins, no policy provider, and nothing discovered. */
    public static PluginEnvironment isolated(List<ServerPlugin> plugins) {
        return isolated(plugins, List.of());
    }

    /**
     * These plugins and policy providers, and nothing discovered. The environment supplies providers; it cannot
     * state a policy id for the server or take one away. A server that states an id cannot be resolved in an
     * environment without a provider of that id, and a server that states none has no policy here either,
     * whatever providers it is given.
     */
    public static PluginEnvironment isolated(List<ServerPlugin> plugins, List<ServerPolicyProvider> policyProviders) {
        for (var plugin : plugins) {
            Objects.requireNonNull(plugin, "plugin");
        }
        for (var provider : policyProviders) {
            Objects.requireNonNull(provider, "provider");
        }
        return new PluginEnvironment(plugins, policyProviders, true);
    }

    /** The plugins that are available, in no order that matters. */
    public List<ServerPlugin> plugins() {
        return plugins;
    }

    /** The policy providers that are present, in no order that matters. */
    public List<ServerPolicyProvider> policyProviders() {
        return policyProviders;
    }

    /** Whether the plugins were supplied, and not discovered. */
    public boolean isExplicit() {
        return explicit;
    }
}
