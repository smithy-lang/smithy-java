/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.netty;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpHeaders;
import org.junit.jupiter.api.Test;

class ResponseFramingTest {

    private static HttpHeaders frame(int status, String method, String contentLength, long bodyLength) {
        var headers = new DefaultHttpHeaders();
        if (contentLength != null) {
            headers.set("content-length", contentLength);
        }
        HttpRequestHandler.setContentLength(headers, status, method, bodyLength);
        return headers;
    }

    @Test
    void contentResponseUsesBodyLength() {
        assertEquals("13", frame(200, "GET", null, 13).get("content-length"));
        // The bytes written are authoritative for a response that carries content.
        assertEquals("13", frame(200, "GET", "42", 13).get("content-length"));
    }

    @Test
    void notModifiedKeepsRepresentationLength() {
        assertEquals("42", frame(304, "GET", "42", 0).get("content-length"));
        assertNull(frame(304, "GET", null, 0).get("content-length"));
    }

    @Test
    void headKeepsRepresentationLength() {
        assertEquals("42", frame(200, "HEAD", "42", 0).get("content-length"));
        assertNull(frame(200, "HEAD", null, 0).get("content-length"));
    }

    @Test
    void notModifiedAndHeadFallBackToSerializedRepresentationLength() {
        // A protocol that serializes the representation without setting Content-Length still gets its length.
        assertEquals("8", frame(304, "GET", null, 8).get("content-length"));
        assertEquals("8", frame(200, "HEAD", null, 8).get("content-length"));
        // A Content-Length the protocol set takes precedence.
        assertEquals("42", frame(304, "GET", "42", 8).get("content-length"));
        assertEquals("42", frame(200, "HEAD", "42", 8).get("content-length"));
    }

    @Test
    void noContentLengthWhereForbidden() {
        assertNull(frame(204, "GET", "42", 0).get("content-length"));
        assertNull(frame(103, "GET", "42", 0).get("content-length"));
        assertNull(frame(200, "CONNECT", "42", 0).get("content-length"));
        assertNull(frame(205, "CONNECT", "0", 0).get("content-length"));
    }

    @Test
    void methodsAreCaseSensitive() {
        // RFC 9110 Section 9.1: "connect" and "head" are not CONNECT and HEAD, so their responses carry content.
        assertEquals("13", frame(200, "connect", "42", 13).get("content-length"));
        assertEquals("13", frame(200, "head", "42", 13).get("content-length"));
    }

    @Test
    void resetContentHasZeroLength() {
        assertEquals("0", frame(205, "GET", null, 0).get("content-length"));
    }
}
