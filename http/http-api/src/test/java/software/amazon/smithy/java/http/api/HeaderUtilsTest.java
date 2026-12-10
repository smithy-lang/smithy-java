/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

public class HeaderUtilsTest {

    // Name normalization tests

    @Test
    void normalizeName_lowercasesUppercase() {
        assertEquals("content-type", HeaderUtils.normalizeName("Content-Type"));
        assertEquals("x-amz-date", HeaderUtils.normalizeName("X-AMZ-DATE"));
    }

    @Test
    void normalizeName_trimsOws() {
        assertEquals("foo", HeaderUtils.normalizeName(" foo"));
        assertEquals("foo", HeaderUtils.normalizeName("foo "));
        assertEquals("foo", HeaderUtils.normalizeName("\tfoo\t"));
        assertEquals("foo", HeaderUtils.normalizeName("  foo  "));
    }

    @Test
    void normalizeName_returnsSameInstanceWhenNormalized() {
        String name = "content-type";
        assertSame(name, HeaderUtils.normalizeName(name));
    }

    @Test
    void normalizeName_rejectsEmpty() {
        assertThrows(IllegalArgumentException.class, () -> HeaderUtils.normalizeName(""));
        assertThrows(IllegalArgumentException.class, () -> HeaderUtils.normalizeName("   "));
    }

    @Test
    void normalizeName_rejectsInvalidChars() {
        assertThrows(IllegalArgumentException.class, () -> HeaderUtils.normalizeName("foo:bar"));
        assertThrows(IllegalArgumentException.class, () -> HeaderUtils.normalizeName("foo\nbar"));
        assertThrows(IllegalArgumentException.class, () -> HeaderUtils.normalizeName("foo\rbar"));
        assertThrows(IllegalArgumentException.class, () -> HeaderUtils.normalizeName("foo bar"));
    }

    @Test
    void normalizeName_rejectsNonAscii() {
        assertThrows(IllegalArgumentException.class, () -> HeaderUtils.normalizeName("föo"));
    }

    // Value normalization tests

    @Test
    void normalizeValue_trimsOws() {
        assertEquals("bar", HeaderUtils.normalizeValue(" bar"));
        assertEquals("bar", HeaderUtils.normalizeValue("bar "));
        assertEquals("bar", HeaderUtils.normalizeValue("\tbar\t"));
    }

    @Test
    void normalizeValue_allowsInteriorWhitespace() {
        assertEquals("foo bar", HeaderUtils.normalizeValue("foo bar"));
        assertEquals("foo\tbar", HeaderUtils.normalizeValue("foo\tbar"));
    }

    @Test
    void normalizeValue_allowsEmpty() {
        assertEquals("", HeaderUtils.normalizeValue(""));
        assertEquals("", HeaderUtils.normalizeValue("   "));
    }

    @Test
    void normalizeValue_returnsSameInstanceWhenNormalized() {
        String value = "bar";
        assertSame(value, HeaderUtils.normalizeValue(value));
    }

    @Test
    void normalizeValue_rejectsCrLf() {
        assertThrows(IllegalArgumentException.class, () -> HeaderUtils.normalizeValue("foo\nbar"));
        assertThrows(IllegalArgumentException.class, () -> HeaderUtils.normalizeValue("foo\rbar"));
    }

    @Test
    void normalizeValue_rejectsControlChars() {
        assertThrows(IllegalArgumentException.class, () -> HeaderUtils.normalizeValue("foo\u0000bar"));
        assertThrows(IllegalArgumentException.class, () -> HeaderUtils.normalizeValue("foo\u001Fbar"));
    }

    @Test
    void normalizeValue_allowsObsText() {
        // obs-text (0x80-0xFF) is allowed
        assertEquals("foo\u0080bar", HeaderUtils.normalizeValue("foo\u0080bar"));
        assertEquals("caf\u00e9", HeaderUtils.normalizeValue("caf\u00e9"));
    }

    @Test
    void normalizeValue_rejectsCharactersOutsideLatin1() {
        assertThrows(IllegalArgumentException.class, () -> HeaderUtils.normalizeValue("not-http-\u20ac"));
    }

    private static long contentLength(String... values) {
        return HeaderUtils.parseContentLength(List.of(values));
    }

    @Test
    void parseContentLength_parsesDigits() {
        assertEquals(0, contentLength("0"));
        assertEquals(42, contentLength("42"));
        assertEquals(Long.MAX_VALUE, contentLength(Long.toString(Long.MAX_VALUE)));
    }

    @Test
    void parseContentLength_allowsLeadingZerosAndOws() {
        assertEquals(5, contentLength("0005"));
        assertEquals(5, contentLength("0".repeat(30) + "5"));
        assertEquals(5, contentLength(" \t5\t "));
    }

