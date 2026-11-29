/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.util.List;
import java.util.Map;

/** One complete HTTP/1.1 response: status, header fields in wire order, and the decoded body. */
public record RawResponse(int status, List<Map.Entry<String, String>> headers, byte[] body) {

    /** The first value of a header, matched without regard to case, or null. */
    public String firstHeader(String name) {
        for (var header : headers) {
            if (header.getKey().equalsIgnoreCase(name)) {
                return header.getValue();
            }
        }
        return null;
    }
}
