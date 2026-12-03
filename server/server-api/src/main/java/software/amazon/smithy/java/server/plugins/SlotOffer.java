/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

/** A plugin's offer to own a {@link Slot}. */
public interface SlotOffer {

    /**
     * The plugin still works if another owner is chosen: the offer is then dropped and reported. Without this,
     * losing the slot fails the build, because a plugin that needs to be the owner must not be left half working.
     */
    SlotOffer optional();
}
