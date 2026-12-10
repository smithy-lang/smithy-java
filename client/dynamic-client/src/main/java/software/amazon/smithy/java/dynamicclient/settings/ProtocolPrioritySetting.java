/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.dynamicclient.settings;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import software.amazon.smithy.java.client.core.ClientContext;
import software.amazon.smithy.java.client.core.ClientSetting;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.shapes.ToShapeId;

/**
 * Sets the priority ordered list of protocols a dynamic client uses to pick a protocol when the service has more
 * than one protocol trait with an available implementation.
 *
 * <p>The client uses the first protocol in the list that the service supports and that has an available
 * implementation. Supported protocols that aren't in the list come after the listed protocols, ordered by shape ID.
 * A protocol set explicitly with {@code protocol(...)} always takes precedence over this list.
 */
public interface ProtocolPrioritySetting<B extends ClientSetting<B>> extends ClientSetting<B> {
    /**
     * Priority ordered list of protocol trait shape IDs.
     *
     * <p>This is the same key as {@link ClientContext#PROTOCOL_PRIORITY}.
     */
    Context.Key<List<ShapeId>> PROTOCOL_PRIORITY = ClientContext.PROTOCOL_PRIORITY;

    /**
     * Set the priority ordered list of protocol trait shape IDs used to pick a protocol.
     *
     * <p>When no list is set, the client has no preferred protocols of its own and orders the protocols the
     * service supports by shape ID, though a plugin can supply a list (for example, an AWS plugin supplies one for
     * AWS services). A list set here takes precedence over a list supplied by a plugin. The default order may change
     * between releases; to always use a specific protocol, set it explicitly with {@code protocol(...)}.
     *
     * @param protocols Protocol trait shape IDs, from most to least preferred.
     * @return the builder.
     */
    default B protocolPriority(List<? extends ToShapeId> protocols) {
        Objects.requireNonNull(protocols, "protocols cannot be null");
        List<ShapeId> ids = new ArrayList<>(protocols.size());
        for (var protocol : protocols) {
            ids.add(Objects.requireNonNull(protocol, "protocols cannot contain null").toShapeId());
        }
        return putConfig(PROTOCOL_PRIORITY, Collections.unmodifiableList(ids));
    }
}
