/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.metrics.MetricKind;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsDimension;
import software.amazon.smithy.java.metrics.MetricsGroup;
import software.amazon.smithy.java.metrics.MetricsRecord;
import software.amazon.smithy.java.metrics.PropertyKey;
import tools.jackson.databind.JsonNode;

class EmfSinkTest {

    private static final String ROUTED = "[[\"Service\",\"Operation\"]]";

    private final Events events = new Events();
    private final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    private final Logger logger = Logger.getLogger("software.amazon.smithy.java.metrics.emf");
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            logged.add(record);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    };

    @BeforeEach
    void listen() {
        logger.addHandler(handler);
        logger.setUseParentHandlers(false);
    }

    @AfterEach
    void stopListening() {
        logger.removeHandler(handler);
        logger.setUseParentHandlers(true);
        events.verify();
    }

    private EmfSink.Builder builder() {
        return EmfSink.builder("Beer").destination(events);
    }

    private static void record(EmfSink sink, Consumer<MetricsRecord> writes) {
        try (var record = MetricsRecord.open(sink)) {
            writes.accept(record);
        }
    }

    private static Consumer<MetricsRecord> routed(Consumer<MetricsRecord> writes) {
        return record -> {
            record.addProperty("Service", "BeerService");
            record.addProperty("Operation", "GetBeer");
            writes.accept(record);
        };
    }

    private void write(EmfSink.Builder builder, Consumer<MetricsRecord> writes) {
        record(builder.build(), routed(writes));
    }

    private void assertLogged(Problem... problems) {
        var texts = logged.stream().map(LogRecord::getMessage).toList();
        assertEquals(problems.length, texts.size(), texts::toString);
        for (int i = 0; i < problems.length; i++) {
            assertTrue(texts.get(i).startsWith(problems[i].text), texts::toString);
        }
    }

    // ---- defaults

    @Test
    void writesARecordWithTheDefaults() {
        long before = System.currentTimeMillis();
        write(builder(), r -> {
            r.addCount("Items", 2);
            r.addCount("Items", 3);
            r.addTime("Pour", Duration.ofMillis(10));
            r.addTimeNanos("Pour", 20_500_000);
            r.addLevel("Queue", 7);
            r.addProperty("Tier", "Gold \"1\"\n");
        });
        JsonNode event = events.only();
        assertEquals("Beer", Events.directive(event).get("Namespace").asString());
        assertEquals(ROUTED, Events.dimensions(event));
        assertEquals("5", event.get("Items").toString());
        assertEquals("[10,20.5]", event.get("Pour").toString());
        assertEquals("7", event.get("Queue").toString());
        assertEquals("Milliseconds", Events.unit(event, "Pour"));
        assertEquals("Count", Events.unit(event, "Items"));
        assertEquals("Gold \"1\"\n", event.get("Tier").asString());
        long timestamp = event.get("_aws").get("Timestamp").asLong();
        assertTrue(timestamp >= before && timestamp <= System.currentTimeMillis());
        assertTrue(event.get("_aws").get("LogGroupName") == null);
        assertLogged();
    }

    @Test
    void asksOnlyForTheCallsItNeeds() {
        assertEquals(Set.of(MetricKind.TIME, MetricKind.LEVEL), builder().build().wantsCalls());
        assertEquals(Set.of(),
                builder().publish(MetricKind.TIME, EmfPublish.SUM)
                        .publish(MetricKind.LEVEL, EmfPublish.SUM)
                        .build()
                        .wantsCalls());
        assertEquals(Set.of(MetricKind.values()),
                builder().publish(CountKey.of("Bytes", MetricUnit.BYTES), EmfPublish.VALUES).build().wantsCalls());
    }

    // ---- how a name is published

    @Test
    void oneNameCanBePublishedInAnotherWay() {
        write(builder().publish(MetricKind.COUNT, "Bytes", EmfPublish.VALUES)
                .publish(MetricKind.TIME, "Loop", EmfPublish.SUM), r -> {
                    r.addCount("Bytes", 2);
                    r.addCount("Items", 2);
                    r.addCount("Bytes", 3);
                    r.addCount("Items", 3);
                    r.addTimeNanos("Loop", 1_000_000);
                    r.addTimeNanos("Loop", 2_000_000);
                });
        JsonNode event = events.only();
        assertEquals("[2,3]", event.get("Bytes").toString());
        // The record keeps the calls of all counts now. The others are still one sum.
        assertEquals("5", event.get("Items").toString());
        assertEquals("3", event.get("Loop").toString());
    }

    @Test
    void statisticsAndCountsAreObjectsOnlyWhenAskedFor() {
        events.objects = true;
        write(builder().publish(MetricKind.LEVEL, EmfPublish.STATISTICS)
                .publish(MetricKind.TIME, EmfPublish.VALUES_AND_COUNTS), r -> {
                    r.addLevel("Queue", 4);
                    r.addLevel("Queue", 1);
                    r.addLevel("Queue", 30, MetricUnit.ONE, 10);
                    r.addLevel("Once", 4);
                    r.addTimeNanos("Pour", 2_000_000);
                    r.addTimeNanos("Pour", 1_000_000);
                    r.addTimeNanos("Pour", 2_000_000);
                    r.addTimeNanos("OnceToo", 2_000_000);
                });
        JsonNode event = events.only();
        assertEquals("{\"Max\":4,\"Min\":1,\"Count\":12,\"Sum\":35}", event.get("Queue").toString());
        assertEquals("4", event.get("Once").toString());
        assertEquals("{\"Values\":[2,1],\"Counts\":[2,1],\"Max\":2,\"Min\":1,\"Count\":3,\"Sum\":5}",
                event.get("Pour").toString());
        assertEquals("2", event.get("OnceToo").toString());
    }

    @Test
    void valuesAndCountsAreSplitToo() {
        events.objects = true;
        write(builder().publish(MetricKind.LEVEL, EmfPublish.VALUES_AND_COUNTS), r -> {
            for (int i = 0; i < 250; i++) {
                r.addLevel("Queue", i % 125);
            }
            r.addLevel("Queue", 3_000_000, MetricUnit.ONE, 1_000_000);
        });
        assertEquals(2, events.all.size());
        long samples = 0;
        for (JsonNode event : events.all) {
            samples += event.get("Queue").get("Count").asLong();
        }
        assertEquals(1_000_250, samples);
        assertLogged();
    }

    @Test
    void noValueIsLostAboveTheLimitOfAnArray() {
        write(builder(), r -> {
            r.addCount("Items", 1);
            for (int i = 0; i < 1001; i++) {
                r.addTimeNanos("Loop", i * 1_000_000L);
            }
            r.addLevel("Queue", 1);
        });
        assertEquals(11, events.all.size());
        var seen = new ArrayList<Integer>();
        events.all.forEach(e -> values(e.get("Loop")).forEach(v -> seen.add(v.intValue())));
        assertEquals(1001, seen.size());
        for (int i = 0; i < 1001; i++) {
            assertEquals(i, seen.get(i));
        }
        // The others are written once, and every event has the dimensions.
        events.with("Items");
        events.with("Queue");
        events.all.forEach(e -> assertEquals(ROUTED, Events.dimensions(e)));
        assertLogged();
    }

    @Test
    void aCallOfManySamplesIsItsMeanForEach() {
        write(builder(), r -> r.addLevel("Queue", 15, MetricUnit.ONE, 5));
        assertEquals("[3,3,3,3,3]", events.only().get("Queue").toString());
        assertLogged();
    }

    @Test
    void aCallOfTooManySamplesIsCutAndSaidSo() {
        write(builder(), r -> r.addLevel("Queue", 3e9, MetricUnit.ONE, 1_000_000_000));
        JsonNode queue = events.only().get("Queue");
        assertEquals(100, queue.size());
        assertEquals(3, queue.get(99).asInt());
        assertLogged(Problem.SAMPLES_CUT);
    }

    @Test
    void saysSoIfTheRecordDidNotKeepTheCalls() {
        EmfSink sink = builder().build();
        // Does not pass on wantsCalls.
        try (var record = MetricsRecord.open(r -> sink.accept(r))) {
            record.addTimeNanos("Pour", 1_000_000);
            record.addTimeNanos("Pour", 3_000_000);
        }
        assertEquals("[2,2]", events.only().get("Pour").toString());
        assertLogged(Problem.CALLS_NOT_KEPT);
    }

    // ---- units

    @Test
    void mapsUnits() {
        write(builder().timeUnit(MetricUnit.MICROSECONDS), r -> {
            r.addCount("Nanos", 1500, MetricUnit.NANOSECONDS);
            r.addLevel("Seconds", 2, MetricUnit.SECONDS);
            r.addCount("Kilobytes", 2, MetricUnit.KILOBYTES);
            r.addCount("Percent", 2, MetricUnit.PERCENT);
            r.addTime("Time", 2, MetricUnit.SECONDS);
            r.addObservation("Hits", 0.93, MetricUnit.RATIO);
        });
        JsonNode event = events.only();
        assertEquals("1.5", event.get("Nanos").toString());
        assertEquals("Microseconds", Events.unit(event, "Nanos"));
        assertEquals("Seconds", Events.unit(event, "Seconds"));
        assertEquals("Kilobytes", Events.unit(event, "Kilobytes"));
        assertEquals("Percent", Events.unit(event, "Percent"));
        assertEquals("2000000", event.get("Time").toString());
        assertEquals("0.93", event.get("Hits").toString());
        assertEquals("None", Events.unit(event, "Hits"));
    }

    @ParameterizedTest
    @EnumSource(MetricUnit.class)
    void everyUnitIsOneThatCloudWatchHas(MetricUnit unit) {
        // The schema has the list of units.
        write(builder(), r -> r.addObservation("Value", 1, unit));
        events.only();
    }

    // ---- dimensions

    @Test
    void usesTheSetsWhosePropertiesAreThere() {
        var builder = builder().property("Stage", "prod")
                .dimensions("Stage", "Service", "Operation")
                .dimensions("Stage")
                .dimensions("Tier")
                .dimensions(PropertyKey.of("Stage"));
        write(builder, r -> r.addCount("Items", 1));
        assertEquals("[[\"Stage\",\"Service\",\"Operation\"],[\"Stage\"]]", Events.dimensions(events.only()));
        assertEquals("prod", events.only().get("Stage").asString());
        assertLogged();
    }

    @Test
    void aRecordWithoutTheDimensionsIsPublishedWithoutThem() {
        record(builder().build(), r -> r.addCount("Fault", 1));
        assertEquals("[[]]", Events.dimensions(events.only()));
        assertLogged();
    }

    @Test
    void anIllegalDimensionValueCostsOnlyItsSet() {
        record(builder().dimensions("Operation").dimensions("Service").build(), r -> {
            r.addProperty("Service", "Beer");
            r.addProperty("Operation", "caf\u00e9");
            r.addCount("Items", 1);
        });
        assertEquals("[[\"Service\"]]", Events.dimensions(events.only()));
        assertEquals("caf\u00e9", events.only().get("Operation").asString());
        assertLogged(Problem.DIMENSION);
    }

    @Test
    void backgroundWorkHasTheDimensionsOfItsRequest() {
        EmfSink sink = builder().build();
        record(sink, routed(r -> {
            r.addProperty("RequestId", "1");
            try (var work = r.newUnitOfWork()) {
                work.addCount("Refreshed", 1);
            }
        }));
        JsonNode event = events.with("Refreshed");
        assertEquals(ROUTED, Events.dimensions(event));
        assertEquals("GetBeer", event.get("Operation").asString());
        assertNull(event.get("RequestId"));
    }

    // ---- groups and observations

    @Test
    void aGroupHasEventsOfItsOwn() {
        var group = MetricsGroup.of("Dependency", Map.of("Operation", "Charge"));
        write(builder(), r -> {
            r.addCount("Calls", 1);
            r.addProperty("Tier", "Gold");
            try (var call = r.newChild(group)) {
                call.addCount("Calls", 2);
                call.addProperty("Tier", "Silver");
                call.addProperty("Host", "h1");
            }
        });
        assertEquals(2, events.all.size());
        assertEquals("1", events.all.get(0).get("Calls").toString());
        assertNull(events.all.get(0).get("Host"));
        JsonNode event = events.all.get(1);
        assertEquals("2", event.get("Calls").toString());
        assertEquals("[[\"Service\",\"Operation\",\"Group\",\"Group.Operation\"]]", Events.dimensions(event));
        assertEquals("GetBeer", event.get("Operation").asString());
        assertEquals("Charge", event.get("Group.Operation").asString());
        assertEquals("Silver", event.get("Tier").asString());
        assertEquals("h1", event.get("Host").asString());
    }

    @Test
    void theTextOfAGroupIsKeptWithoutMetrics() {
        write(builder(), r -> {
            r.addCount("Calls", 1);
            try (var call = r.newChild(MetricsGroup.of("Dependency"))) {
                call.addProperty("Host", "h1");
            }
        });
        assertEquals("h1", events.all.get(1).get("Host").asString());
        assertEquals("Dependency", events.all.get(1).get("Group").asString());
    }

    @Test
    void observationsArePutTogetherByTheirDimensions() {
        var prices = new MetricsDimension("Cache", "Prices");
        var users = new MetricsDimension("Cache", "Users");
        write(builder(), r -> {
            r.addObservation("Hits", 0.5, MetricUnit.RATIO, prices);
            r.addObservation("Hits", 0.6, MetricUnit.RATIO, users);
            r.addObservation("Hits", 0.7, MetricUnit.RATIO, prices);
            r.addObservation("Size", 10, MetricUnit.ONE, prices);
            r.addObservation("Plain", 1, MetricUnit.ONE);
            r.addObservation("Plain", 2, MetricUnit.ONE);
            r.addCount("Items", 1);
        });
        assertEquals(3, events.all.size());
        assertEquals("[1,2]", events.with("Items").get("Plain").toString());
        JsonNode event = events.with("Size");
        assertEquals("[0.5,0.7]", event.get("Hits").toString());
        assertEquals("Prices", event.get("Cache").asString());
        assertEquals("[[\"Service\",\"Operation\",\"Cache\"]]", Events.dimensions(event));
        assertEquals("0.6", events.all.get(2).get("Hits").toString());
    }

    @Test
    void theDimensionsOfAnObservationAreEnoughByThemselves() {
        var cache = new MetricsDimension("Cache", "Prices");
        record(builder().build(), r -> r.addObservation("Hits", 0.5, MetricUnit.RATIO, cache));
        assertEquals("[[\"Cache\"]]", Events.dimensions(events.only()));
    }

    @Test
    void aSetIsNotWrittenTwice() {
        write(builder().dimensions().dimensions("Cache").dimensions("Service"), r -> {
            r.addProperty("Cache", "none");
            r.addObservation("Hits", 0.5, MetricUnit.RATIO, new MetricsDimension("Cache", "Prices"));
        });
        assertEquals("[[\"Cache\"],[\"Service\",\"Cache\"]]", Events.dimensions(events.only()));
        assertEquals("Prices", events.only().get("Cache").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "caf\u00e9", "a\nb"})
    void anObservationIsNotPublishedWithoutWhatTellsItApart(String value) {
        write(builder(), r -> {
            r.addCount("Items", 1);
            r.addObservation("Hits", 0.5, MetricUnit.RATIO, new MetricsDimension("Cache", value));
        });
        assertNull(events.only().get("Hits"));
        assertLogged(Problem.OWN_DIMENSIONS);
    }

    @Test
    void tooManyDimensionsLeaveOutTheSetOrTheObservation() {
        write(builder(), r -> {
            r.addObservation("Fits", 1, MetricUnit.ONE, dimensions(28));
            r.addObservation("Alone", 1, MetricUnit.ONE, dimensions(29));
            r.addObservation("Never", 1, MetricUnit.ONE, dimensions(31));
        });
        assertEquals(30, Events.directive(events.with("Fits")).get("Dimensions").get(0).size());
        assertEquals(29, Events.directive(events.with("Alone")).get("Dimensions").get(0).size());
        assertEquals(2, events.all.size());
        assertLogged(Problem.DIMENSION, Problem.OWN_DIMENSIONS);
    }

    private static MetricsDimension[] dimensions(int count) {
        var dimensions = new MetricsDimension[count];
        for (int i = 0; i < count; i++) {
            dimensions[i] = new MetricsDimension("d" + i, "v");
        }
        return dimensions;
    }

    // ---- limits

    @Test
    void anEventHasAtMostAHundredMetrics() {
        write(builder(), r -> {
            for (int i = 0; i < 250; i++) {
                r.addCount("c" + i, i);
            }
        });
        assertEquals(3, events.all.size());
        for (int i = 0; i < 250; i++) {
            assertEquals(i, events.with("c" + i).get("c" + i).asInt());
        }
    }

    @Test
    void leavesOutWhatCloudWatchDoesNotAccept() {
        write(builder(), r -> {
            r.addCount("caf\u00e9", 1);
            r.addCount("", 1);
            r.addCount("x".repeat(256), 1);
            r.addCount("_aws", 1);
            r.addProperty("_aws", "x");
            r.addObservation("NaN", Double.NaN, MetricUnit.ONE);
            r.addObservation("Some", Double.POSITIVE_INFINITY, MetricUnit.ONE);
            r.addObservation("Some", 0x1p360, MetricUnit.ONE);
            r.addObservation("Some", 0x1.1p360, MetricUnit.ONE);
            r.addCount("x".repeat(255), 1);
        });
        JsonNode event = events.only();
        assertEquals(2, Events.directive(event).get("Metrics").size());
        assertEquals(0x1p360, event.get("Some").asDouble());
        assertEquals(3, logged.size());
    }

    @Test
    void aProblemIsLoggedOnceAndWithoutThePropertysValue() {
        EmfSink sink = builder().build();
        for (int i = 0; i < 100; i++) {
            record(sink, r -> {
                r.addProperty("Operation", "secret\n");
                r.addProperty("Service", "s");
                r.addCount("Items", 1);
            });
        }
        assertLogged(Problem.DIMENSION);
        assertFalse(logged.get(0).getMessage().contains("secret"));
    }

    @Test
    void timestampsAreCheckedAgainstTheRangeOfCloudWatch() {
        long now = 1_800_000_000_000L;
        assertTrue(EmfWriter.isAccepted(now, now));
        assertTrue(EmfWriter.isAccepted(now - Duration.ofDays(14).toMillis(), now));
        assertFalse(EmfWriter.isAccepted(now - Duration.ofDays(14).toMillis() - 1, now));
        assertTrue(EmfWriter.isAccepted(now + Duration.ofHours(2).toMillis(), now));
        assertFalse(EmfWriter.isAccepted(now + Duration.ofHours(2).toMillis() + 1, now));
    }

    // ---- one name twice

    @Test
    void metricsOfOneNameAreInDifferentEvents() {
        write(builder(), r -> {
            r.addCount("Pour", 1);
            r.addTimeNanos("Pour", 1_000_000);
            r.addCount("Items", 1);
        });
        assertEquals(2, events.all.size());
        assertEquals("Count", Events.unit(events.all.get(0), "Pour"));
        assertEquals("Milliseconds", Events.unit(events.all.get(1), "Pour"));
        events.with("Items");
        assertLogged(Problem.SAME_NAME);
    }

    @Test
    void aMetricWinsOverAPropertyOfItsName() {
        write(builder(), r -> {
            r.addProperty("Pour", "slow");
            r.addCount("Pour", 1);
        });
        assertEquals("1", events.only().get("Pour").toString());
        assertLogged(Problem.PROPERTY_HIDDEN);
    }

    @Test
    void aMetricWithTheNameOfADimensionDoesNotTakeItFromTheOthers() {
        write(builder(), r -> {
            r.addCount("Items", 1);
            r.addCount("Operation", 1);
            r.addCount("More", 1);
        });
        assertEquals(2, events.all.size());
        assertEquals(ROUTED, Events.dimensions(events.with("Items")));
        assertEquals(ROUTED, Events.dimensions(events.with("More")));
        assertEquals("[[]]", Events.dimensions(events.with("Operation")));
    }

    // ---- size

    @Test
    void splitsBySizeAndKeepsEverything() {
        events.limit = 16 * 1024;
        write(builder().maxEventBytes(events.limit), r -> {
            r.addProperty("Tier", "Gold");
            r.addProperty("Long", "x".repeat(20_000));
            r.addProperty("Wide", "\u20ac".repeat(6_000));
            r.addProperty("Escaped", "\n".repeat(3_000));
            r.addProperty("Last", "z");
            for (int i = 0; i < 100; i++) {
                r.addCount("c" + i + "\"".repeat(200), i);
            }
            for (int i = 0; i < 101; i++) {
                r.addTimeNanos("Loop", 1);
            }
        });
        int values = 0;
        int counts = 0;
        for (JsonNode event : events.all) {
            assertEquals("Gold", event.get("Tier").asString());
            assertEquals("z", event.get("Last").asString());
            assertNull(event.get("Long"));
            assertEquals(ROUTED, Events.dimensions(event));
            values += values(event.get("Loop")).size();
            counts += Events.directive(event).get("Metrics").size() - (event.has("Loop") ? 1 : 0);
        }
        assertEquals(101, values);
        assertEquals(100, counts);
        assertLogged(Problem.PROPERTY_SIZE);
    }

    @Test
    void dimensionsThatDoNotFitCostTheSetAndNotTheMetrics() {
        events.limit = 16 * 1024;
        var names = new String[30];
        for (int i = 0; i < names.length; i++) {
            names[i] = "d" + i;
        }
        write(builder().maxEventBytes(events.limit).dimensions(names), r -> {
            for (String name : names) {
                r.addProperty(name, "\"".repeat(1024));
            }
            r.addCount("Items", 1);
        });
        assertEquals("[[]]", Events.dimensions(events.only()));
        assertEquals("1", events.only().get("Items").toString());
    }

    @Test
    void theLengthOfDimensionsIsNotGuessed() {
        events.limit = 16 * 1024;
        var nine = new MetricsDimension[9];
        for (int i = 0; i < nine.length; i++) {
            nine[i] = new MetricsDimension("d" + i, "x".repeat(1024));
        }
        write(builder().maxEventBytes(events.limit), r -> r.addObservation("Hits", 1, MetricUnit.ONE, nine));
        assertEquals("1", events.only().get("Hits").toString());
        assertLogged();
    }

    @Test
    void metricsAreSpreadIfTheirDimensionsLeaveLittleRoom() {
        events.limit = 16 * 1024;
        var seven = new MetricsDimension[7];
        for (int i = 0; i < seven.length; i++) {
            seven[i] = new MetricsDimension("d" + i, "\"".repeat(1000));
        }
        write(builder().maxEventBytes(events.limit), r -> {
            for (int i = 0; i < 10; i++) {
                r.addObservation("n".repeat(200) + i, i, MetricUnit.ONE, seven);
            }
        });
        for (int i = 0; i < 10; i++) {
            String name = "n".repeat(200) + i;
            JsonNode event = events.with(name);
            assertEquals(i, event.get(name).asInt());
            assertEquals(9, Events.directive(event).get("Dimensions").get(0).size());
        }
        assertLogged();
    }

    @Test
    void anObservationWhoseDimensionsNeverFitIsLeftOut() {
        events.limit = 16 * 1024;
        var many = new MetricsDimension[20];
        for (int i = 0; i < many.length; i++) {
            many[i] = new MetricsDimension("d" + i, "x".repeat(1024));
        }
        record(builder().maxEventBytes(events.limit).build(), r -> {
            r.addCount("Items", 1);
            r.addObservation("Hits", 1, MetricUnit.ONE, many);
        });
        assertNull(events.only().get("Hits"));
        assertEquals(Problem.OWN_DIMENSIONS.text + ". Name: \"Hits\"", logged.get(logged.size() - 1).getMessage());
    }

    // ---- what the review found

    @Test
    void aRatioIsNotDividedByItsSamples() {
        write(builder(), r -> {
            r.addObservation("Hits", 0.5, MetricUnit.RATIO, 4);
            r.addObservation("Depth", 8, MetricUnit.ONE, 4);
        });
        assertEquals("[0.5,0.5,0.5,0.5]", events.only().get("Hits").toString());
        assertEquals("[2,2,2,2]", events.only().get("Depth").toString());
    }

    @Test
    void theRangeIsThatOfThePublishedValue() {
        write(builder(), r -> r.addLevel("Depth", 0x1p361, MetricUnit.ONE, 2));
        assertEquals(2, events.only().get("Depth").size());
        assertEquals(0x1p360, events.only().get("Depth").get(0).asDouble());
        assertLogged();
    }

    @ParameterizedTest
    @EnumSource(EmfPublish.class)
    void aMetricWithoutALegalValueLeavesTheOthersWhole(EmfPublish publish) {
        write(builder().publish(MetricKind.LEVEL, publish), r -> {
            r.addLevel("Items", 0x1p361);
            r.addCount("Items", 1);
        });
        assertEquals("1", events.only().get("Items").toString());
        assertLogged(Problem.VALUE);
    }

    @Test
    void aSetThatDoesNotFitLeavesTheOtherSets() {
        events.limit = 16 * 1024;
        var names = new String[8];
        for (int i = 0; i < names.length; i++) {
            names[i] = "d" + i;
        }
        write(builder().maxEventBytes(events.limit).dimensions("Service").dimensions(names), r -> {
            for (String name : names) {
                r.addProperty(name, "\"".repeat(1024));
            }
            r.addCount("Items", 1);
        });
        assertEquals("[[\"Service\"]]", Events.dimensions(events.only()));
        // As a property it does not fit either.
        assertLogged(Problem.DIMENSION, Problem.PROPERTY_SIZE);
    }

    @Test
    void aDimensionThatIsAddedAndConfiguredTakesRoomOnce() {
        events.limit = 16 * 1024;
        var nine = new MetricsDimension[9];
        var names = new String[10];
        names[9] = "Service";
        for (int i = 0; i < nine.length; i++) {
            names[i] = "d" + i;
            nine[i] = new MetricsDimension(names[i], "x".repeat(1024));
        }
        write(builder().maxEventBytes(events.limit).dimensions(names),
                r -> r.addObservation("Hits", 1, MetricUnit.ONE, nine));
        assertEquals(10, Events.directive(events.only()).get("Dimensions").get(0).size());
        assertLogged();
    }

    @Test
    void manyLargeMetricsTakeNoLongTime() {
        var bytes = new long[1];
        EmfSink sink = builder().maxEventBytes(16 * 1024)
                .destination((buffer, offset, length) -> bytes[0] += length)
                .build();
        Assertions.assertTimeout(Duration.ofSeconds(20), () -> record(sink, r -> {
            for (int i = 0; i < 50_000; i++) {
                r.addCount("c".repeat(249) + (100_000 + i), 1);
            }
        }));
        assertTrue(bytes[0] > 50_000 * 510L);
        assertLogged();
    }

    @Test
    void aSetThatIsNotCompleteTakesNoRoom() {
        events.limit = 16 * 1024;
        var names = new String[17];
        for (int i = 0; i < 16; i++) {
            names[i] = "d" + i;
        }
        names[16] = "Missing";
        write(builder().maxEventBytes(events.limit).dimensions("Route").dimensions(names), r -> {
            r.addProperty("Route", "r".repeat(1024));
            for (int i = 0; i < 16; i++) {
                r.addProperty(names[i], "x".repeat(960));
            }
            r.addCount("Hits", 1);
        });
        assertEquals("[[\"Route\"]]", Events.dimensions(events.only()));
    }

    @Test
    void theSameDimensionTwiceIsOne() {
        write(builder(), r -> {
            try (var child = r.newChild(MetricsGroup.of("Cache"))) {
                child.addObservation("Hits", 1, MetricUnit.ONE, new MetricsDimension("Group", "Cache"));
                child.addObservation("Bad", 1, MetricUnit.ONE, new MetricsDimension("Group", "Other"));
            }
        });
        assertEquals("[[\"Service\",\"Operation\",\"Group\"]]", Events.dimensions(events.only()));
        assertEquals("1", events.only().get("Hits").toString());
        assertLogged(Problem.OWN_DIMENSIONS);
    }

    @Test
    void theSettingsMayTakeAQuarterOfAnEvent() {
        builder().maxEventBytes(16 * 1024).property("Build", "x".repeat(3000)).build();
    }

    @Test
    void theSumOfTimesIsExact() {
        write(builder().publish(MetricKind.TIME, "Loop", EmfPublish.SUM), r -> {
            r.addTimeNanos("Loop", (1L << 53) + 1);
            r.addTimeNanos("Loop", -(1L << 53));
        });
        assertEquals("0.000001", events.lines.get(0).replaceAll(".*\"Loop\":([0-9.]+)[,}].*\\n?", "$1").trim());
    }

    @Test
    void equalNamesAreReportedWhereverTheyAre() {
        events.limit = 16 * 1024;
        write(builder().maxEventBytes(events.limit), r -> {
            for (int i = 0; i < 12; i++) {
                r.addCount("c".repeat(240) + i, 1);
            }
            for (int i = 0; i < 100; i++) {
                r.addLevel("Depth", 1.0 / 3);
            }
            r.addCount("Depth", 1);
        });
        assertLogged(Problem.SAME_NAME);
    }

    @Test
    void namesThatAreWrittenAlikeAreOneMember() {
        write(builder(), r -> {
            r.addProperty("\uD800", "a");
            r.addProperty("\uFFFD", "b");
            r.addCount("Items", 1);
        });
        assertEquals("a", events.only().get("\uFFFD").asString());
        assertLogged(Problem.PROPERTY_HIDDEN);
    }

    @Test
    void aStreamThatFailedHalfWayDoesNotSpoilTheNextEvent() {
        var stream = new ByteArrayOutputStream() {
            boolean failed;

            @Override
            public void write(byte[] bytes, int offset, int length) {
                if (!failed) {
                    failed = true;
                    super.write(bytes, offset, 1);
                    throw new UncheckedIOException(new IOException("full"));
                }
                super.write(bytes, offset, length);
            }
        };
        EmfSink sink = builder().destination(EmfDestination.of(stream)).build();
        record(sink, r -> r.addCount("Lost", 1));
        record(sink, r -> r.addCount("Items", 1));
        record(sink, r -> r.addCount("More", 1));
        assertTrue(stream.toString(StandardCharsets.UTF_8).endsWith("}\n"));
        String[] lines = stream.toString(StandardCharsets.UTF_8).split("\n");
        assertEquals("{", lines[0]);
        assertEquals(3, lines.length);
        for (int i = 1; i < 3; i++) {
            byte[] bytes = (lines[i] + "\n").getBytes(StandardCharsets.UTF_8);
            events.write(bytes, 0, bytes.length);
        }
        events.with("Items");
        events.with("More");
        assertLogged(Problem.WRITE);
    }

    @Test
    void aClosedPrintStreamIsReported() {
        var stream = new PrintStream(new ByteArrayOutputStream());
        stream.close();
        record(builder().destination(EmfDestination.of(stream)).build(), r -> r.addCount("Items", 1));
        assertLogged(Problem.WRITE);
    }

    @Test
    void aMillionValuesAndTenThousandNamesTakeNoLongTime() {
        var count = new int[1];
        EmfSink sink = builder().destination((buffer, offset, length) -> count[0]++).build();
        Assertions.assertTimeout(Duration.ofSeconds(20), () -> record(sink, r -> {
            for (int i = 0; i < 1_000_000; i++) {
                r.addTimeNanos("Loop", i);
            }
            for (int i = 0; i < 10_000; i++) {
                r.addCount("c" + i, 1);
            }
        }));
        assertEquals(10_000, count[0]);
        assertLogged();
    }

    @Test
    void aWriterKeepsNothingOfTheRecordBefore() {
        EmfSink sink = builder().build();
        record(sink, routed(r -> {
            r.addProperty("Tier", "Gold");
            r.addObservation("Hits", 1, MetricUnit.ONE, new MetricsDimension("Cache", "Prices"));
            r.addTimeNanos("Pour", 1);
            r.addTimeNanos("Pour", 2);
        }));
        events.all.clear();
        record(sink, r -> r.addTimeNanos("Pour", 3_000_000));
        JsonNode event = events.only();
        assertEquals(2, event.size(), event::toString);
        assertEquals("3", event.get("Pour").toString());
        assertEquals("[[]]", Events.dimensions(event));
    }

    // ---- records without metrics

    @Test
    void aRecordOfTextIsStillWritten() {
        record(builder().build(), r -> r.addProperty("Abandoned", "true"));
        assertEquals("true", events.only().get("Abandoned").asString());
        assertEquals(0, events.only().get("_aws").get("CloudWatchMetrics").size());
    }

    @Test
    void anEmptyRecordWritesNothing() {
        record(builder().build(), r -> {});
        assertEquals(List.of(), events.all);
    }

    // ---- output

    @Test
    void aDestinationThatFailsDoesNotFailTheApplication() {
        var calls = new ArrayList<Integer>();
        EmfSink sink = builder().destination((buffer, offset, length) -> {
            calls.add(length);
            if (calls.size() == 1) {
                throw new IOException("full");
            }
            throw new StackOverflowError();
        }).build();
        // Two events: the second is tried too.
        record(sink, r -> {
            r.addCount("Pour", 1);
            r.addTimeNanos("Pour", 1);
        });
        assertEquals(2, calls.size());
        assertEquals(Problem.WRITE.text, logged.get(logged.size() - 1).getMessage());
        assertEquals("full", logged.get(logged.size() - 1).getThrown().getMessage());
    }

    @Test
    void writesToStandardOutputAsItIsNow() {
        PrintStream console = System.out;
        var printed = new ByteArrayOutputStream();
        var writes = new ArrayList<Integer>();
        EmfSink sink = EmfSink.create("Beer");
        System.setOut(new PrintStream(new OutputStream() {
            @Override
            public void write(int b) {
                throw new AssertionError("one byte at a time");
            }

            @Override
            public void write(byte[] bytes, int offset, int length) {
                writes.add(length);
                printed.write(bytes, offset, length);
            }
        }, false, StandardCharsets.UTF_8));
        try {
            record(sink, r -> r.addCount("Items", 1));
        } finally {
            System.setOut(console);
        }
        byte[] bytes = printed.toByteArray();
        events.write(bytes, 0, bytes.length);
        assertEquals(1, writes.size());
        assertNotNull(events.with("Items"));
    }

    @Test
    void anErrorOfStandardOutputIsLogged() {
        PrintStream console = System.out;
        System.setOut(new PrintStream(new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("closed");
            }
        }));
        try {
            record(EmfSink.create("Beer"), r -> r.addCount("Items", 1));
        } finally {
            System.setOut(console);
        }
        assertLogged(Problem.WRITE);
    }

    /** An application may print a few lines together like this, and end a request in between. */
    @Test
    void aRecordCanEndWhileItsThreadHoldsThePrintStream() throws Exception {
        PrintStream console = System.out;
        var out = new PrintStream(new ByteArrayOutputStream());
        System.setOut(out);
        try {
            for (EmfDestination destination : List.of(EmfDestination.standardOutput(), EmfDestination.of(out))) {
                EmfSink sink = builder().destination(destination).build();
                var other = new Thread(() -> record(sink, r -> r.addCount("Other", 1)));
                var holder = new Thread(() -> {
                    synchronized (out) {
                        other.start();
                        // Until it waits for the stream, or is done where the stream has another lock.
                        while (other.getState() == Thread.State.NEW || other.getState() == Thread.State.RUNNABLE) {
                            Thread.onSpinWait();
                        }
                        record(sink, r -> r.addCount("Holder", 1));
                    }
                });
                other.setDaemon(true);
                holder.setDaemon(true);
                holder.start();
                holder.join(10_000);
                assertEquals(Thread.State.TERMINATED, holder.getState());
                other.join(10_000);
                assertEquals(Thread.State.TERMINATED, other.getState());
            }
        } finally {
            System.setOut(console);
        }
    }

    @Test
    void theEventAfterAPartOfOneInAPrintStreamStartsOnANewLine() {
        for (RuntimeException unchecked : new RuntimeException[] {null, new IllegalStateException("full")}) {
            var printed = new ByteArrayOutputStream();
            var out = new PrintStream(new OutputStream() {
                private boolean failed;

                @Override
                public void write(int b) {
                    throw new AssertionError("one byte at a time");
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    if (!failed) {
                        failed = true;
                        printed.write(bytes, offset, 1);
                        if (unchecked != null) {
                            throw unchecked;
                        }
                        throw new IOException("full");
                    }
                    printed.write(bytes, offset, length);
                }
            });
            EmfSink sink = builder().destination(EmfDestination.of(out)).build();
            record(sink, r -> r.addCount("Items", 1));
            record(sink, r -> r.addCount("Items", 2));
            String[] lines = printed.toString(StandardCharsets.UTF_8).split("\n");
            assertEquals(2, lines.length);
            assertEquals("{", lines[0]);
            byte[] bytes = (lines[1] + "\n").getBytes(StandardCharsets.UTF_8);
            events.write(bytes, 0, bytes.length);
            assertEquals(2, events.with("Items").get("Items").asInt());
            events.all.clear();
        }
        // One for each sink.
        assertLogged(Problem.WRITE, Problem.WRITE);
    }

    @Test
    void eventsOfManyThreadsStayWhole() throws Exception {
        var stream = new ByteArrayOutputStream() {
            @Override
            public void write(byte[] bytes, int offset, int length) {
                // Slow and in pieces, so that writes that are not kept apart would mix.
                for (int i = 0; i < length; i++) {
                    super.write(bytes[offset + i]);
                }
            }
        };
        EmfSink sink = builder().destination(EmfDestination.of(stream)).build();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 5_000; i++) {
                int id = i;
                executor.submit(() -> record(sink, routed(r -> {
                    r.addProperty("Id", id);
                    r.addCount("Id" + id, id);
                    r.addTimeNanos("Pour", id);
                })));
            }
        }
        String[] lines = stream.toString(StandardCharsets.UTF_8).split("\n");
        assertEquals(5_000, lines.length);
        var ids = new TreeMap<Integer, JsonNode>();
        for (String line : lines) {
            byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
            events.write(bytes, 0, bytes.length);
            JsonNode event = events.all.get(events.all.size() - 1);
            int id = Integer.parseInt(event.get("Id").asString());
            assertEquals(id, event.get("Id" + id).asInt());
            ids.put(id, event);
        }
        assertEquals(5_000, ids.size());
        assertLogged();
    }

    // ---- everything at once

    /** Whatever is in a record, each event is legal, and each legal value is written exactly once. */
    @Test
    void keepsEveryValueOfRandomRecords() {
        for (int seed = 0; seed < 300; seed++) {
            var random = new Random(seed);
            events.all.clear();
            events.lines.clear();
            events.limit = 16 * 1024 + random.nextInt(100_000);
            var expected = new ArrayList<Double>();
            EmfSink sink = builder().maxEventBytes(events.limit)
                    .publish(MetricKind.COUNT, EmfPublish.VALUES)
                    .build();
            int writes = random.nextInt(600);
            int distinct = 1 + random.nextInt(200);
            record(sink, routed(r -> {
                try (var child = r.newChild(MetricsGroup.of("g", Map.of("a", "b")))) {
                    for (int i = 0; i < writes; i++) {
                        MetricsRecord to = random.nextInt(4) == 0 ? child : r;
                        String name = "n" + random.nextInt(distinct);
                        double value = i + 0.5;
                        switch (random.nextInt(5)) {
                            case 0 -> to.addCount(name, value);
                            case 1 -> to.addTimeNanos(name, (long) (value * 1_000_000));
                            case 2 -> to.addLevel(name, value);
                            case 3 -> to.addObservation(name,
                                    value,
                                    MetricUnit.ONE,
                                    new MetricsDimension("d", "v" + random.nextInt(3)));
                            default -> {
                                to.addProperty(name, "p".repeat(random.nextInt(3_000)));
                                continue;
                            }
                        }
                        expected.add(value);
                    }
                }
            }));
            var actual = new ArrayList<Double>();
            for (JsonNode event : events.all) {
                var directives = event.get("_aws").get("CloudWatchMetrics");
                if (directives.size() != 0) {
                    for (JsonNode definition : directives.get(0).get("Metrics")) {
                        actual.addAll(values(event.get(definition.get("Name").asString())));
                    }
                }
            }
            actual.sort(null);
            assertEquals(expected, actual, "seed " + seed);
        }
    }

    private static List<Double> values(JsonNode target) {
        var values = new ArrayList<Double>();
        if (target != null && target.isArray()) {
            target.forEach(v -> values.add(v.asDouble()));
        } else if (target != null) {
            values.add(target.asDouble());
        }
        return values;
    }

    // ---- settings

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "a\nb", "caf\u00e9", "a*b", "AWS/Beer", ":a"})
    void refusesANamespaceThatCloudWatchDoesNot(String namespace) {
        assertThrows(IllegalArgumentException.class, () -> EmfSink.builder(namespace));
    }

    @Test
    void refusesSettingsThatCannotWork() {
        var builder = builder();
        assertThrows(IllegalArgumentException.class, () -> builder.dimensions("a", "a"));
        assertThrows(IllegalArgumentException.class, () -> builder.dimensions(":a"));
        assertThrows(IllegalArgumentException.class, () -> builder.dimensions("_aws"));
        assertThrows(IllegalArgumentException.class, () -> builder.dimensions("x".repeat(251)));
        assertThrows(IllegalArgumentException.class,
                () -> builder.dimensions(
                        IntStream.range(0, 31).mapToObj(i -> "d" + i).toArray(String[]::new)));
        assertThrows(IllegalArgumentException.class, () -> builder.property("_aws", "x"));
        assertThrows(IllegalArgumentException.class, () -> builder.timeUnit(MetricUnit.NANOSECONDS));
        assertThrows(IllegalArgumentException.class, () -> builder.timeUnit(MetricUnit.BYTES));
        assertThrows(IllegalArgumentException.class, () -> builder.maxEventBytes(16 * 1024 - 1));
        assertThrows(IllegalArgumentException.class, () -> builder.maxEventBytes(1024 * 1024));
        assertThrows(IllegalArgumentException.class, () -> builder.logGroupName("a b"));
        assertThrows(IllegalArgumentException.class, () -> builder.logGroupName("aws/shop"));
        assertThrows(IllegalArgumentException.class, () -> builder.publish(PropertyKey.of("Stage"), EmfPublish.SUM));
        builder.maxEventBytes(16 * 1024).property("Stage", "x".repeat(5000));
        assertThrows(IllegalArgumentException.class, builder::build);
    }

    @Test
    void writesTheLogGroupForTheAgent() {
        write(builder().logGroupName("beer/prod"), r -> r.addCount("Items", 1));
        assertEquals("beer/prod", events.only().get("_aws").get("LogGroupName").asString());
    }
}
