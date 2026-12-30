/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.metrics.MetricKind;
import software.amazon.smithy.java.metrics.MetricsLayout;
import software.amazon.smithy.java.metrics.MetricsLeak;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsSink;

class MetricsSinksTest {

    private final List<String> warnings = new ArrayList<>();

    @AfterEach
    void restore() {
        MetricsSinks.warning = MetricsSinks.LOGGING;
        MetricsSinks.leakWarning = MetricsSinks.LOGGING_LEAKS;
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

    /** A sink that asks for the calls of one kind. */
    private static MetricsSink asking(MetricKind kind, AtomicInteger asked) {
        return new MetricsSink() {
            @Override
            public void accept(MetricsRecord record) {}

            @Override
            public Set<MetricKind> wantsCalls() {
                asked.incrementAndGet();
                return Set.of(kind);
            }
        };
    }

    @Test
    void whatAnySinkWantsIsAskedOnceAndKeptForAll() {
        var asked = new AtomicInteger();
        var sinks = MetricsSinks.of(List.of(
                asking(MetricKind.TIME, asked),
                record -> {},
                asking(MetricKind.COUNT, asked)));
        for (int i = 0; i < 3; i++) {
            assertThat(sinks.wantsCalls()).containsExactlyInAnyOrder(MetricKind.TIME, MetricKind.COUNT);
        }
        assertThat(asked).hasValue(2);
        assertThat(MetricsSinks.of(List.of(record -> {})).wantsCalls()).isEmpty();
    }

    @Test
    void oneWarningStandsForTheIncompleteRecordsOfAWhile() {
        // Whether the site is known depends on whether the child was among those watched.
        MetricsSinks.warning = (unclosed, others, site) -> warnings.add(unclosed + " open, " + others + " others");
        var delivered = new ArrayList<MetricsRecord>();
        MetricsSink sinks = MetricsSinks.of(List.of(delivered::add));

        // A complete record says nothing.
        MetricsRecord.open(sinks).close();
        assertThat(warnings).isEmpty();

        // The first incomplete one is said; those that follow at once are counted, and still delivered.
        deliverIncomplete(sinks, 2);
        deliverIncomplete(sinks, 1);
        deliverIncomplete(sinks, 3);
        assertThat(warnings).containsExactly("2 open, 0 others");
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

    /** A sink that is told of leaks and answers with {@code reported}. */
    private static MetricsSink told(List<MetricsLeak> leaks, boolean reported) {
        return new MetricsSink() {
            @Override
            public void accept(MetricsRecord record) {}

            @Override
            public boolean leaked(MetricsLeak leak) {
                leaks.add(leak);
                return reported;
            }
        };
    }

    @Test
    void theServerLogsALeakThatNoSinkReports() {
        var logged = new ArrayList<MetricsLeak>();
        MetricsSinks.leakWarning = logged::add;
        var leak = new MetricsLeak(true, new Throwable("made here"), 1, 1);
        var seen = new ArrayList<MetricsLeak>();
        MetricsSink failing = new MetricsSink() {
            @Override
            public void accept(MetricsRecord record) {}

            @Override
            public boolean leaked(MetricsLeak leak) {
                throw new IllegalStateException("sink");
            }
        };

        assertThat(MetricsSinks.of(List.of(record -> {}, failing, told(seen, false))).leaked(leak)).isTrue();
        assertThat(seen).containsExactly(leak);
        assertThat(logged).containsExactly(leak);

        // One that reports it is enough, and the others are still told.
        assertThat(MetricsSinks.of(List.of(told(seen, true), told(seen, false))).leaked(leak)).isTrue();
        assertThat(seen).hasSize(3);
        assertThat(logged).hasSize(1);
    }
}
