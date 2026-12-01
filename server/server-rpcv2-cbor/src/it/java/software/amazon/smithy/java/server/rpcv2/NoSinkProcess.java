/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2;

import java.time.Duration;
import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.server.core.InProcessExchange;

/**
 * Run by {@code ServerMetricsTest} in a JVM of its own: an application that uses two of the server's metric names
 * for its own metrics, in other units, and then runs a server that has no metrics sink. It must not refer to
 * anything that makes the server's keys, which is why it is a class of its own.
 */
final class NoSinkProcess {

    private NoSinkProcess() {}

    public static void main(String[] args) {
        // The server's Fault is a count of requests; this application counts something else under the name.
        var mine = CountKey.of("Fault", MetricUnit.BYTES);
        var time = CountKey.of("Time", MetricUnit.SECONDS);
        var record = MetricsRecord.open(r -> {});
        record.addCount(mine, 5);
        record.addCount(time, 1);
        record.close();
        var pipeline = ServerPipelineTest.pipeline(
                ServerPipelineTest.service(),
                b -> b.requestTimeout(Duration.ofSeconds(30)));
        var response = InProcessExchange.call(pipeline, ServerPipelineTest.scalars("ok"));
        System.out.println("NO-SINK-OK " + response.statusCode());
        System.exit(response.statusCode() == 200 && record.count(mine) == 5 ? 0 : 1);
    }
}
