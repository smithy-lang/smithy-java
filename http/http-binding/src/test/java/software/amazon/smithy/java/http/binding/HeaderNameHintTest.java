/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.binding;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.smithy.java.core.schema.PreludeSchemas;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.serde.Codec;
import software.amazon.smithy.java.core.serde.ShapeDeserializer;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.traits.HttpHeaderTrait;
import software.amazon.smithy.model.traits.HttpPrefixHeadersTrait;

/**
 * Pins down the contract of the name hint passed to {@link HttpHeaders#forEachEntry(Set, Object,
 * HttpHeaders.HeaderWithValueConsumer)}: the hint contains exactly the canonical names of scalar {@code @httpHeader}
 * members, and binding produces the same result whether an implementation honors the hint or ignores it.
 */
public class HeaderNameHintTest {

    private static final Codec NOOP_CODEC = new Codec() {
        @Override
        public ShapeSerializer createSerializer(OutputStream sink) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ShapeDeserializer createDeserializer(ByteBuffer source) {
            throw new UnsupportedOperationException();
        }
    };

    private static final Schema TAGS = Schema.listBuilder(ShapeId.from("smithy.example#Tags"))
            .putMember("member", PreludeSchemas.STRING)
            .build();

    private static final Schema META = Schema.mapBuilder(ShapeId.from("smithy.example#Meta"))
            .putMember("key", PreludeSchemas.STRING)
            .putMember("value", PreludeSchemas.STRING)
            .build();

    // Scalar header names are mixed-case in the model on purpose: the hint must carry the canonical form.
    private static final Schema HEADERS_ONLY = Schema.structureBuilder(ShapeId.from("smithy.example#HeadersOnly"))
            .putMember("versionId", PreludeSchemas.STRING, new HttpHeaderTrait("X-Amz-Version-Id"))
            .putMember("contentLength", PreludeSchemas.INTEGER, new HttpHeaderTrait("Content-Length"))
            .putMember("missing", PreludeSchemas.STRING, new HttpHeaderTrait("X-Missing"))
            .putMember("tags", TAGS, new HttpHeaderTrait("X-Tags"))
            .build();

    private static final Schema WITH_PREFIX = Schema.structureBuilder(ShapeId.from("smithy.example#WithPrefix"))
            .putMember("versionId", PreludeSchemas.STRING, new HttpHeaderTrait("X-Amz-Version-Id"))
            .putMember("contentLength", PreludeSchemas.INTEGER, new HttpHeaderTrait("Content-Length"))
            .putMember("missing", PreludeSchemas.STRING, new HttpHeaderTrait("X-Missing"))
            .putMember("tags", TAGS, new HttpHeaderTrait("X-Tags"))
            .putMember("meta", META, new HttpPrefixHeadersTrait("X-Meta-"))
            .build();

    private static final Set<String> EXPECTED_HINT = Set.of("x-amz-version-id", "content-length", "x-missing");

    private static HttpHeaders wireHeaders() {
        var headers = HttpHeaders.ofModifiable();
        headers.addHeader("Authorization", "secret");
        headers.addHeader("X-Amz-Version-Id", "v1");
        headers.addHeader("x-unrelated", "u");
        headers.addHeader("Content-Length", "42");
        headers.addHeader("X-Tags", "a");
        headers.addHeader("x-tags", "b");
        headers.addHeader("X-Meta-Color", "red");
        headers.addHeader("x-meta-size", "L");
        return headers.toUnmodifiable();
    }

