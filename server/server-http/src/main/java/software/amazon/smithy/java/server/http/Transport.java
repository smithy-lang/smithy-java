/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import java.io.IOException;
import java.net.SocketAddress;

/**
 * A connected socket as the engine uses it: blocking reads and writes of byte arrays on a virtual thread.
 *
 * <p>Two implementations exist and a server uses only one of them, so calls through this type stay monomorphic.
 */
abstract sealed class Transport permits JdkTransport, EpollTransport, TlsTransport {

    /**
     * Reads at least one byte, blocking until some are available.
     *
     * @return the number of bytes read, or -1 at the end of the stream or if the transport was closed
     */
    abstract int read(byte[] buffer, int offset, int length) throws IOException;

    /** Writes all the bytes, blocking until they have been handed to the kernel. */
    abstract void write(byte[] buffer, int offset, int length) throws IOException;

    /** Ends the output stream, leaving input open. */
    abstract void shutdownOutput() throws IOException;

    /** Closes the socket. A thread blocked in {@link #read} or {@link #write} is released. Never throws. */
    abstract void close();

    abstract boolean isClosed();

    abstract SocketAddress remoteAddress();

    abstract SocketAddress localAddress();
}
