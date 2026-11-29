/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;

/**
 * Serializes HTTP/1.1 requests from the URI's raw path and query, then headers in their original order and case, then the body.
 * Adds a Host header first if absent. Unlike smithy-java's HTTP client, it preserves header order and case
 * and does not add Content-Length: 0 to a bodyless request.
 */
final class Http1RequestBytes {

    private Http1RequestBytes() {}

    static byte[] of(HttpRequest request) {
        SmithyUri uri = request.uri();
        var head = new StringBuilder(512);
        head.append(request.method()).append(' ').append(target(uri)).append(" HTTP/1.1\r\n");

        HttpHeaders headers = request.headers();
        if (headers.firstValue("host") == null) {
            head.append("Host: ").append(uri.getHost());
            if (uri.getPort() != -1 && uri.getPort() != defaultPort(uri.getScheme())) {
                head.append(':').append(uri.getPort());
            }
            head.append("\r\n");
        }
        headers.forEachEntry(head, (sb, name, value) -> sb.append(name).append(": ").append(value).append("\r\n"));
        head.append("\r\n");

        byte[] body = bytes(request.body());
        // Invalid framing, including on a bodyless request, would desynchronize the replay connection.
        if (headers.firstValue("transfer-encoding") != null) {
            throw new IllegalStateException(
                    "The request uses Transfer-Encoding, which the capturing transport does not write");
        }
        Long declared = headers.contentLength();
        if (declared == null ? body.length > 0 : declared != body.length) {
            throw new IllegalStateException("The request declares Content-Length " + declared
                    + " but its body holds " + body.length + " bytes");
        }

        byte[] headBytes = head.toString().getBytes(StandardCharsets.ISO_8859_1);
        byte[] wire = new byte[headBytes.length + body.length];
        System.arraycopy(headBytes, 0, wire, 0, headBytes.length);
        System.arraycopy(body, 0, wire, headBytes.length, body.length);
        return wire;
    }

    /** The request target in origin form, from the URI's raw (percent-encoded) path and query. */
    static String target(SmithyUri uri) {
        String path = uri.getPath();
        String target = path == null || path.isEmpty() ? "/" : path;
        String query = uri.getQuery();
        return query != null && !query.isEmpty() ? target + '?' + query : target;
    }

    /** Reads a body to the end. A null body is empty. */
    static byte[] bytes(DataStream body) {
        if (body == null) {
            return new byte[0];
        }
        var sink = new ByteArrayOutputStream();
        try {
            body.writeTo(sink);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return sink.toByteArray();
    }

    private static int defaultPort(String scheme) {
        return "https".equalsIgnoreCase(scheme) ? 443 : 80;
    }
}
