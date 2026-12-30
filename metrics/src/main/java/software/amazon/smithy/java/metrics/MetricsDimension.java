/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

import java.util.Objects;

/**
 * What a value is about, such as {@code Table=Orders}. See {@link MetricsRecord#addObservation}.
 */
public record MetricsDimension(String name, String value) {
    public MetricsDimension {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(value, "value");
    }
}
