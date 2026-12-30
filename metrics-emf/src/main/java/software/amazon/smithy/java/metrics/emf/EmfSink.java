/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReferenceArray;
import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.metrics.LevelKey;
import software.amazon.smithy.java.metrics.MetricKey;
import software.amazon.smithy.java.metrics.MetricKind;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.metrics.PropertyKey;
import software.amazon.smithy.java.metrics.TimeKey;

/**
 * Writes each record in the Amazon CloudWatch embedded metric format: a line of JSON from which CloudWatch Logs extracts
 * the metrics, and in which every property can be searched.
 *
 * <pre>{@code
 * Server.builder()
 *         .addService(service)
 *         .addMetricsSink(EmfSink.create("BeerService"))
 *         .build();
 * }</pre>
 *
 * <p>Without other settings a sink writes to standard output, uses the dimensions {@code Service} and {@code Operation}
 * as the server records them, publishes the sum of a count and each value of a time and a level, and writes times in
 * milliseconds.
 *
 * <p>A sink never throws from {@link #accept}. What CloudWatch would reject is split, or left out with a warning in the log
 * {@code software.amazon.smithy.java.metrics.emf}. A sink can be used by many threads and by many servers.
 */
public final class EmfSink implements MetricsSink {

    /** The largest event: a batch of CloudWatch Logs has 1,048,576 bytes, and 26 of them for each event. */
    static final int LARGEST_EVENT = 1_048_576 - 26;
    static final int SMALLEST_LIMIT = 16 * 1024;
    static final int MOST_DIMENSIONS = 30;
    /** Slots are this far apart, so that two threads do not write to one cache line: 128 bytes of references. */
    private static final int SLOT_SPACING = 32;
    /** Writers that have grown beyond this many bytes are not kept. */
    private static final int LARGEST_KEPT = 64 * 1024;

    final String namespace;
    final String logGroupName;
    /** The names of all dimensions, once each. */
    final String[] dimensionNames;
    /** The sets, as positions in {@link #dimensionNames}. */
    final int[][] dimensionSets;
    final String[] constantNames;
    final String[] constantValues;
    final EmfPublish[] publishKind;
    /** What was chosen for single names of each kind, or null. */
    final Map<String, EmfPublish>[] publishName;
    final MetricUnit timeUnit;
    final EmfDestination destination;
    final int maxEventBytes;
    final ProblemLog problems = new ProblemLog();
    private final Set<MetricKind> wantsCalls;
    /**
     * Writers that are not in use. A thread takes one from its slot and puts it back. Requests run on virtual threads, one
     * for each, so a ThreadLocal would never be used twice.
     */
    private final AtomicReferenceArray<EmfWriter> writers;

    @SuppressWarnings({"unchecked", "rawtypes"})
    private EmfSink(Builder builder) {
        namespace = builder.namespace;
        logGroupName = builder.logGroupName;
        var sets = builder.dimensionSets == null ? List.of(List.of("Service", "Operation")) : builder.dimensionSets;
        var names = new ArrayList<String>();
        dimensionSets = new int[sets.size()][];
        for (int i = 0; i < dimensionSets.length; i++) {
            List<String> set = sets.get(i);
            dimensionSets[i] = new int[set.size()];
            for (int j = 0; j < set.size(); j++) {
                int at = names.indexOf(set.get(j));
                if (at < 0) {
                    at = names.size();
                    names.add(set.get(j));
                }
                dimensionSets[i][j] = at;
            }
        }
        dimensionNames = names.toArray(String[]::new);
        constantNames = builder.properties.keySet().toArray(String[]::new);
        constantValues = builder.properties.values().toArray(String[]::new);

        var kinds = MetricKind.values();
        publishKind = new EmfPublish[kinds.length];
        publishName = new Map[kinds.length];
        var wanted = EnumSet.noneOf(MetricKind.class);
        for (MetricKind kind : kinds) {
            EmfPublish publish = builder.publishKind.get(kind);
            publishKind[kind.ordinal()] = publish;
            var chosen = builder.publishName.get(kind);
            publishName[kind.ordinal()] = chosen == null ? null : Map.copyOf(chosen);
            if (publish.needsCalls() || chosen != null && chosen.values().stream().anyMatch(EmfPublish::needsCalls)) {
                wanted.add(kind);
            }
        }
        wantsCalls = Set.copyOf(wanted);
        timeUnit = builder.timeUnit;
        destination = builder.destination;
        maxEventBytes = builder.maxEventBytes;
        int slots = Integer.highestOneBit(Runtime.getRuntime().availableProcessors()) * 4;
        writers = new AtomicReferenceArray<>(slots * SLOT_SPACING);

        // Half of an event is for metrics. What every event repeats must leave room for the rest of the properties.
        long fixed = fixedBytes();
        if (fixed > maxEventBytes / 4) {
            throw new IllegalArgumentException(
                    "The namespace, the dimension sets and the properties of the sink take up to "
                            + fixed + " bytes in each event, which is more than a quarter of the limit of "
                            + maxEventBytes);
        }
    }