    static Stream<Arguments> cases() {
        return Stream.of(
                Arguments.of("request", false, HEADERS_ONLY),
                Arguments.of("response", true, HEADERS_ONLY),
                Arguments.of("request-with-prefix", false, WITH_PREFIX),
                Arguments.of("response-with-prefix", true, WITH_PREFIX));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    public void bindsTheSameWhetherHintIsHonoredOrIgnored(String name, boolean isResponse, Schema schema) {
        var ignoring = new HintRecordingHeaders(wireHeaders(), false);
        var honoring = new HintRecordingHeaders(wireHeaders(), true);

        var expected = bind(schema, isResponse, ignoring);
        var actual = bind(schema, isResponse, honoring);

        assertEquals(expected, actual);
        assertEquals(EXPECTED_HINT, ignoring.hint);
        assertEquals(EXPECTED_HINT, honoring.hint);
        // Only @httpPrefixHeaders may need every header; scalar and list headers must not iterate them.
        assertEquals(schema == WITH_PREFIX ? 1 : 0, honoring.fullIterations);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    public void bindsExpectedValues(String name, boolean isResponse, Schema schema) {
        var bound = bind(schema, isResponse, new HintRecordingHeaders(wireHeaders(), true));

        Map<String, Object> expected = new TreeMap<>();
        expected.put("versionId", "v1");
        expected.put("contentLength", 42);
        expected.put("tags", List.of("a", "b"));
        if (schema == WITH_PREFIX) {
            expected.put("meta", Map.of("color", "red", "size", "L"));
        }
        assertEquals(expected, bound);
    }

    private static Map<String, Object> bind(Schema schema, boolean isResponse, HttpHeaders headers) {
        var deserializer = HttpBindingDeserializer.builder()
                .payloadCodec(NOOP_CODEC)
                .headers(headers)
                .isResponse(isResponse)
                .requestPathLabels(Map.of())
                .build();

        Map<String, Object> result = new TreeMap<>();
        deserializer.readStruct(schema, result, (state, member, d) -> {
            Object value = switch (member.memberName()) {
                case "contentLength" -> d.readInteger(member);
                case "tags" -> {
                    List<String> values = new ArrayList<>();
                    d.readList(member, values, (list, m) -> list.add(m.readString(TAGS.listMember())));
                    yield values;
                }
                case "meta" -> {
                    Map<String, String> values = new LinkedHashMap<>();
                    d.readStringMap(member, values, (map, key, m) -> map.put(key, m.readString(member)));
                    yield values;
                }
                default -> d.readString(member);
            };
            state.put(member.memberName(), value);
        });
        return result;
    }

    /**
     * Records the hint it receives. When honoring it, reports only hinted names via per-name lookups (like a servlet
     * adapter would), and counts full iterations instead of allowing them silently.
     */
    private static final class HintRecordingHeaders implements HttpHeaders {
        private final HttpHeaders delegate;
        private final boolean honorHint;
        private Set<String> hint;
        private int fullIterations;

        HintRecordingHeaders(HttpHeaders delegate, boolean honorHint) {
            this.delegate = delegate;
            this.honorHint = honorHint;
        }

        @Override
        public <C> void forEachEntry(Set<String> nameHint, C contextValue, HeaderWithValueConsumer<C> consumer) {
            this.hint = new HashSet<>(nameHint);
            if (!honorHint) {
                delegate.forEachEntry(contextValue, consumer);
                return;
            }
            for (String name : nameHint) {
                String value = delegate.firstValue(name);
                if (value != null) {
                    consumer.accept(contextValue, name, value);
                }
            }
        }

        @Override
        public <C> void forEachEntry(C contextValue, HeaderWithValueConsumer<C> consumer) {
            fullIterations++;
            delegate.forEachEntry(contextValue, consumer);
        }

        @Override
        public void forEachEntry(BiConsumer<String, String> consumer) {
            fullIterations++;
            delegate.forEachEntry(consumer);
        }

        @Override
        public String firstValue(String name) {
            return delegate.firstValue(name);
        }

        @Override
        public List<String> allValues(String name) {
            return delegate.allValues(name);
        }

        @Override
        public int size() {
            throw new AssertionError("size() must not be called");
        }

        @Override
        public Map<String, List<String>> map() {
            throw new AssertionError("map() must not be called");
        }
    }
}
