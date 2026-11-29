/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import io.netty.channel.unix.Buffer;
import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import software.amazon.smithy.java.http.epoll.EpollChannel;

/**
 * A socket registered once with the server's epoll runtime. A blocked reader or writer is parked and then unparked
 * directly by a poller thread; no epoll registration changes per operation, and the JDK's poller is not involved.
 *
 * <p>The kernel calls need off-heap memory and the engine works on arrays, so each operation borrows a scratch
 * buffer and copies, which is the copy a JDK socket makes internally too. A scratch buffer is held only around a
 * non-blocking call, never while a reader or writer waits, so idle connections and stalled peers hold none and the
 * number in use is bounded by the threads running at once, not by the number of connections.
 */
final class EpollTransport extends Transport {

    private static final int SCRATCH_SIZE = 64 * 1024;
    /** At most this many scratch buffers are kept; 16 MB of direct memory in all. */
    static final int POOL_SLOTS = 256;
    private static final int SLOTS = POOL_SLOTS;
    private static final int PROBES = 8;
    private static final AtomicReferenceArray<ByteBuffer> SCRATCH = new AtomicReferenceArray<>(SLOTS);

    /** Scratch buffers ever allocated, for tests and diagnostics. */
    static final AtomicLong ALLOCATED = new AtomicLong();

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
        ALLOCATED.incrementAndGet();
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
        while (length > 0) {
            int chunk = Math.min(length, SCRATCH_SIZE);
            int n;
            ByteBuffer scratch = acquire();
            try {
                scratch.put(0, buffer, offset, chunk);
                n = channel.tryWriteAddress(Buffer.memoryAddress(scratch), 0, chunk);
            } finally {
                release(scratch);
            }
            if (n > 0) {
                offset += n;
                length -= n;
            } else {
                // The peer is not reading. Wait without a scratch buffer, so that stalled peers cost no direct
                // memory, and copy again from the caller's array afterwards.
                channel.awaitWritable();
            }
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
