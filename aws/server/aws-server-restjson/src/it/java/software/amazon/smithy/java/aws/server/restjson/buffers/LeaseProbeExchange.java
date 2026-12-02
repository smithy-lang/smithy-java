/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.server.restjson.buffers;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import software.amazon.smithy.java.codecs.commons.OutputBuffers;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.server.ConnectionInfo;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.ServerExchange;

/**
 * An exchange that copies the response body it is given, as a transport must, and remembers which array the
 * body was a view of: an array of exactly the body's size is the response's own, a larger one came from the
 * codecs' pool.
 */
final class LeaseProbeExchange implements ServerExchange {

    private final InProcessExchange request;
    int status;
    HttpHeaders headers;
    byte[] sent;
    byte[] backingArray;
    DataStream stream;

    LeaseProbeExchange(HttpRequest request) {
        this.request = new InProcessExchange(request);
    }

    /** Whether the body was a view of a pooled array. */
    boolean leased() {
        return backingArray != null && backingArray.length > sent.length
                && backingArray.length >= 4096
                && Integer.bitCount(backingArray.length) == 1;
    }

    /**
     * Takes arrays of the body's size class from the codecs' pool, on the thread that served the request, until
     * it is handed the very array the body was in: proof that the array went back to the pool. Overwrites it
     * and returns everything it took.
     */
    boolean takeBodyArrayFromPoolAndOverwrite() {
        var pool = OutputBuffers.shared();
        var taken = new ArrayList<byte[]>();
        boolean found = false;
        for (int i = 0; i < 8 && !found; i++) {
            byte[] candidate = pool.acquire(backingArray.length);
            taken.add(candidate);
            found = candidate == backingArray;
        }
        if (found) {
            Arrays.fill(backingArray, (byte) 0x5A);
        }
        for (byte[] candidate : taken) {
            pool.release(candidate);
        }
        return found;
    }

    @Override
    public void respond(int status, HttpHeaders headers, ByteBuffer body) {
        this.status = status;
        this.headers = headers;
        this.backingArray = body.hasArray() ? body.array() : null;
        this.sent = new byte[body.remaining()];
        body.get(body.position(), sent);
    }

    @Override
    public void respond(int status, HttpHeaders headers, DataStream body) {
        this.status = status;
        this.headers = headers;
        this.stream = body;
    }

    @Override
    public boolean isCommitted() {
        return sent != null || stream != null;
    }

    @Override
    public String method() {
        return request.method();
    }

    @Override
    public String path() {
        return request.path();
    }

    @Override
    public String rawQuery() {
        return request.rawQuery();
    }

    @Override
    public HttpHeaders headers() {
        return request.headers();
    }

    @Override
    public HttpVersion version() {
        return request.version();
    }

    @Override
    public ConnectionInfo connection() {
        return ConnectionInfo.UNKNOWN;
    }

    @Override
    public long contentLength() {
        return request.contentLength();
    }

    @Override
    public ByteBuffer readBody(long maxBytes) {
        return request.readBody(maxBytes);
    }

    @Override
    public InputStream bodyStream() {
        return request.bodyStream();
    }
}
