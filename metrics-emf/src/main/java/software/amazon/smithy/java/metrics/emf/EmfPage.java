/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

import java.util.Arrays;

/** The metrics of one event, while the record is still being read. Reused. */
final class EmfPage {

    /** A log event with more is not extracted at all. */
    static final int MOST_METRICS = 100;

    /** The members of {@code Metrics}, with commas between them. */
    final JsonBuffer definitions = new JsonBuffer(1024);
    /** The metrics' values as members of the event, each after a comma. */
    final JsonBuffer targets = new JsonBuffer(512);
    final NameSet names = new NameSet();
    int metrics;
    /** The name of each metric, and where its definition and its target end: a page that is too large is split. */
    final String[] metricNames = new String[MOST_METRICS];
    private final int[] definitionEnds = new int[MOST_METRICS];
    private final int[] targetEnds = new int[MOST_METRICS];
    /** Its one metric has the name of a dimension, which would take that dimension from every other metric here. */
    boolean alone;

    boolean hasRoomFor(String name, long bytes, int limit) {
        return metrics == 0
                || !alone && metrics < MOST_METRICS && size() + bytes <= limit && names.get(name) == 0;
    }

    int size() {
        return definitions.length + targets.length;
    }

    /** The metric that was started last has its value now. */
    void endMetric() {
        definitionEnds[metrics - 1] = definitions.length;
        targetEnds[metrics - 1] = targets.length;
    }

    /** Where the definition of a metric starts, without the comma before it. */
    int definitionStart(int metric) {
        return metric == 0 ? 0 : definitionEnds[metric - 1] + 1;
    }

    int definitionEnd(int metric) {
        return definitionEnds[metric];
    }

    int targetStart(int metric) {
        return metric == 0 ? 0 : targetEnds[metric - 1];
    }

    int targetEnd(int metric) {
        return targetEnds[metric];
    }

    /** Forgets everything but the names of some of the metrics, for an event with only those. */
    void keepNames(int from, int to, int mark) {
        names.clear();
        for (int i = from; i < to; i++) {
            names.add(metricNames[i], mark);
        }
    }

    void clear() {
        Arrays.fill(metricNames, 0, metrics, null);
        definitions.length = 0;
        targets.length = 0;
        names.clear();
        metrics = 0;
        alone = false;
    }

    /** The memory this holds, roughly. */
    int capacity() {
        return definitions.bytes.length + targets.bytes.length + names.capacity() * 5 + MOST_METRICS * 12;
    }
}
