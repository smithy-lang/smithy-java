/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;

/**
 * Where an {@link EmfSink} writes its events.
 *
 * <p>Each call has one whole event: a line of JSON in UTF-8 that ends with a newline and has no other newline. Calls come
 * from many threads at the same time, usually the threads that end a request, so a destination must be safe for that,
 * must keep each event in one piece, and should not block for long. The sink logs what a destination throws.
 */
@FunctionalInterface
public interface EmfDestination {

    /**
     * Writes one event.
     *
     * @param buffer holds the event. It is only lent: do not change it, and copy what is needed after the call returns
     * @param offset where the event starts
     * @param length how many bytes it has, with the newline
     */
    void write(byte[] buffer, int offset, int length) throws IOException;

    /**
     * {@code System.out}, as it is at the time of each write. This is what AWS Lambda and most container log drivers send
     * to CloudWatch Logs. Each event is one write and is flushed.
     */
    static EmfDestination standardOutput() {
        return PrintStreamDestination.STANDARD_OUTPUT;
    }

    /**
     * A stream. Each event is one write under a lock, and is flushed. The stream is not closed. Give all the sinks that write
     * to one stream the same destination, because the lock is the destination's. A {@link PrintStream} is the exception: it has
     * a lock already, and that one is used.
     *
     * <p>If the stream throws, a part of the event may have been written. The next event then starts on a new line.
     */
    static EmfDestination of(OutputStream stream) {
        return stream instanceof PrintStream print
                ? new PrintStreamDestination(print)
                : new StreamDestination(stream);
    }
}
