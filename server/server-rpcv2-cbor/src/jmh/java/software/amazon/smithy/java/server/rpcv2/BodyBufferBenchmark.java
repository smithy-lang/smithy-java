/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2;

import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Threads;
import software.amazon.smithy.java.codecs.commons.OutputBuffers;

/**
 * Request-buffer analysis: what it costs to give a request body an array of its own, to take that array from a
 * pool, or to read the body where it already is. The body is copied out of a connection buffer and then every
 * cache line of it is read once, as a parser would.
 *
 * <pre>
 * ./gradlew :server:server-rpcv2-cbor:jmh -Pjmh.includes=BodyBufferBenchmark -Pjmh.profilers=gc -Pjmh.fork=2
 * </pre>
 */
@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class BodyBufferBenchmark {

    @Param({"128", "4096", "65536", "1048576"})
    public int size;

    private byte[] connectionBuffer;
    private final OutputBuffers pool = OutputBuffers.shared();

    @Setup
    public void setup() {
        connectionBuffer = new byte[size];
        for (int i = 0; i < size; i++) {
            connectionBuffer[i] = (byte) i;
        }
    }

    private static long parse(byte[] body, int length) {
        long sum = 0;
        for (int i = 0; i < length; i += 64) {
            sum += body[i];
        }
        return sum;
    }

    /** Today: a new array per request, filled from the connection buffer. */
    @Benchmark
    public long ownArray() {
        byte[] body = new byte[size];
        System.arraycopy(connectionBuffer, 0, body, 0, size);
        return parse(body, size);
    }

    /** A pooled array, filled from the connection buffer and released when the request ends. */
    @Benchmark
    public long pooledArray() {
        byte[] body = pool.acquire(size);
        System.arraycopy(connectionBuffer, 0, body, 0, size);
        long result = parse(body, size);
        pool.release(body);
        return result;
    }

    /** The body parsed where it is, in the connection buffer: no array and no copy. */
    @Benchmark
    public long inPlace() {
        return parse(connectionBuffer, size);
    }

    @Benchmark
    @Threads(8)
    public long ownArray8Threads() {
        return ownArray();
    }

    @Benchmark
    @Threads(8)
    public long pooledArray8Threads() {
        return pooledArray();
    }

    @Benchmark
    @Threads(8)
    public long inPlace8Threads() {
        return inPlace();
    }
}
