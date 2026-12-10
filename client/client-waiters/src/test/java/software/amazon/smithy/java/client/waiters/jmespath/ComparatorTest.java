/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.waiters.jmespath;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.smithy.java.core.serde.document.Document;

public class ComparatorTest {

    static Stream<Arguments> listComparisons() {
        return Stream.of(
                Arguments.of(Comparator.ALL_STRING_EQUALS, List.of("a", "a"), true),
                Arguments.of(Comparator.ALL_STRING_EQUALS, List.of("a", "b"), false),
                Arguments.of(Comparator.ALL_STRING_EQUALS, List.of("b", "b"), false),
                Arguments.of(Comparator.ALL_STRING_EQUALS, List.of(), false),
                Arguments.of(Comparator.ANY_STRING_EQUALS, List.of("b", "a"), true),
                Arguments.of(Comparator.ANY_STRING_EQUALS, List.of("b", "b"), false));
    }

    @ParameterizedTest
    @MethodSource("listComparisons")
    void comparesListsOfStrings(Comparator comparator, List<String> values, boolean expected) {
        var document = Document.of(values.stream().map(Document::of).toList());

        assertEquals(expected, comparator.compare(document, "a"));
    }
}
