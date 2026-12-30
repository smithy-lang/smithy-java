/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

/**
 * How the calls that a record has for one name become the value of a CloudWatch metric.
 *
 * <p>{@link #SUM} and {@link #VALUES} write what the
 * <a href="https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/CloudWatch_Embedded_Metric_Format_Specification.html">
 * published specification</a> of the format allows: a number or an array of numbers. {@link #STATISTICS} and
 * {@link #VALUES_AND_COUNTS} write an object, which is <b>not part of the published specification</b>. They are never a
 * default. Other software writes them (the OpenTelemetry Collector's EMF exporter does), but check that your metrics
 * arrive before you rely on them.
 */
public enum EmfPublish {
    /** One number for each record: the sum of the calls. The default for counts. */
    SUM,

    /**
     * The value of each call, as a number or an array of numbers, so CloudWatch can calculate percentiles,
     * unless a value is negative. The default
     * for times and levels: three calls of 10 ms are three latencies of 10 ms and not one of 30 ms.
     *
     * <p>An array has at most 100 values. More go to further events, so none is lost. A call that was recorded with a
     * number of samples is written as its mean, once for each sample but at most 100 times. If it had more samples, a log
     * says so.
     */
    VALUES,

    /**
     * An object with {@code Max}, {@code Min}, {@code Count} and {@code Sum}, or a number if there is one sample.
     * CloudWatch cannot calculate percentiles from it. Not part of the published specification.
     */
    STATISTICS,

    /**
     * An object with {@code Values} and {@code Counts}, in which equal values are written once, and the members of
     * {@link #STATISTICS}; or a number if there is one sample. It has at most 100 different values, and more go to further
     * events. It keeps the number of samples of a call, however large. Not part of the published specification.
     */
    VALUES_AND_COUNTS;

    /** Whether the single calls are needed, and not only their sum. */
    boolean needsCalls() {
        return this != SUM;
    }
}
