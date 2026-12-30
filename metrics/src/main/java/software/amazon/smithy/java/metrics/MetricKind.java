/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.util.Set;

/**
 * The kinds of metric that are added up, and whose individual calls a record can keep. See
 * {@link MetricsSink#wantsCalls()}.
 */
public enum MetricKind {
    // In the order of MetricKey.COUNT, TIME and LEVEL.
    COUNT,
    TIME,
    LEVEL;

    /** A bit for each kind in the set. */
    static int mask(Set<MetricKind> kinds) {
        int mask = 0;
        if (!kinds.isEmpty()) {
            for (MetricKind kind : kinds) {
                mask |= 1 << kind.ordinal();
            }
        }
        return mask;
    }
}
