/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

import java.io.IOException;
import java.io.PrintStream;

/** See {@link EmfDestination#standardOutput()}. */
enum StandardOutput implements EmfDestination {
    INSTANCE;

    /** The stream that may have the last event in part, or null. {@code System.out} can be replaced after that. */
    private volatile PrintStream broken;

    @Override
    public void write(byte[] buffer, int offset, int length) throws IOException {
        PrintStream out = System.out;
        if (broken == out) {
            out.write('\n');
        }
        // One call, which a PrintStream does under its own lock, so that nothing else is printed into the event.
        out.write(buffer, offset, length);
        // This flushes, and it is the only way to learn of an error: a PrintStream does not throw.
        if (out.checkError()) {
            broken = out;
            throw new IOException("System.out reports an error");
        }
        if (broken != null) {
            broken = null;
        }
    }
}