    /** How many bytes the sink's own settings take in an event, with a little for what is around them. */
    private long fixedBytes() {
        var json = new JsonBuffer(1024);
        json.writeString(namespace);
        json.writeString(logGroupName == null ? "" : logGroupName);
        for (int[] set : dimensionSets) {
            for (int name : set) {
                json.writeString(dimensionNames[name]);
                json.write(',');
            }
            json.write("[],".getBytes(StandardCharsets.US_ASCII));
        }
        for (int i = 0; i < constantNames.length; i++) {
            json.writeString(constantNames[i]);
            json.write(':');
            json.writeString(constantValues[i]);
            json.write(',');
        }
        return json.length + 256L;
    }

    /**
     * A sink with the default settings, which writes to standard output.
     *
     * @param namespace the CloudWatch namespace of the metrics, such as the name of the application
     * @throws IllegalArgumentException if CloudWatch does not accept the namespace
     */
    public static EmfSink create(String namespace) {
        return builder(namespace).build();
    }

    /**
     * @param namespace the CloudWatch namespace of the metrics, such as the name of the application
     * @throws IllegalArgumentException if CloudWatch does not accept the namespace
     */
    public static Builder builder(String namespace) {
        return new Builder(namespace);
    }

    /** The kinds that have a name that is not published as its sum. By default times and levels. */
    @Override
    public Set<MetricKind> wantsCalls() {
        return wantsCalls;
    }

    @Override
    public void accept(MetricsRecord record) {
        try {
            long id = Thread.currentThread().threadId();
            int slot = (int) (id ^ id >>> 16) * SLOT_SPACING & writers.length() - 1;
            EmfWriter writer = writers.getAndSet(slot, null);
            if (writer == null) {
                writer = new EmfWriter(this);
            }
            writer.write(record);
            // Not in a finally block: a writer that failed half way is not used again.
            if (writer.reset() <= LARGEST_KEPT) {
                writers.set(slot, writer);
            }
        } catch (Throwable t) {
            problems.report(Problem.FAILURE, null, t);
        }
    }

    EmfPublish publish(MetricKind kind, String name) {
        var chosen = publishName[kind.ordinal()];
        if (chosen != null) {
            EmfPublish publish = chosen.get(name);
            if (publish != null) {
                return publish;
            }
        }
        return publishKind[kind.ordinal()];
    }

    @Override
    public String toString() {
        return "EmfSink[" + namespace + "]";
    }

    /** Settings of an {@link EmfSink}. */
    public static final class Builder {
        private final String namespace;
        private String logGroupName;
        private List<List<String>> dimensionSets;
        private final Map<String, String> properties = new LinkedHashMap<>();
        private final Map<MetricKind, EmfPublish> publishKind = new EnumMap<>(MetricKind.class);
        private final Map<MetricKind, Map<String, EmfPublish>> publishName = new EnumMap<>(MetricKind.class);
        private MetricUnit timeUnit = MetricUnit.MILLISECONDS;
        private EmfDestination destination = EmfDestination.standardOutput();
        private int maxEventBytes = LARGEST_EVENT;

        private Builder(String namespace) {
            Objects.requireNonNull(namespace, "namespace");
            if (!Text.isNamespace(namespace)) {
                throw new IllegalArgumentException(
                        "A namespace is 1 to 255 of the characters A-Z a-z 0-9 . - _ / # : and "
                                + "space, not only spaces, and does not start with a colon: \"" + namespace + "\"");
            }
            if (namespace.startsWith("AWS/")) {
                throw new IllegalArgumentException("Namespaces that start with AWS/ are for the services of AWS: "
                        + namespace);
            }
            this.namespace = namespace;
            publishKind.put(MetricKind.COUNT, EmfPublish.SUM);
            publishKind.put(MetricKind.TIME, EmfPublish.VALUES);
            publishKind.put(MetricKind.LEVEL, EmfPublish.VALUES);
        }

        /**
         * Adds a dimension set: the names of properties. The first call replaces the default, which is one set of
         * {@code Service} and {@code Operation}. A call with no names adds the set without dimensions, which
         * aggregates over everything.
         *
         * <p>CloudWatch makes, and charges for, a metric for each set, each metric name and each combination of
         * values. Do not use a property that has very many values, such as a request id.
         *
         * <p>A set is used for a record that has all of its properties. If there is no such set the metrics are published
         * without dimensions. A property that a record from {@code newUnitOfWork()} does not have is taken from the
         * record at the root of its chain.
         *
         * @throws IllegalArgumentException if there are more than 30 names, a name is there twice, or CloudWatch does not
         *         accept a name
         */
        public Builder dimensions(String... names) {
            var set = List.of(names);
            if (set.size() > MOST_DIMENSIONS) {
                throw new IllegalArgumentException("A dimension set has at most " + MOST_DIMENSIONS + " dimensions: "
                        + set.size());
            }
            if (new HashSet<>(set).size() != set.size()) {
                throw new IllegalArgumentException("A dimension is in the set twice: " + set);
            }
            for (String name : set) {
                if (!Text.isDimensionName(name)) {
                    throw new IllegalArgumentException("The name of a dimension is 1 to " + Text.LONGEST_DIMENSION_NAME
                            + " printable ASCII characters, is not blank or _aws, and does not start with a colon: \""
                            + name + "\"");
                }
            }
            if (dimensionSets == null) {
                dimensionSets = new ArrayList<>();
            }
            // The same set twice would count everything twice.
            if (dimensionSets.stream().noneMatch(other -> new HashSet<>(other).equals(new HashSet<>(set)))) {
                dimensionSets.add(set);
            }
            return this;
        }

