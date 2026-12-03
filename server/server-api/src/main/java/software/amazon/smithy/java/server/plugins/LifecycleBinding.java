/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

/**
 * Says when a lifecycle starts relative to others. Lifecycles stop in the reverse of the order they start in.
 * This order is its own, and has nothing to do with the order of interceptors.
 */
public interface LifecycleBinding {

    /**
     * This lifecycle starts after another, named by its full contribution id, such as
     * {@code example.pool/connections}. The other must be contributed, or the build fails; naming it activates
     * nothing.
     */
    LifecycleBinding startAfter(String lifecycleContributionId);

    /** As {@link #startAfter}, and no rule if the other is not contributed. */
    LifecycleBinding startAfterIfPresent(String lifecycleContributionId);
}
