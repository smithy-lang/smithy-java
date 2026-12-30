/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import software.amazon.smithy.java.metrics.MetricKind;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsDimension;
import software.amazon.smithy.java.metrics.MetricsGroup;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.MetricsVisitor;

/**
 * Writes one record at a time as events. Used by one thread at a time, and then again: it owns the buffers.
 *
 * <p>The entries of a record are visited once. A metric is written at once into a page, which has the metrics of one
 * event. Properties are only noted, because they can come after the metrics, and are written when each page is made into an
 * event. A group, and each different list of dimensions of the observations, has pages of its own.
 */
final class EmfWriter implements MetricsVisitor {

    /** An array with more values makes CloudWatch extract nothing from the event. */
    static final int MOST_VALUES = 100;
    /** How many pages are tried before the last one is. */
    private static final int MOST_TRIED = 64;
    private static final double LARGEST_VALUE = 0x1p360;
    private static final long DAY_MILLIS = 24 * 60 * 60 * 1000L;
    private static final long OLDEST_MILLIS = 14 * DAY_MILLIS;
    private static final long NEWEST_MILLIS = 2 * 60 * 60 * 1000L;
    /** A property needs quotes, a colon and a comma. A metric's definition needs its members' names and the unit. */
    private static final int MEMBER_OVERHEAD = 6;
    private static final int DEFINITION_OVERHEAD = 64;
    /** The longest double, such as -1.2345678901234567E-300, and a comma. */
    private static final int LONGEST_NUMBER = 26;
    private static final int OBJECT_OVERHEAD = 200;

    /** What the name of a member is. */
    private static final int METRIC = 1;
    private static final int OTHER = 2;
    /** A property whose name could not be written as it is. */
    private static final int REPLACED = 3;

    private static final MetricKind[] KINDS = MetricKind.values();
    private static final int NO_KIND = -1;
    /** An observation: it has no kind that anything can be chosen for. */
    private static final int OBSERVATION = KINDS.length;

    private static final byte[] START = ascii("{\"_aws\":{\"Timestamp\":");
    private static final byte[] LOG_GROUP = ascii(",\"LogGroupName\":");
    private static final byte[] DIRECTIVES = ascii(",\"CloudWatchMetrics\":[");
    private static final byte[] NAMESPACE = ascii("{\"Namespace\":");
    private static final byte[] DIMENSIONS = ascii(",\"Dimensions\":[");
    private static final byte[] METRICS = ascii("],\"Metrics\":[");
    private static final byte[] METRICS_END = ascii("]}");
    private static final byte[] METADATA_END = ascii("]}");
    private static final byte[] END = ascii("}\n");
    private static final byte[] NAME = ascii("{\"Name\":");
    private static final byte[] UNIT = ascii(",\"Unit\":\"");
    private static final byte[] DEFINITION_END = ascii("\"}");
    private static final byte[][] UNITS = units();

    private final EmfSink sink;
    /** From after the timestamp to the start of the directives. */
    private final byte[] afterTimestamp;
    private final byte[] directiveStart;
    private final int pageLimit;
    private final int timeDecimals;
    private final long timePower;

    private final JsonBuffer out = new JsonBuffer(4096);
    private final List<EmfPage> pages = new ArrayList<>();
    private int usedPages;
    /** The pages before this one have all the metrics that an event can have. */
    private int firstOpen;
    /** The page that the last metric went to. */
    private int lastPage;
    /** The metrics of all pages. */
    private final NameSet written = new NameSet();

    /** The properties of the record, and after them those of the group that is being written. */
    private String[] names = new String[32];
    private String[] values = new String[32];
    private int properties;
    private int recordProperties;

    /** The dimensions that a group or an observation adds. */
    private final List<String> addedNames = new ArrayList<>();
    private final List<String> addedValues = new ArrayList<>();
    /** The most there have been: the lists keep their memory. */
    private int mostAdded;

    /** For each of the sink's dimensions, its value in the root of the record's chain, or null. */
    private final String[] rootValues;
    private final String[] dimensionValues;
    private final boolean[] usable;

