/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

import java.io.IOException;
import java.io.PrintStream;

/**
 * A {@link PrintStream}, or {@code System.out} as it is at the time of each write.
 *
 * <p>This has no lock of its own. A thread that ends a record can already hold the stream's lock, to print a few lines
 * together, and would then wait for ours while the thread that has ours waits for the stream's. The stream's lock is
 * enough to keep an event whole, because an event is one call.
 */
final class PrintStreamDestination implements EmfDestination {

    static final PrintStreamDestination STANDARD_OUTPUT = new PrintStreamDestination(null);

    /** Null for {@code System.out}. */
    private final PrintStream stream;
    /**
     * The stream that may have a part of an event, or null. It stays, because a PrintStream reports an error for good. An
     * event that another thread writes just as the first error happens can still end up behind that part.
     */
    private volatile PrintStream broken;

    PrintStreamDestination(PrintStream stream) {
        this.stream = stream;
    }

    @Override
    public void write(byte[] buffer, int offset, int length) throws IOException {
        PrintStream out = stream == null ? System.out : stream;
        boolean whole = false;
        try {
            if (broken == out) {
                byte[] onANewLine = new byte[length + 1];
                onANewLine[0] = '\n';
                System.arraycopy(buffer, offset, onANewLine, 1, length);
                out.write(onANewLine, 0, length + 1);
            } else {
                out.write(buffer, offset, length);
            }
            // This flushes, and it is the only way to learn of an error: a PrintStream does not throw an IOException.
            whole = !out.checkError();
        } finally {
            if (!whole) {
                broken = out;
            }
        }
        if (!whole) {
            throw new IOException("The PrintStream reports an error");
        }
    }
}
