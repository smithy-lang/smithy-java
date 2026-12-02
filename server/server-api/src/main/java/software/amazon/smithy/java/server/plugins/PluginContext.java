/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.List;
import software.amazon.smithy.java.server.Service;

/** What a plugin can see while it assembles. Immutable. */
public interface PluginContext {

    /** The services the server hosts, for plugins that read their models. */
    List<Service> services();
}
