/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.SerializableStruct;

/**
 * One benchmark case: the input a client sends and the output the handler returns.
 *
 * <p>A request case exercises server deserialization of the fixture input and returns a minimal output. A response
 * case sends a minimal input and exercises server serialization of the fixture output.
 *
 * @param fixtureBodyBytes size of a response case's wire fixture body, or {@link #NO_FIXTURE}. The server's
 *        response is checked against it, because the typed output was produced by a decoder that could itself
 *        have dropped part of the fixture.
 */
record ServerCase(
        String id,
        ServerProtocol protocol,
        String operationName,
        Source source,
        ApiOperation<SerializableStruct, SerializableStruct> operation,
        SerializableStruct input,
        SerializableStruct output,
        int fixtureBodyBytes,
        String fingerprint) {

    /** For a request case, which has no response fixture. */
    static final int NO_FIXTURE = -1;

    enum Source {
        REQUEST("request"),
        RESPONSE("response");

        private final String label;

        Source(String label) {
            this.label = label;
        }

        String label() {
            return label;
        }
    }
}
