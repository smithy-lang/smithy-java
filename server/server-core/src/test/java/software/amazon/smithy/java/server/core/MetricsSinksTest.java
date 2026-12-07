/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.metrics.MetricsLayout;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsSink;

class MetricsSinksTest {

    private final List<String> warnings = new ArrayList<>();

    @AfterEach
    void restore() {
        MetricsSinks.warning = MetricsSinks.LOGGING;
    }

    /** A record that is delivered at once with {@code open} children still open. */
    private static void deliverIncomplete(MetricsSink sink, int open) {
        var layout = MetricsLayout.of().childGrace(Duration.ZERO);
        var record = layout.open(sink);
        for (int i = 0; i < open; i++) {
            record.newChild();
        }
        layout.close(record);
    }

    @Test
    void everySinkGetsTheRecordWhateverAnotherThrows() {
        var first = new ArrayList<MetricsRecord>();
        var last = new ArrayList<MetricsRecord>();
        MetricsSink sinks = MetricsSinks.of(List.of(first::add, record -> {
            throw new IllegalStateException("sink");
        }, last::add));
        var record = MetricsRecord.open(sinks);
        record.close();
        assertThat(first).containsExactly(record);
        assertThat(last).containsExactly(record);
        assertThat(MetricsSinks.of(List.of())).isNull();
    }

    @Test
    void oneWarningStandsForTheIncompleteRecordsOfAWhile() {
        MetricsSinks.warning = (unclosed, others, site) -> warnings
                .add(unclosed + " open, " + others + " others, site " + (site == null ? "unknown" : "known"));
        var delivered = new ArrayList<MetricsRecord>();
        MetricsSink sinks = MetricsSinks.of(List.of(delivered::add));

        // A complete record says nothing.
        MetricsRecord.open(sinks).close();
        assertThat(warnings).isEmpty();

        // The first incomplete one is said; those that follow at once are counted, and still delivered.
        deliverIncomplete(sinks, 2);
        deliverIncomplete(sinks, 1);
        deliverIncomplete(sinks, 3);
        assertThat(warnings).containsExactly("2 open, 0 others, site unknown");
        assertThat(delivered).hasSize(4);
        assertThat(delivered.subList(1, 4)).allSatisfy(record -> assertThat(record.isComplete()).isFalse());
    }

    @Test
    void aWarningThatFailsDoesNotCostTheRecordItsDelivery() {
        MetricsSinks.warning = (unclosed, others, site) -> {
            throw new IllegalStateException("cannot say");
        };
        var delivered = new ArrayList<MetricsRecord>();
        deliverIncomplete(MetricsSinks.of(List.of(delivered::add)), 1);
        assertThat(delivered).hasSize(1);
    }
}