        /** Adds a set of the names of these keys. See {@link #dimensions(String...)}. */
        public Builder dimensions(PropertyKey first, PropertyKey... others) {
            // One at least, or a call without arguments would fit two methods.
            var names = new String[others.length + 1];
            names[0] = first.name();
            for (int i = 0; i < others.length; i++) {
                names[i + 1] = others[i].name();
            }
            return dimensions(names);
        }

        /**
         * A property that every event has, such as the stage or the region. It can be a dimension. A record's own property of
         * the same name wins.
         */
        public Builder property(String name, String value) {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(value, "value");
            if (name.equals(Text.METADATA)) {
                throw new IllegalArgumentException("The name _aws is reserved by the format");
            }
            properties.put(name, value);
            return this;
        }

        /** How the metrics of a kind are published, if nothing else was chosen for their name. */
        public Builder publish(MetricKind kind, EmfPublish publish) {
            publishKind.put(Objects.requireNonNull(kind, "kind"), Objects.requireNonNull(publish, "publish"));
            return this;
        }

        /**
         * How one metric is published.
         *
         * <p>Records keep single calls for a whole kind. If one count is published as its values, records keep the calls of
         * all counts, which takes memory for each second and later call.
         */
        public Builder publish(MetricKind kind, String name, EmfPublish publish) {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(publish, "publish");
            publishName.computeIfAbsent(kind, k -> new HashMap<>()).put(name, publish);
            return this;
        }

        /**
         * How one metric is published. See {@link #publish(MetricKind, String, EmfPublish)}.
         *
         * @throws IllegalArgumentException if the key is that of a property
         */
        public Builder publish(MetricKey key, EmfPublish publish) {
            MetricKind kind = switch (key) {
                case CountKey k -> MetricKind.COUNT;
                case TimeKey k -> MetricKind.TIME;
                case LevelKey k -> MetricKind.LEVEL;
                case PropertyKey k -> throw new IllegalArgumentException("A property is not a metric: " + key);
            };
            return publish(kind, key.name(), publish);
        }

        /**
         * The unit in which all times are written. The default is {@code MILLISECONDS}. It is one unit for all, whatever
         * unit a time was recorded in, because CloudWatch keeps the values of a metric apart by unit.
         *
         * @param unit {@code MICROSECONDS}, {@code MILLISECONDS} or {@code SECONDS}: CloudWatch has no nanoseconds
         */
        public Builder timeUnit(MetricUnit unit) {
            switch (unit) {
                case MICROSECONDS, MILLISECONDS, SECONDS -> timeUnit = unit;
                default -> throw new IllegalArgumentException("Not a unit of time that CloudWatch has: " + unit);
            }
            return this;
        }

        /** Where the events go. The default is {@link EmfDestination#standardOutput()}. */
        public Builder destination(EmfDestination destination) {
            this.destination = Objects.requireNonNull(destination, "destination");
            return this;
        }

        /**
         * The largest event in bytes, with its newline. The default is the limit of CloudWatch Logs. Set a lower one if
         * something on the way there breaks long lines, as some log drivers for containers do. A record that needs more is
         * split into several events, and each has the properties again.
         *
         * @param bytes 16,384 to 1,048,550
         */
        public Builder maxEventBytes(int bytes) {
            if (bytes < SMALLEST_LIMIT || bytes > LARGEST_EVENT) {
                throw new IllegalArgumentException("The limit of an event is " + SMALLEST_LIMIT + " to " + LARGEST_EVENT
                        + " bytes: " + bytes);
            }
            maxEventBytes = bytes;
            return this;
        }

        /**
         * The log group, written into each event. Only the TCP and UDP input of the CloudWatch agent needs it. With
         * standard output, whatever collects the output chooses the log group.
         */
        public Builder logGroupName(String name) {
            if (!Text.isLogGroupName(Objects.requireNonNull(name, "name"))) {
                throw new IllegalArgumentException("The name of a log group is 1 to 512 of the characters "
                        + "A-Z a-z 0-9 . - _ / # and does not start with aws/: \"" + name + "\"");
            }
            logGroupName = name;
            return this;
        }

        /**
         * @throws IllegalArgumentException if the settings that each event repeats take more than a quarter of the largest
         *         event
         */
        public EmfSink build() {
            return new EmfSink(this);
        }
    }
}
