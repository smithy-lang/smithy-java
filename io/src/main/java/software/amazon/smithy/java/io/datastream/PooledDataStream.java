/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.io.datastream;

import java.nio.ByteBuffer;

/**
 * A replayable in-memory stream with pooled storage.
 *
 * <p>The client pipeline owns request leases and releases them after the call completes, including retries.
 * Call {@link #copy()} before release to retain the content.
 * Reads after release throw {@link IllegalStateException}.
 *
 * <p>Read methods use storage as follows:
 * <ul>
 *     <li>{@code writeTo}, {@link #forEachBuffer}, and {@link #copy()} read pooled storage directly.</li>
 *     <li>{@link #asByteBuffer()}, {@link #asInputStream()}, {@link #asChannel()}, and {@code subscribe}
 *         use a private copy created on the first such read and reused for later reads.
 *         These views remain valid after release.</li>
 * </ul>
 *
 * <p>Pooled streams are not thread-safe.
 * Complete all reads before release. If a reader can continue after the transport returns, call {@link #abandon()}.
 *
 * <p>Wrappers that read pooled storage must implement this interface. {@link ForwardingPooledDataStream}
 * forwards the lifecycle methods to the wrapped lease.
 */
public interface PooledDataStream extends DataStream {
    /**
     * Ends the lease and returns its storage to the pool unless abandoned.
     * Complete all reads before calling this method. Repeated calls are safe.
     */
    void release();

    /**
     * @return true if the stream was released and can no longer be read
     */
    boolean isReleased();

    /**
     * Prevents recycling when an uncontrolled reader can still access pooled storage.
     * Call this before returning from a transport while an upload worker can still read.
     * Calls after release have no effect.
     */
    void abandon();

    /**
     * @return true if a read created a private copy or {@link #abandon()} was called before release
     */
    boolean escaped();

    /**
     * Gives the owner of the lease a view of the pooled storage itself, without a copy.
     *
     * <p>The view is valid until {@link #release()}: unlike a buffer visited by {@link #forEachBuffer}, it may be
     * kept across calls. Only the owner may ask for it, and the owner answers for everything that reads it: the
     * view must not reach code that can keep it, and must not be read after release, when the storage belongs to
     * someone else. Taking it does not make the stream {@link #escaped()}.
     *
     * @return a view of the content, or null if this stream cannot expose its storage, as a wrapper that
     *         transforms the content cannot. Use {@link #copy()} then.
     * @throws IllegalStateException if this stream was released
     */
    default ByteBuffer leasedBuffer() {
        return null;
    }

    /**
     * Copies the content into an unpooled stream.
     *
     * @return a replayable copy with the same content type
     * @throws IllegalStateException if this stream was released
     */
    DataStream copy();

    /**
     * Does nothing so the body remains available for retries.
     * Use {@link #release()} to end the lease.
     */
    @Override
    default void close() {}
}
