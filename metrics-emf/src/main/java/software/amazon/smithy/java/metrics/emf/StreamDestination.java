/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/** See {@link EmfDestination#of}. */
final class StreamDestination implements EmfDestination {

    private final OutputStream stream;
    /** Not a monitor: a virtual thread that waits for one holds on to its carrier before Java 24. */
    private final ReentrantLock lock = new ReentrantLock();
    /** Whether the last event may be there in part. */
    private boolean broken;

    StreamDestination(OutputStream stream) {
        this.stream = Objects.requireNonNull(stream, "stream");
    }

    @Override
    public void write(byte[] buffer, int offset, int length) throws IOException {
        lock.lock();
        try {
            boolean newLine = broken;
            broken = true;
            if (newLine) {
                stream.write('\n');
            }
            stream.write(buffer, offset, length);
            stream.flush();
            // It does not throw.
            if (stream instanceof PrintStream print && print.checkError()) {
                throw new IOException("The PrintStream reports an error");
            }
            broken = false;
        } finally {
            lock.unlock();
        }
    }
}