    @Test
    void parseContentLength_acceptsEqualListsAndRepeatedValues() {
        assertEquals(5, contentLength("5, 5"));
        assertEquals(5, contentLength("5,5", "05"));
        assertEquals(5, contentLength("5", "5"));
    }

    @Test
    void parseContentLength_rejectsMissingOrEmptyValues() {
        assertEquals(-1, HeaderUtils.parseContentLength(List.of()));
        assertEquals(-1, contentLength(""));
        assertEquals(-1, contentLength(" "));
        assertEquals(-1, contentLength("5,"));
        assertEquals(-1, contentLength(",5"));
        assertEquals(-1, contentLength("5,,5"));
    }

    @Test
    void parseContentLength_rejectsNonDigits() {
        assertEquals(-1, contentLength("+5"));
        assertEquals(-1, contentLength("-5"));
        assertEquals(-1, contentLength("5.0"));
        assertEquals(-1, contentLength("0x5"));
        assertEquals(-1, contentLength("5 5"));
        assertEquals(-1, contentLength("\u0665")); // ARABIC-INDIC DIGIT FIVE
    }

    @Test
    void parseContentLength_rejectsOverflow() {
        assertEquals(-1, contentLength("9223372036854775808"));
        assertEquals(-1, contentLength("99999999999999999999"));
    }

    @Test
    void parseContentLength_rejectsConflictingValues() {
        assertEquals(-1, contentLength("5, 6"));
        assertEquals(-1, contentLength("5", "6"));
        assertEquals(-1, contentLength("5", "abc"));
    }

    private static long responseLength(int status, String method, long declared, long bodyLength) {
        return HeaderUtils.responseContentLength(status, method, declared, bodyLength);
    }

    @Test
    void canContainContent_excludesBodylessResponses() {
        assertTrue(HeaderUtils.canContainContent(200, "GET"));
        assertTrue(HeaderUtils.canContainContent(404, "GET"));
        assertTrue(HeaderUtils.canContainContent(400, "CONNECT"));
        assertFalse(HeaderUtils.canContainContent(103, "GET"));
        assertFalse(HeaderUtils.canContainContent(204, "GET"));
        assertFalse(HeaderUtils.canContainContent(205, "GET"));
        assertFalse(HeaderUtils.canContainContent(304, "GET"));
        assertFalse(HeaderUtils.canContainContent(200, "HEAD"));
        assertFalse(HeaderUtils.canContainContent(404, "HEAD"));
        assertFalse(HeaderUtils.canContainContent(200, "CONNECT"));
    }

    @Test
    void canContainContent_matchesMethodsCaseSensitively() {
        assertTrue(HeaderUtils.canContainContent(200, "head"));
        assertTrue(HeaderUtils.canContainContent(200, "connect"));
    }

    @Test
    void responseContentLength_usesBodyLengthForContent() {
        assertEquals(13, responseLength(200, "GET", -1, 13));
        assertEquals(13, responseLength(200, "GET", 42, 13));
        assertEquals(0, responseLength(200, "GET", -1, 0));
    }

    @Test
    void responseContentLength_keepsDeclaredLengthForUnknownLengthBody() {
        assertEquals(42, responseLength(200, "GET", 42, -1));
        assertEquals(-1, responseLength(200, "GET", -1, -1));
    }

    @Test
    void responseContentLength_omitsForbiddenLength() {
        assertEquals(-1, responseLength(103, "GET", 42, 0));
        assertEquals(-1, responseLength(204, "GET", 42, 13));
        assertEquals(-1, responseLength(200, "CONNECT", 42, 13));
        // A 205 to CONNECT is a 2xx to CONNECT, so the prohibition wins over 205's zero length.
        assertEquals(-1, responseLength(205, "CONNECT", -1, 0));
    }

    @Test
    void responseContentLength_isZeroForResetContent() {
        assertEquals(0, responseLength(205, "GET", -1, 0));
        assertEquals(0, responseLength(205, "GET", 42, 13));
    }

    @Test
    void responseContentLength_usesRepresentationLengthForHeadAndNotModified() {
        assertEquals(42, responseLength(304, "GET", 42, 0));
        assertEquals(42, responseLength(200, "HEAD", 42, 8));
        assertEquals(8, responseLength(304, "GET", -1, 8));
        assertEquals(8, responseLength(200, "HEAD", -1, 8));
        // An empty or unknown body doesn't say what the representation length is.
        assertEquals(-1, responseLength(304, "GET", -1, 0));
        assertEquals(-1, responseLength(200, "HEAD", -1, -1));
    }
}
