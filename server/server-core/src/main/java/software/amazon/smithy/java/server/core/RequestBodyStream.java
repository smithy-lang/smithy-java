/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.io.InputStream;
import java.nio.ByteBuffer;
import software.amazon.smithy.java.io.datastream.DataStream;

/**
 * The request body as interceptors see it: read from the exchange only when something asks for it.
 */
final class RequestBodyStream implements DataStream {

    private final ServerCall call;

    RequestBodyStream(ServerCall call) {
        this.call = call;
    }

    @Override
    public long contentLength() {
        return call.contentLength();
    }

    @Override
    public String contentType() {
        return call.headers().contentType();
    }

    @Override
    public boolean isReplayable() {
        var plan = call.plan;
        return call.bodyBuffered() || plan == null || !plan.streamingInput();
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public ByteBuffer asByteBuffer() {
        return call.readOnlyBody();
    }

    @Override
    public InputStream asInputStream() {
        var plan = call.plan;
        if (plan != null && plan.streamingInput()) {
            return call.bodyStream();
        }
        // Buffer so that the protocol can still read the body after an interceptor has.
        call.body();
        return call.bodyStream();
    }
}
