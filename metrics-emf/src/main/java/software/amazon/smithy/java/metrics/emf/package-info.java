/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * Writes unit-of-work metrics in the Amazon CloudWatch embedded metric format (EMF): a line of JSON for each
 * {@link software.amazon.smithy.java.metrics.MetricsRecord}, or more if it is large and none if it is empty. CloudWatch
 * Logs extracts metrics from it, and it stays searchable as a log event. Start with
 * {@link software.amazon.smithy.java.metrics.emf.EmfSink}.
 */
package software.amazon.smithy.java.metrics.emf;
