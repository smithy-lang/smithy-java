/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

/**
 * How large to make the array a request body is being buffered into, for the transports.
 *
 * <p>A body's first array is small: at most the transport's preallocation cap (64 KB), however long the request
 * says its body is, because a declared length is only a claim until the bytes arrive. Every later array is sized
 * here, from what has actually arrived:
 * <ul>
 *     <li>With a declared length, {@link #next} multiplies by four, and goes to the declared length as soon as
 *     that is less than a quarter more. The array is then less than five times what the peer has sent, and the
 *     last step never falls a few bytes short. While it grows a body is copied between a third of its size (a
 *     length on or just over a step) and a little more than once (a length just over five times a step), where
 *     doubling copies it once to twice.</li>
 *     <li>Without one, {@link #grow} doubles, since there is no length to aim at.</li>
 * </ul>
 * No array is larger than {@link #MAX_BUFFERED}, which is also the largest body that can be buffered at all.
 */
public final class BodyGrowth {

    /** The largest body that can be buffered: what one array can hold. Streamed bodies have no such limit. */
    public static final int MAX_BUFFERED = Integer.MAX_VALUE - 8;

    private BodyGrowth() {}

    /**
     * The limit for a buffered body under a configured maximum: the maximum, or what an array can hold if that
     * is less. Lengths must be compared with this before they are narrowed to {@code int}.
     */
    public static int limit(long maxBytes) {
        return (int) Math.max(0, Math.min(maxBytes, MAX_BUFFERED));
    }

    /**
     * The size of the next array for a body with a declared length.
     *
     * @param filled bytes received so far, more than 0
     * @param declared the declared length, more than {@code filled} and at most {@link #MAX_BUFFERED}
     * @return more than {@code filled}, less than five times {@code filled}, and at most {@code declared}; when
     *         it is not {@code declared}, at least a quarter of it is still to come
     */
    public static int next(int filled, long declared) {
        long next = Math.min(declared, filled * 4L);
        return (int) (declared - next < next / 4 ? declared : next);
    }

    /**
     * The size of the next array for a body without a declared length.
     *
     * @param capacity the size of the array that is full
     * @param needed bytes the next array must hold, at most {@code cap}
     * @param cap the largest array to allocate, at most {@link #MAX_BUFFERED}
     * @return at least {@code needed} and at most {@code cap}
     */
    public static int grow(int capacity, long needed, long cap) {
        return (int) Math.min(cap, Math.max(needed, capacity * 2L));
    }
}
