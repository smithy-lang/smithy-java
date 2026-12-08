/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.api;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;

public class SmithyHttpMessageTest {
    @Test
    public void canAddHeadersToImmutableHeaders() throws Exception {
        var r = HttpRequest.create()
                .setMethod("GET")
                .setUri(new URI("https://example.com"))
                .setHeaders(HttpHeaders.of(Map.of("foo", List.of("bar"))))
                .toUnmodifiable();

        var mod = r.toModifiableCopy();
        mod.headers().addHeader("foo", "bar2");
        mod.headers().addHeaders(HttpHeaders.of(Map.of("foo", List.of("bar3"))));

        assertThat(mod.headers().allValues("foo"), contains("bar", "bar2", "bar3"));
    }

    // Body-derived headers (Content-Length and a fallback Content-Type) must not depend on whether setBody or
    // setHeaders is called first.

    private static final byte[] BYTES = "hello".getBytes(StandardCharsets.UTF_8);

    static Stream<Arguments> messages() {
        Supplier<ModifiableHttpMessage<?>> request = () -> HttpRequest.create()
                .setMethod("POST")
                .setUri(SmithyUri.of("https://example.com"));
        Supplier<ModifiableHttpMessage<?>> response = HttpResponse::create;
        return Stream.of(Arguments.of("request", request), Arguments.of("response", response));
    }

    private static DataStream body() {
        return DataStream.ofBytes(BYTES, "text/plain");
    }

    private static HttpHeaders headers(Map<String, List<String>> values) {
        return HttpHeaders.ofModifiable(values);
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("messages")
    void bodyThenHeadersKeepsBodyHeaders(String kind, Supplier<ModifiableHttpMessage<?>> factory) {
        var message = factory.get().setBody(body()).setHeaders(headers(Map.of("x-id", List.of("abc"))));

        assertThat(message.headers().allValues("content-length"), contains("5"));
        assertThat(message.headers().allValues("content-type"), contains("text/plain"));
        assertThat(message.headers().allValues("x-id"), contains("abc"));
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("messages")
    void headersThenBodyKeepsBodyHeaders(String kind, Supplier<ModifiableHttpMessage<?>> factory) {
        var message = factory.get().setHeaders(headers(Map.of("x-id", List.of("abc")))).setBody(body());

        assertThat(message.headers().allValues("content-length"), contains("5"));
        assertThat(message.headers().allValues("content-type"), contains("text/plain"));
        assertThat(message.headers().allValues("x-id"), contains("abc"));
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("messages")
    void explicitHeadersWinOverBodyDerivedValues(String kind, Supplier<ModifiableHttpMessage<?>> factory) {
        var message = factory.get()
                .setBody(body())
                .setHeaders(headers(Map.of(
                        "content-length",
                        List.of("99"),
                        "content-type",
                        List.of("application/json"))));

        assertThat(message.headers().allValues("content-length"), contains("99"));
        assertThat(message.headers().allValues("content-type"), contains("application/json"));
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("messages")
    void withoutBodySetHeadersAddsNoContentLength(String kind, Supplier<ModifiableHttpMessage<?>> factory) {
        var message = factory.get().setHeaders(headers(Map.of("x-id", List.of("abc"))));

        assertThat(message.headers().allValues("content-length"), empty());
        assertThat(message.headers().allValues("content-type"), empty());
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("messages")
    void clearedBodyAddsNoContentLengthOnSetHeaders(String kind, Supplier<ModifiableHttpMessage<?>> factory) {
        var message = factory.get().setBody(body()).setBody(null).setHeaders(headers(Map.of()));

        assertThat(message.headers().allValues("content-length"), empty());
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("messages")
    void unknownLengthBodyAddsNoContentLength(String kind, Supplier<ModifiableHttpMessage<?>> factory) {
        var message = factory.get()
                .setBody(DataStream.ofInputStream(new ByteArrayInputStream(BYTES)))
                .setHeaders(headers(Map.of()));

        assertThat(message.headers().allValues("content-length"), empty());
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("messages")
    void modifiableCopyKeepsBodyHeadersOnSetHeaders(String kind, Supplier<ModifiableHttpMessage<?>> factory) {
        ModifiableHttpMessage<?> original = factory.get().setBody(body());
        ModifiableHttpMessage<?> copy = original instanceof ModifiableHttpRequest r
                ? r.toModifiableCopy()
                : ((ModifiableHttpResponse) original).toModifiableCopy();
        copy.setHeaders(headers(Map.of()));

        assertThat(copy.headers().allValues("content-length"), contains("5"));
    }
}
