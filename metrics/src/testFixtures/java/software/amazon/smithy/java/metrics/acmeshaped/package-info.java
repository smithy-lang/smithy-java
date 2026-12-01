/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * For tests only: a copy of the <em>shape</em> of Acme's metrics types, and a bridge to them in both directions.
 * This repository does not depend on Acme, and the real bridge is written elsewhere; these classes show that
 * it is thin, and are what the tests and the benchmarks of a write-through
 * {@link software.amazon.smithy.java.metrics.MetricsWriterFactory} run against.
 *
 * <p>The shape: {@link software.amazon.smithy.java.metrics.acmeshaped.AcmeMetrics} is
 * {@code com.example.acme.metrics.Metrics} method for method, with
 * {@link software.amazon.smithy.java.metrics.acmeshaped.AcmeUnit} for {@code javax.measure.unit.Unit},
 * {@link software.amazon.smithy.java.metrics.acmeshaped.AcmeGroup} for {@code Group} and
 * {@link software.amazon.smithy.java.metrics.acmeshaped.AcmeDimension} for {@code Dimension};
 * {@link software.amazon.smithy.java.metrics.acmeshaped.AcmeMetricsFactory} is {@code MetricsFactory}.
 * {@link software.amazon.smithy.java.metrics.acmeshaped.RecordingAcmeMetrics} behaves as Acme's
 * {@code DefaultMetrics} does over a reporter.
 *
 * <p>The bridge: {@link software.amazon.smithy.java.metrics.acmeshaped.AcmeWriter} makes a request's unit of
 * work a {@code AcmeMetrics} that is written straight through;
 * {@link software.amazon.smithy.java.metrics.acmeshaped.WriterBackedAcmeMetrics} is a {@code AcmeMetrics}
 * over any {@link software.amazon.smithy.java.metrics.MetricsWriter}, for a library that takes the Acme type.
 */
package software.amazon.smithy.java.metrics.acmeshaped;
