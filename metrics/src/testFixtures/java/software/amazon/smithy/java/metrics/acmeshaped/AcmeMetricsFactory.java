/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.acmeshaped;

/** The shape of {@code com.example.acme.metrics.MetricsFactory}: each call starts a new, unrelated record. */
public interface AcmeMetricsFactory {
    AcmeMetrics newMetrics();
}
