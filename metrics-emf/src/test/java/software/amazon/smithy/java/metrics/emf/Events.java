/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A destination that parses each event and checks it: against the JSON schema that CloudWatch publishes
 * (emf-schema.json, copied from the specification of the format), and against the rules of the specification that the schema
 * does not have.
 */
final class Events implements EmfDestination {

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();
    private static final Schema SCHEMA = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_7)
            .getSchema(Events.class.getResourceAsStream("emf-schema.json"), InputFormat.JSON);

    final List<JsonNode> all = new ArrayList<>();
    final List<String> lines = new ArrayList<>();
    /** Whether an object is allowed as the value of a metric. The specification does not allow it. */
    boolean objects;
    int limit = EmfSink.LARGEST_EVENT;

    /** The first check that failed. The sink catches what a destination throws, so it is thrown by {@link #verify}. */
    private Throwable failure;

    @Override
    public synchronized void write(byte[] buffer, int offset, int length) {
        try {
            assertTrue(length <= limit, () -> "too large: " + length);
            // Throws if it is not UTF-8.
            String line =
                    StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(buffer, offset, length)).toString();
            assertEquals(line.length() - 1, line.indexOf('\n'), "one newline, at the end");
            lines.add(line);
            all.add(check(line));
        } catch (Throwable t) {
            failure = failure == null ? t : failure;
        }
    }

    /** Every test ends with this. */
    void verify() {
        if (failure != null) {
            throw new AssertionError("An event is not legal", failure);
        }
    }

    JsonNode only() {
        assertEquals(1, all.size(), lines::toString);
        return all.get(0);
    }

    static JsonNode directive(JsonNode event) {
        return event.get("_aws").get("CloudWatchMetrics").get(0);
    }

    /** The event that has a metric of this name. */
    JsonNode with(String metric) {
        var found = all.stream().filter(e -> unit(e, metric) != null).toList();
        assertEquals(1, found.size(), lines::toString);
        return found.get(0);
    }

    static String unit(JsonNode event, String metric) {
        for (JsonNode directive : event.get("_aws").get("CloudWatchMetrics")) {
            for (JsonNode definition : directive.get("Metrics")) {
                if (definition.get("Name").asString().equals(metric)) {
                    return definition.get("Unit").asString();
                }
            }
        }
        return null;
    }

    static String dimensions(JsonNode event) {
        return directive(event).get("Dimensions").toString();
    }

    private JsonNode check(String line) {
        var errors = SCHEMA.validate(line, InputFormat.JSON);
        assertTrue(errors.isEmpty(), () -> errors + " in " + line);
        JsonNode event = MAPPER.readTree(line);
        int metrics = 0;
        for (JsonNode directive : event.get("_aws").get("CloudWatchMetrics")) {
            for (JsonNode definition : directive.get("Metrics")) {
                metrics++;
                checkTarget(event.get(definition.get("Name").asString()), line);
            }
            for (JsonNode set : directive.get("Dimensions")) {
                for (JsonNode name : set) {
                    JsonNode value = event.get(name.asString());
                    assertTrue(value != null && value.isString(), () -> name + " in " + line);
                    String text = value.asString();
                    assertTrue(text.matches("[ -~]{1,1024}") && !text.isBlank(), () -> name + " in " + line);
                }
            }
        }
        assertTrue(metrics <= 100, line);
        return event;
    }

    private void checkTarget(JsonNode target, String line) {
        if (target.isArray()) {
            assertTrue(target.size() >= 1 && target.size() <= 100, line);
            target.forEach(value -> checkNumber(value, line));
        } else if (target.isObject()) {
            assertTrue(objects, line);
            assertFalse(target.get("Count").asLong() < 1, line);
            assertTrue(target.get("Min").asDouble() <= target.get("Max").asDouble(), line);
            if (target.has("Values")) {
                assertEquals(target.get("Values").size(), target.get("Counts").size());
                assertTrue(target.get("Values").size() <= 100, line);
            }
        } else {
            checkNumber(target, line);
        }
    }

    private static void checkNumber(JsonNode value, String line) {
        assertTrue(value.isNumber() && Math.abs(value.asDouble()) <= 0x1p360, line);
    }
}
