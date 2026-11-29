/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class Http1SyntaxTest {

    private static boolean authority(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.ISO_8859_1);
        return Http1Syntax.isValidAuthority(bytes, 0, bytes.length);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "h",
            "example.com",
            "example.com:8080",
            "example.com:",
            "127.0.0.1:80",
            "a-b_c~d.e",
            "%41bc",
            "[::1]",
            "[::]",
            "[::1]:8080",
            "[1:2:3:4:5:6:7:8]",
            "[1::8]",
            "[2001:db8::1]",
            "[::ffff:1.2.3.4]",
            "[1:2:3:4:5:6:1.2.3.4]"})
    void acceptsValidAuthorities(String value) {
        assertThat(authority(value)).as(value).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            ":80",
            "h:abc",
            "h:123456",
            "user@h",
            "h h",
            "%4",
            "%zz",
            "[bad]",
            "[:::]",
            "[1:2]",
            "[1:2:3:4:5:6:7:8:9]",
            "[1::2::3]",
            "[12345::]",
            "[1:2:3:4:5:6:7:]",
            "[::1.2.3]",
            "[::1.2.3.256]",
            "[::ffff:01.2.3.4]",
            "[::1",
            "[::1]x",
            "[]"})
    void rejectsInvalidAuthorities(String value) {
        assertThat(authority(value)).as(value).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"close", "Close", "keep-alive, close", "a,  CLOSE ,b"})
    void findsTokensIgnoringCase(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.ISO_8859_1);
        assertThat(Http1Syntax.containsToken(bytes, 0, bytes.length, "close")).isTrue();
        assertThat(Http1Syntax.containsToken(bytes, 0, bytes.length, "upgrade")).isFalse();
    }
}
