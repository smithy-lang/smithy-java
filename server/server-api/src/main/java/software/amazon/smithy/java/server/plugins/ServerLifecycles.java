/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The lifecycles of a resolved server in the order they start, and the one claim of the configuration that
 * carries them. No request reads this.
 *
 * <p>A resolved configuration backs one server or one in-process owner: whatever starts and stops its lifecycles
 * claims it first, and a second claim is refused. Resolve again for another server.
 */
public final class ServerLifecycles {

    /**
     * One lifecycle.
     *
     * @param id the full id of the contribution, such as {@code example.pool/connections}
     */
    public record Entry(String id, ServerLifecycle lifecycle) {
        public Entry {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(lifecycle, "lifecycle");
        }
    }

    private final List<Entry> entries;
    private final AtomicReference<String> claimedBy = new AtomicReference<>();

    private ServerLifecycles(List<Entry> entries) {
        this.entries = List.copyOf(entries);
    }

    /** The lifecycles of one configuration, in the order they start. Each call makes a claim of its own. */
    public static ServerLifecycles of(List<Entry> inStartOrder) {
        return new ServerLifecycles(inStartOrder);
    }

    /** The lifecycles in the order they start; they stop in the reverse. */
    public List<Entry> entries() {
        return entries;
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    /**
     * Claims the configuration for one owner.
     *
     * @param owner what claims it, for the message of a second claim
     * @throws IllegalStateException if it was claimed before
     */
    public void claim(String owner) {
        Objects.requireNonNull(owner, "owner");
        String first = claimedBy.compareAndExchange(null, owner);
        if (first != null) {
            throw new IllegalStateException("This configuration already backs " + first + ", and cannot also back "
                    + owner + ": a resolved configuration is for one server. Resolve the builder again for another.");
        }
    }
}
