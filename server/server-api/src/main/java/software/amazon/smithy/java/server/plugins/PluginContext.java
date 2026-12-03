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

    /** The final value of a server setting. */
    <T> T setting(ServerSetting<T> setting);

    /** The services the server hosts, for plugins that read their models. */
    List<Service> services();

    /** Whether a plugin is active. For optional integration: this looks, and never activates. */
    boolean isActive(String pluginId);
}
