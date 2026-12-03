/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.List;
import software.amazon.smithy.java.server.Service;

/**
 * What a plugin can see while it assembles. Immutable: the set of active plugins and every setting are final
 * before any plugin assembles, so no plugin sees a value another plugin later changes.
 */
public interface PluginContext {

    /** The name of the instance being assembled; empty for the plugin's server-wide instance. */
    String instanceName();

    /** The operations the instance is for; {@link OperationScope#ALL} for the server-wide instance. */
    OperationScope scope();

    /**
     * Whether the feature was declared for this instance. A plugin that provides two features and was activated
     * by one of them contributes only for what was declared.
     */
    boolean declares(Feature<?> feature);

    /**
     * The settings of a feature this plugin provides, for this instance: what the application gave, else the
     * feature's defaults. Never null, also for a feature that was not declared for this instance.
     *
     * @throws IllegalArgumentException if this plugin does not provide the feature
     */
    <S> S settings(Feature<S> feature);

    /** The final value of a server setting. */
    <T> T setting(ServerSetting<T> setting);

    /** The services the server hosts, for plugins that read their models. */
    List<Service> services();

    /** Whether a plugin is active. For optional integration: this looks, and never activates. */
    boolean isActive(String pluginId);

    /** Whether a feature is declared for some instance. This looks, and never activates. */
    boolean isActive(Feature<?> feature);
}
