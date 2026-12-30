/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class JsonBufferTest {

    private static String written(Consumer<JsonBuffer> writer) {
        var buffer = new JsonBuffer(1);
        writer.accept(buffer);
        return new String(buffer.bytes, 0, buffer.length, StandardCharsets.UTF_8);
    }

    @ParameterizedTest
    @ValueSource(longs = {0,
            9,
            10,
            99,
            100,
            -1,
            -10,
            999_999_999_999_999_999L,
            1_000_000_000_000_000_000L,
            Long.MAX_VALUE,
            Long.MIN_VALUE,
            Long.MIN_VALUE + 1})
    void writesWholeNumbers(long value) {
        assertEquals(Long.toString(value), written(b -> b.writeLong(value)));
    }

    @ParameterizedTest
    @CsvSource({"0,0",
            "-0.0,0",
            "3,3",
            "-3,-3",
            "0.5,0.5",
            "1e300,1.0E300",
            "9007199254740992,9007199254740992",
            "1e-7,1.0E-7"})
    void writesDoubles(double value, String expected) {
        assertEquals(expected, written(b -> b.writeDouble(value)));
    }

    @ParameterizedTest
    @CsvSource({"0,0",
            "1,0.000001",
            "1500000,1.5",
            "1000000,1",
            "12000000,12",
            "-1500000,-1.5",
            "-1,-0.000001",
            "123456789,123.456789",
            "100,0.0001"})
    void writesNanosecondsInMilliseconds(double nanos, String expected) {
        assertEquals(expected, written(b -> b.writeScaled(nanos, 6, 1_000_000)));
    }

    @Test
    void scalesExactly() {
        var random = new Random(1);
        for (int i = 0; i < 100_000; i++) {
            long nanos = random.nextLong() >> 11 + random.nextInt(50);
            for (int decimals : new int[] {3, 6, 9}) {
                long power = BigDecimal.TEN.pow(decimals).longValue();
                String text = written(b -> b.writeScaled(nanos, decimals, power));
                assertEquals(0, BigDecimal.valueOf(nanos, decimals).compareTo(new BigDecimal(text)), text);
            }
        }
    }

    @Test
    void escapesAndEncodesText() {
        assertEquals("\"a\\\"b\\\\c\\u000a\\u000d\\u0000\\u001f\u007f\"",
                written(b -> b.writeString("a\"b\\c\n\r\0\u001f\u007f")));
        assertEquals("\"\u00e9\u20ac\uD83D\uDE00\u2028\"",
                written(b -> b.writeString("\u00e9\u20ac\uD83D\uDE00\u2028")));
        assertEquals("\"\uFFFDa\uFFFD\uFFFD\"", written(b -> b.writeString("\uD83Da\uDE00\uD83D")));
    }
}