    /** The entry whose calls are being visited. */
    private int kind = NO_KIND;
    private String name;
    private MetricUnit unit;
    private double[] calls = new double[16];
    private int[] samples = new int[16];
    private int count;
    /** The sum of a time, which a double may not hold exactly. */
    private long nanos;

    /** Null if there are none, which is usual. */
    private Map<List<MetricsDimension>, Map<ObservationKey, Observed>> observations;

    private MetricsRecord record;
    private long timestamp;
    private boolean wrote;

    EmfWriter(EmfSink sink) {
        this.sink = sink;
        var buffer = new JsonBuffer(256);
        if (sink.logGroupName != null) {
            buffer.write(LOG_GROUP);
            buffer.writeString(sink.logGroupName);
        }
        buffer.write(DIRECTIVES);
        afterTimestamp = Arrays.copyOf(buffer.bytes, buffer.length);
        buffer.length = 0;
        buffer.write(NAMESPACE);
        buffer.writeString(sink.namespace);
        buffer.write(DIMENSIONS);
        directiveStart = Arrays.copyOf(buffer.bytes, buffer.length);
        pageLimit = sink.maxEventBytes / 2;
        rootValues = new String[sink.dimensionNames.length];
        dimensionValues = new String[sink.dimensionNames.length];
        usable = new boolean[sink.dimensionNames.length];
        switch (sink.timeUnit) {
            case MICROSECONDS -> {
                timeDecimals = 3;
                timePower = 1_000L;
            }
            case MILLISECONDS -> {
                timeDecimals = 6;
                timePower = 1_000_000L;
            }
            default -> {
                timeDecimals = 9;
                timePower = 1_000_000_000L;
            }
        }
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[][] units() {
        var names = new byte[MetricUnit.values().length][];
        for (MetricUnit unit : MetricUnit.values()) {
            names[unit.ordinal()] = ascii(switch (unit) {
                case ONE -> "Count";
                case PERCENT -> "Percent";
                case BITS -> "Bits";
                case BYTES -> "Bytes";
                case KILOBYTES -> "Kilobytes";
                case MEGABYTES -> "Megabytes";
                case GIGABYTES -> "Gigabytes";
                case TERABYTES -> "Terabytes";
                case MICROSECONDS -> "Microseconds";
                case MILLISECONDS -> "Milliseconds";
                case SECONDS -> "Seconds";
                // A part of a whole has no unit in CloudWatch. As a percentage it would be another number.
                case RATIO -> "None";
                // Never used: written in the sink's unit of time.
                case NANOSECONDS -> "None";
            });
        }
        return names;
    }

    // ---- the record

    void write(MetricsRecord record) {
        this.record = record;
        wrote = false;
        long now = System.currentTimeMillis();
        timestamp = record.startTime().toEpochMilli();
        if (!isAccepted(timestamp, now)) {
            sink.problems.report(Problem.TIMESTAMP, null, null);
            timestamp = now;
        }
        readRoot();

        record.forEach(this);
        recordProperties = properties;
        writeEntries();
        boolean hasProperties = properties != 0;

        for (MetricsGroup group : record.groups()) {
            addGroup(group);
            boolean before = wrote;
            wrote = false;
            record.forEach(group, this);
            writeEntries();
            if (!wrote && properties > recordProperties) {
                // Text only, which is kept too.
                writeEvent(page(0));
                clearPages();
            }
            wrote |= before;
            properties = recordProperties;
            addedNames.clear();
            addedValues.clear();
        }
        if (!wrote && hasProperties) {
            writeEvent(page(0));
            clearPages();
        }
    }

    /** CloudWatch does not publish a metric that is older than 14 days or more than 2 hours ahead. */
    static boolean isAccepted(long timestamp, long now) {
        return timestamp >= now - OLDEST_MILLIS && timestamp <= now + NEWEST_MILLIS;
    }

    /** Background work has no operation of its own. It is counted under that of the request it was started from. */
    private void readRoot() {
        if (rootValues.length == 0) {
            return;
        }
        if (record.parent() == null) {
            Arrays.fill(rootValues, null);
            return;
        }
        MetricsRecord root = record.root();
        // The request may still be running. Its properties are read together, as they are written.
        synchronized (root) {
            for (int i = 0; i < rootValues.length; i++) {
                rootValues[i] = root.property(sink.dimensionNames[i]);
            }
        }
    }

    private void addGroup(MetricsGroup group) {
        addDimension("Group", group.name());
        for (var attribute : group.attributes().entrySet()) {
            // Apart from the record's own: the attributes of a dependency can well be called Service and Operation.
            addDimension("Group." + attribute.getKey(), attribute.getValue());
        }
    }

    private void addDimension(String name, String value) {
        int same = addedNames.indexOf(name);
        if (same >= 0 && addedValues.get(same).equals(value)) {
            return;
        }
        addedNames.add(name);
        addedValues.add(value);
        mostAdded = Math.max(mostAdded, addedNames.size());
    }

    /** Writes what was visited last: metrics, and then observations with dimensions. */
    private void writeEntries() {
        endEntry();
        var observed = observations;
        observations = null;
        if (observed != null) {
            var plain = observed.remove(List.<MetricsDimension>of());
            if (plain != null) {
                writeObserved(plain);
            }
        }
        writePages();
        if (observed == null) {
            return;
        }
        int added = addedNames.size();
        for (var entry : observed.entrySet()) {
            for (MetricsDimension dimension : entry.getKey()) {
                addDimension(dimension.name(), dimension.value());
            }
            writeObserved(entry.getValue());
            writePages();
            addedNames.subList(added, addedNames.size()).clear();
            addedValues.subList(added, addedValues.size()).clear();
        }
    }

    private void writeObserved(Map<ObservationKey, Observed> metrics) {
        for (var metric : metrics.entrySet()) {
            Observed observed = metric.getValue();
            for (int i = 0; i < observed.count; i++) {
                call(OBSERVATION, metric.getKey().name, observed.values[i], observed.samples[i], metric.getKey().unit);
            }
            endEntry();
        }
    }

    private void writePages() {
        for (int i = 0; i < usedPages; i++) {
            writeEvent(pages.get(i));
        }
        clearPages();
    }

    private void clearPages() {
        for (int i = 0; i < usedPages; i++) {
            pages.get(i).clear();
        }
        usedPages = 0;
        firstOpen = 0;
        written.clear();
    }

    private EmfPage page(int index) {
        if (index == pages.size()) {
            pages.add(new EmfPage());
        }
        usedPages = Math.max(usedPages, index + 1);
        return pages.get(index);
    }

    /**
     * Makes this ready for the next record, without a reference to this one.
     *
     * @return roughly how many bytes this holds
     */
    long reset() {
        record = null;
        name = null;
        Arrays.fill(names, null);
        Arrays.fill(values, null);
        Arrays.fill(rootValues, null);
        Arrays.fill(dimensionValues, null);
        properties = 0;
        recordProperties = 0;
        long size =
                out.bytes.length + names.length * 8L + calls.length * 12L + mostAdded * 16L + written.capacity() * 5L;
        for (EmfPage page : pages) {
            size += page.capacity();
        }
        return size;
    }

    // ---- visiting

    @Override
    public Set<MetricKind> wantsCalls() {
        return sink.wantsCalls();
    }

    @Override
    public void count(String name, double sum, int samples, MetricUnit unit) {
        visit(MetricKind.COUNT, name, sum, samples, unit);
    }

    @Override
    public void time(String name, long totalNanos, int samples, MetricUnit firstUnit) {
        visit(MetricKind.TIME, name, totalNanos, samples, MetricUnit.NANOSECONDS);
        nanos += totalNanos;
    }

    @Override
    public void level(String name, double sum, int samples, MetricUnit unit) {
        visit(MetricKind.LEVEL, name, sum, samples, unit);
    }

    @Override
    public void property(String name, String value) {
        if (name.equals(Text.METADATA)) {
            sink.problems.report(Problem.PROPERTY_RESERVED, name, null);
            return;
        }
        if (properties == names.length) {
            names = Arrays.copyOf(names, properties * 2);
            values = Arrays.copyOf(values, properties * 2);
        }
        names[properties] = name;
        values[properties++] = value;
    }

    @Override
    public void observation(
            String name,
            double value,
            int samples,
            MetricUnit unit,
            List<MetricsDimension> dimensions
    ) {
        if (observations == null) {
            observations = new LinkedHashMap<>();
        }
        observations.computeIfAbsent(dimensions, d -> new LinkedHashMap<>())
                .computeIfAbsent(new ObservationKey(name, unit), k -> new Observed())
                .add(value, samples);
    }

    private record ObservationKey(String name, MetricUnit unit) {}

    private static final class Observed {
        double[] values = new double[1];
        int[] samples = new int[1];
        int count;

        void add(double value, int samples) {
            if (count == values.length) {
                values = Arrays.copyOf(values, count * 2);
                this.samples = Arrays.copyOf(this.samples, count * 2);
            }
            values[count] = value;
            this.samples[count++] = samples;
        }
    }

    /** One call of an entry, or its sum. The calls of an entry are visited one after the other. */
    private void visit(MetricKind kind, String name, double sum, int samples, MetricUnit unit) {
        // For the sum of an entry, or for one call that has several samples.
        if (samples > 1 && !record.keepsCalls(kind) && sink.publish(kind, name).needsCalls()) {
            sink.problems.report(Problem.CALLS_NOT_KEPT, name, null);
        }
        call(kind.ordinal(), name, sum, samples, unit);
    }

    private void call(int kind, String name, double sum, int samples, MetricUnit unit) {
        if (kind != this.kind || !name.equals(this.name)) {
            endEntry();
            this.kind = kind;
            this.name = name;
            this.unit = unit;
        }
        if (!Double.isFinite(sum)) {
            sink.problems.report(Problem.VALUE, name, null);
            return;
        }
        if (count == calls.length) {
            calls = Arrays.copyOf(calls, count * 2);
            this.samples = Arrays.copyOf(this.samples, count * 2);
        }
        calls[count] = sum;
        this.samples[count++] = samples;
    }

    /** All the calls of an entry have been visited: it is written into the first page that has room for it. */
    private void endEntry() {
        if (count != 0) {
            if (Text.isMetricName(name)) {
                writeMetric(kind == OBSERVATION ? EmfPublish.VALUES : sink.publish(KINDS[kind], name));
            } else {
                sink.problems.report(Problem.METRIC_NAME, name, null);
            }
        }
        kind = NO_KIND;
        count = 0;
        nanos = 0;
    }

    private void writeMetric(EmfPublish publish) {
        if (publish.needsCalls()) {
            leaveOutIllegalValues();
            if (count == 0) {
                return;
            }
        }
        switch (publish) {
            case SUM -> writeSum();
            case VALUES -> writeValues();
            case STATISTICS -> writeStatistics();
            case VALUES_AND_COUNTS -> writeValuesAndCounts();
        }
    }

    // ---- metrics

    /** In the unit in which it is written. */
    private boolean isLegal(double value) {
        return Math.abs(unit == MetricUnit.NANOSECONDS ? value / timePower : value) <= LARGEST_VALUE;
    }

    /** Of single calls, only those that CloudWatch would refuse are left out. */
    private void leaveOutIllegalValues() {
        int legal = 0;
        for (int i = 0; i < count; i++) {
            if (isLegal(mean(i))) {
                calls[legal] = calls[i];
                samples[legal++] = samples[i];
            } else {
                sink.problems.report(Problem.VALUE, name, null);
            }
        }
        count = legal;
    }

    private void writeSum() {
        if (kind == MetricKind.TIME.ordinal()) {
            startMetric(0, LONGEST_NUMBER).targets.writeScaled(nanos, timeDecimals, timePower);
            endMetric();
            return;
        }
        double sum = 0;
        for (int i = 0; i < count; i++) {
            sum += calls[i];
        }
        if (isLegal(sum)) {
            writeSingle(sum);
        } else {
            sink.problems.report(Problem.VALUE, name, null);
        }
    }

    private void writeSingle(double value) {
        writeNumber(startMetric(0, LONGEST_NUMBER).targets, value);
        endMetric();
    }

    private void endMetric() {
        pages.get(lastPage).endMetric();
    }

    /** The value of one sample. A ratio is recorded as it is over all samples, everything else as their sum. */
    private double mean(int call) {
        return samples[call] == 1 || unit == MetricUnit.RATIO ? calls[call] : calls[call] / samples[call];
    }

    private void writeValues() {
        if (count == 1 && samples[0] == 1) {
            writeSingle(calls[0]);
            return;
        }
        long total = 0;
        for (int i = 0; i < count; i++) {
            calls[i] = mean(i);
            if (samples[i] > MOST_VALUES) {
                sink.problems.report(Problem.SAMPLES_CUT, name, null);
                samples[i] = MOST_VALUES;
            }
            total += samples[i];
        }
        int call = 0;
        int written = 0;
        int page = 0;
        while (total > 0) {
            int size = (int) Math.min(total, MOST_VALUES);
            EmfPage to = startMetric(page, size * LONGEST_NUMBER + 2L);
            page = lastPage + 1;
            to.targets.write('[');
            for (int i = 0; i < size; i++) {
                if (i != 0) {
                    to.targets.write(',');
                }
                writeNumber(to.targets, calls[call]);
                if (++written == samples[call]) {
                    written = 0;
                    call++;
                }
            }
            to.targets.write(']');
            endMetric();
            total -= size;
        }
    }

    private void writeStatistics() {
        if (count == 1 && samples[0] == 1) {
            writeSingle(calls[0]);
            return;
        }
        double max = Double.NEGATIVE_INFINITY;
        double min = Double.POSITIVE_INFINITY;
        double sum = 0;
        long total = 0;
        for (int i = 0; i < count; i++) {
            max = Math.max(max, mean(i));
            min = Math.min(min, mean(i));
            sum += calls[i];
            total += samples[i];
        }
        if (!isLegal(sum)) {
            sink.problems.report(Problem.VALUE, name, null);
            return;
        }
        JsonBuffer to = startMetric(0, OBJECT_OVERHEAD).targets;
        to.write('{');
        writeStatistics(to, max, min, total, sum);
        endMetric();
    }

    private static final byte[] MAX = ascii("\"Max\":");
    private static final byte[] MIN = ascii(",\"Min\":");
    private static final byte[] COUNT = ascii(",\"Count\":");
    private static final byte[] SUM = ascii(",\"Sum\":");
    private static final byte[] VALUES = ascii("{\"Values\":[");
    private static final byte[] COUNTS = ascii("],\"Counts\":[");

    private void writeStatistics(JsonBuffer to, double max, double min, long total, double sum) {
        to.write(MAX);
        writeNumber(to, max);
        to.write(MIN);
        writeNumber(to, min);
        to.write(COUNT);
        to.writeLong(total);
        to.write(SUM);
        writeNumber(to, sum);
        to.write('}');
    }

    private void writeValuesAndCounts() {
        if (count == 1 && samples[0] == 1) {
            writeSingle(calls[0]);
            return;
        }
        var counts = new LinkedHashMap<Double, Long>();
        for (int i = 0; i < count; i++) {
            // Adding zero makes one value of the two zeros.
            counts.merge(mean(i) + 0.0, (long) samples[i], Long::sum);
        }
        var all = new ArrayList<>(counts.entrySet());
        int page = 0;
        for (int from = 0; from < all.size(); from += MOST_VALUES) {
            var part = all.subList(from, Math.min(all.size(), from + MOST_VALUES));
            double max = Double.NEGATIVE_INFINITY;
            double min = Double.POSITIVE_INFINITY;
            double sum = 0;
            long total = 0;
            for (var value : part) {
                max = Math.max(max, value.getKey());
                min = Math.min(min, value.getKey());
                sum += value.getKey() * value.getValue();
                total += value.getValue();
            }
            if (!isLegal(sum)) {
                sink.problems.report(Problem.VALUE, name, null);
                continue;
            }
            EmfPage in = startMetric(page, 2L * part.size() * LONGEST_NUMBER + OBJECT_OVERHEAD);
            page = lastPage + 1;
            JsonBuffer to = in.targets;
            to.write(VALUES);
            for (int i = 0; i < part.size(); i++) {
                if (i != 0) {
                    to.write(',');
                }
                writeNumber(to, part.get(i).getKey());
            }
            to.write(COUNTS);
            for (int i = 0; i < part.size(); i++) {
                if (i != 0) {
                    to.write(',');
                }
                to.writeLong(part.get(i).getValue());
            }
            to.write(']');
            to.write(',');
            writeStatistics(to, max, min, total, sum);
            endMetric();
        }
    }

    /** Writes a value in the unit of its definition. */
    private void writeNumber(JsonBuffer to, double value) {
        if (unit == MetricUnit.NANOSECONDS) {
            to.writeScaled(value, timeDecimals, timePower);
        } else {
            to.writeDouble(value);
        }
    }

    /**
     * Writes the definition of the current metric and the name of its target.
     *
     * @param from the first page that may be used
     * @param bytes at most how long the value is
     * @return the page to write the value to
     */
    private EmfPage startMetric(int from, long bytes) {
        if (from == 0 && written.add(name, METRIC) != 0) {
            sink.problems.report(Problem.SAME_NAME, name, null);
        }
        // The name is there twice, and each of its characters can need an escape.
        long needed = bytes + 4L * name.length() + DEFINITION_OVERHEAD + MEMBER_OVERHEAD;
        while (firstOpen < usedPages && pages.get(firstOpen).metrics == EmfPage.MOST_METRICS) {
            firstOpen++;
        }
        int index = Math.max(from, firstOpen);
        EmfPage page = page(index);
        boolean alone = isDimension(name);
        int tried = 0;
        while (alone ? page.metrics != 0 : !page.hasRoomFor(name, needed, pageLimit)) {
            // Large metrics fill pages before they have a hundred. Not every one of very many pages is tried.
            index = ++tried == MOST_TRIED ? Math.max(index + 1, usedPages - 1) : index + 1;
            page = page(index);
        }
        lastPage = index;
        page.alone = alone;
        page.metricNames[page.metrics] = name;
        page.names.add(name, METRIC);
        JsonBuffer definitions = page.definitions;
        if (page.metrics++ != 0) {
            definitions.write(',');
        }
        definitions.write(NAME);
        int start = definitions.length;
        definitions.writeString(name);
        int end = definitions.length;
        definitions.write(UNIT);
        definitions.write(UNITS[(unit == MetricUnit.NANOSECONDS ? sink.timeUnit : unit).ordinal()]);
        definitions.write(DEFINITION_END);
        page.targets.write(',');
        page.targets.write(definitions.bytes, start, end - start);
        page.targets.write(':');
        return page;
    }

    private boolean isDimension(String name) {
        for (String dimension : sink.dimensionNames) {
            if (dimension.equals(name)) {
                return true;
            }
        }
        return !addedNames.isEmpty() && addedNames.contains(name);
    }

    // ---- events

    private void writeEvent(EmfPage page) {
        writeEvent(page, 0, page.metrics);
    }

    /** Writes some of the metrics of a page, or none, as one event, or as more if there is no room for the dimensions. */
    private void writeEvent(EmfPage page, int from, int to) {
        out.length = 0;
        out.write(START);
        out.writeLong(timestamp);
        out.write(afterTimestamp);
        int targets = 0;
        if (from == to) {
            out.write(METADATA_END);
            for (int i = 0; i < addedNames.size(); i++) {
                writeProperty(page, 0, addedNames.get(i), addedValues.get(i));
            }
        } else {
            targets = page.targetEnd(to - 1) - page.targetStart(from);
            if (!addedDimensionsAreLegal(page)) {
                sink.problems.report(Problem.OWN_DIMENSIONS, addedNames.get(addedNames.size() - 1), null);
                return;
            }
            if (!writeDirective(page, from, to)) {
                if (to - from == 1) {
                    sink.problems.report(Problem.OWN_DIMENSIONS, page.metricNames[from], null);
                    return;
                }
                int middle = (from + to) >>> 1;
                page.keepNames(from, middle, METRIC);
                writeEvent(page, from, middle);
                page.keepNames(middle, to, METRIC);
                writeEvent(page, middle, to);
                return;
            }
        }
        for (int i = recordProperties; i < properties; i++) {
            writeProperty(page, targets, names[i], values[i]);
        }
        for (int i = 0; i < recordProperties; i++) {
            writeProperty(page, targets, names[i], values[i]);
        }
        for (int i = 0; i < sink.constantNames.length; i++) {
            writeProperty(page, targets, sink.constantNames[i], sink.constantValues[i]);
        }
        if (targets != 0) {
            out.write(page.targets.bytes, page.targetStart(from), targets);
        }
        out.write(END);
        wrote = true;
        try {
            sink.destination.write(out.bytes, 0, out.length);
        } catch (Throwable t) {
            sink.problems.report(Problem.WRITE, null, t);
        }
    }

    /**
     * Writes the directive and the dimensions.
     *
     * @return false if there is no room for the dimensions beside so many metrics
     */
    private boolean writeDirective(EmfPage page, int from, int to) {
        int definitions = page.definitionEnd(to - 1) - page.definitionStart(from);
        int targets = page.targetEnd(to - 1) - page.targetStart(from);
        findDimensions(page);
        int start = out.length;
        out.write(directiveStart);
        writeSets();
        if (tooLarge(definitions + targets)) {
            if (to - from > 1) {
                return false;
            }
            // Very long values and a low limit, even for one metric. Its sets are left out, those with the longest value first.
            do {
                int longest = longestDimension();
                if (longest < 0) {
                    return false;
                }
                sink.problems.report(Problem.DIMENSION, sink.dimensionNames[longest], null);
                usable[longest] = false;
                leaveOutUnusedDimensions();
                out.length = start;
                out.write(directiveStart);
                writeSets();
            } while (tooLarge(definitions + targets));
        }
        out.write(METRICS);
        out.write(page.definitions.bytes, page.definitionStart(from), definitions);
        out.write(METRICS_END);
        out.write(METADATA_END);
        for (int i = 0; i < addedNames.size(); i++) {
            writeProperty(page, targets, addedNames.get(i), addedValues.get(i));
        }
        // Before the other properties: these must be there.
        for (int i = 0; i < usable.length; i++) {
            if (usable[i] && !addedNames.contains(sink.dimensionNames[i])) {
                writeProperty(page, targets, sink.dimensionNames[i], dimensionValues[i]);
            }
        }
        return true;
    }

    /** The one of the sink's dimensions that takes most room, or -1 if none is used. */
    private int longestDimension() {
        int longest = -1;
        for (int i = 0; i < usable.length; i++) {
            if (usable[i] && (longest < 0 || dimensionValues[i].length() > dimensionValues[longest].length())) {
                longest = i;
            }
        }
        return longest;
    }

    private boolean addedDimensionsAreLegal(EmfPage page) {
        int size = addedNames.size();
        if (size > EmfSink.MOST_DIMENSIONS) {
            return false;
        }
        for (int i = 0; i < size; i++) {
            String name = addedNames.get(i);
            if (!Text.isDimensionName(name)
                    || !Text.isDimensionValue(addedValues.get(i))
                    || page.names.get(name) == METRIC
                    || addedNames.indexOf(name) != i) {
                return false;
            }
        }
        return true;
    }

    /** Finds the value of each of the sink's dimensions in the order in which properties win. */
    private void findDimensions(EmfPage page) {
        for (int i = 0; i < usable.length; i++) {
            String name = sink.dimensionNames[i];
            int added = addedNames.isEmpty() ? -1 : addedNames.indexOf(name);
            String value = added >= 0 ? addedValues.get(added) : property(name);
            if (value == null) {
                value = rootValues[i];
            }
            if (value == null) {
                value = constant(name);
            }
            dimensionValues[i] = value;
            usable[i] = value != null;
            if (value != null && (!Text.isDimensionValue(value) || page.names.get(name) == METRIC)) {
                usable[i] = false;
                sink.problems.report(Problem.DIMENSION, name, null);
            }
        }
        leaveOutUnusedDimensions();
    }

    /** A dimension that is only in sets that cannot be used needs no room. It is still a property. */
    private void leaveOutUnusedDimensions() {
        for (int i = 0; i < usable.length; i++) {
            usable[i] = usable[i] && isInUsableSet(i);
        }
    }

    private boolean isInUsableSet(int dimension) {
        for (int[] set : sink.dimensionSets) {
            if (isUsable(set)) {
                for (int member : set) {
                    if (member == dimension) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private String property(String name) {
        for (int i = recordProperties; i < properties; i++) {
            if (names[i].equals(name)) {
                return values[i];
            }
        }
        for (int i = 0; i < recordProperties; i++) {
            if (names[i].equals(name)) {
                return values[i];
            }
        }
        return null;
    }

    private String constant(String name) {
        for (int i = 0; i < sink.constantNames.length; i++) {
            if (sink.constantNames[i].equals(name)) {
                return sink.constantValues[i];
            }
        }
        return null;
    }

    /** Writes the sets that can be used, each with the added dimensions, or the added dimensions alone. */
    private void writeSets() {
        boolean any = false;
        Set<Set<String>> seen = null;
        for (int[] set : sink.dimensionSets) {
            if (!isUsable(set)) {
                continue;
            }
            if (!addedNames.isEmpty()) {
                // An added dimension can also be in the set, so the size and equal sets are not known before.
                var whole = new HashSet<>(addedNames);
                for (int dimension : set) {
                    whole.add(sink.dimensionNames[dimension]);
                }
                if (whole.size() > EmfSink.MOST_DIMENSIONS) {
                    sink.problems.report(Problem.DIMENSION, addedNames.get(0), null);
                    continue;
                }
                if (seen == null) {
                    seen = new HashSet<>();
                }
                if (!seen.add(whole)) {
                    continue;
                }
            }
            if (any) {
                out.write(',');
            }
            any = true;
            writeSet(set);
        }
        if (!any) {
            writeSet(new int[0]);
        }
    }

    private boolean isUsable(int[] set) {
        for (int dimension : set) {
            if (!usable[dimension]) {
                return false;
            }
        }
        return true;
    }

    private void writeSet(int[] set) {
        out.write('[');
        boolean comma = false;
        for (int dimension : set) {
            String name = sink.dimensionNames[dimension];
            if (!addedNames.isEmpty() && addedNames.contains(name)) {
                continue;
            }
            if (comma) {
                out.write(',');
            }
            comma = true;
            out.writeString(name);
        }
        for (int i = 0; i < addedNames.size(); i++) {
            if (comma) {
                out.write(',');
            }
            comma = true;
            out.writeString(addedNames.get(i));
        }
        out.write(']');
    }

    /** Whether the event would be too large with the metrics and the dimensions, before anything else is added to it. */
    private boolean tooLarge(int metrics) {
        long needed =
                (long) out.length + metrics + METRICS.length + METRICS_END.length + METADATA_END.length + END.length;
        for (int i = 0; i < addedNames.size(); i++) {
            needed += Text.escapedLength(addedNames.get(i)) + Text.escapedLength(addedValues.get(i)) + MEMBER_OVERHEAD;
        }
        for (int i = 0; i < usable.length; i++) {
            // One that was added too is there once.
            if (usable[i] && !addedNames.contains(sink.dimensionNames[i])) {
                needed += Text.escapedLength(sink.dimensionNames[i]) + Text.escapedLength(dimensionValues[i])
                        + MEMBER_OVERHEAD;
            }
        }
        return needed > sink.maxEventBytes;
    }

    /** @param targets how many bytes the values of the metrics take, which are written after the properties */
    private void writeProperty(EmfPage page, int targets, String name, String value) {
        int before = page.names.add(name, OTHER);
        if (before != 0) {
            // Otherwise it is a property that is overridden, by the group's for example.
            if (before != OTHER) {
                sink.problems.report(Problem.PROPERTY_HIDDEN, name, null);
            }
            return;
        }
        int start = out.length;
        long room = (long) sink.maxEventBytes - start - targets - END.length;
        // Each character is one byte at least. This also keeps a huge text from being written to be thrown away.
        if ((long) name.length() + value.length() + MEMBER_OVERHEAD <= room) {
            out.write(',');
            if (!out.writeString(name) && page.names.add(Text.wellFormed(name), REPLACED) != 0) {
                out.length = start;
                sink.problems.report(Problem.PROPERTY_HIDDEN, name, null);
                return;
            }
            out.write(':');
            out.writeString(value);
            if (out.length - start <= room) {
                return;
            }
            out.length = start;
        }
        sink.problems.report(Problem.PROPERTY_SIZE, name, null);
    }
}
