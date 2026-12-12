/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Pins the word-at-a-time scans to a character-by-character reference, sweeping every character at every
 * offset either side of the eight-byte word boundaries.
 */
class AsciiBytesTest {

    @Test
    void unreservedTextAgreesWithTheReference() {
        for (int length = 0; length <= 17; length++) {
            for (int at = 0; at < Math.max(1, length); at++) {
                for (int c = 0; c < 256; c++) {
                    char[] chars = "abcdefghijklmnopq".substring(0, length).toCharArray();
                    if (length > 0) {
                        chars[at] = (char) c;
                    }
                    String value = new String(chars);
                    assertEquals(isUnreserved(value), AsciiBytes.isUnreservedText(value), value);
                    assertEquals(isLowerHost(value), AsciiBytes.isLowerHostText(value), value);
                }
            }
        }
    }

    @Test
    void agreesOnRandomStrings() {
        char[] alphabet = {'a', 'Z', '0', '9', '-', '.', '_', '~', '/', '%', ' ', (char) 0x7F, (char) 0xE9};
        Random random = new Random(11);
        for (int n = 0; n < 50_000; n++) {
            char[] chars = new char[random.nextInt(30)];
            for (int i = 0; i < chars.length; i++) {
                chars[i] = alphabet[random.nextInt(alphabet.length)];
            }
            String value = new String(chars);
            assertEquals(isUnreserved(value), AsciiBytes.isUnreservedText(value), value);
            assertEquals(isLowerHost(value), AsciiBytes.isLowerHostText(value), value);
        }
    }

    private static boolean isUnreserved(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '.'
                    || c == '_'
                    || c == '~';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static boolean isLowerHost(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '.';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
