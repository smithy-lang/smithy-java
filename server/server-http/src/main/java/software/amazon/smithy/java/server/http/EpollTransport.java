/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import io.netty.channel.unix.Buffer;
import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicReferenceArray;
import software.amazon.smithy.java.http.epoll.EpollChannel;

/**
 * A socket registered once with the server's epoll runtime. A blocked reader or writer is parked and then unparked
 * directly by a poller thread; no epoll registration changes per operation, and the JDK's poller is not involved.
 *
 * <p>The kernel calls need off-heap memory and the engine works on arrays, so each operation borrows a scratch
 * buffer and copies, which is the copy a JDK socket makes internally too. A scratch buffer is held only around a
 * non-blocking call for reads, never while a reader waits, so idle connections hold none.
 */
final class EpollTransport extends Transport {

    private static final int SCRATCH_SIZE = 64 * 1024;
    private static final int SLOTS = 256;
    private static final int PROBES = 4;
    private static final AtomicReferenceArray<ByteBuffer> SCRATCH = new AtomicReferenceArray<>(SLOTS);

    private final EpollChannel channel;

    EpollTransport(EpollChannel channel) {
        this.channel = channel;
    }

    private static ByteBuffer acquire() {
        int start = (int) Thread.currentThread().threadId();
        for (int i = 0; i < PROBES; i++) {
            ByteBuffer buffer = SCRATCH.getAndSet((start + i) & (SLOTS - 1), null);
            if (buffer != null) {
                return buffer;
            }
        }
        return ByteBuffer.allocateDirect(SCRATCH_SIZE);
    }

    private static void release(ByteBuffer buffer) {
        int start = (int) Thread.currentThread().threadId();
        for (int i = 0; i < PROBES; i++) {
            if (SCRATCH.compareAndSet((start + i) & (SLOTS - 1), null, buffer)) {
                return;
            }
        }
        // Every nearby slot is full: let this one go.
    }

    @Override
    int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) {
            return 0;
        }
        int want = Math.min(length, SCRATCH_SIZE);
        for (;;) {
            ByteBuffer scratch = acquire();
            int n;
            try {
                n = channel.tryReadAddress(Buffer.memoryAddress(scratch), 0, want);
                if (n > 0) {
                    scratch.get(0, buffer, offset, n);
                }
            } finally {
                release(scratch);
            }
            if (n != 0) {
                return n;
            }
            // Nothing to read yet: wait without holding a scratch buffer.
            channel.awaitReadable();
        }
    }

    @Override
    void write(byte[] buffer, int offset, int length) throws IOException {
        ByteBuffer scratch = acquire();
        try {
            long address = Buffer.memoryAddress(scratch);
            while (length > 0) {
                int n = Math.min(length, SCRATCH_SIZE);
                scratch.put(0, buffer, offset, n);
                channel.writeAddress(address, 0, n);
                offset += n;
                length -= n;
            }
        } finally {
            release(scratch);
        }
    }

    @Override
    void shutdownOutput() throws IOException {
        channel.shutdownOutput();
    }

    @Override
    void close() {
        channel.close();
    }

    @Override
    boolean isClosed() {
        return !channel.isOpen();
    }

    @Override
    SocketAddress remoteAddress() {
        return channel.remoteAddress();
    }

    @Override
    SocketAddress localAddress() {
        return channel.localAddress();
    }
}
