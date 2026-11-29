/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import software.amazon.smithy.java.core.schema.SerializableStruct;

/**
 * What every benchmark operation handler does: return the current case's output, built before measurement.
 *
 * <p>The handler does no work of its own. It records the input it received only during the checked call that
 * precedes warmup. The two injections exist to verify the benchmark itself and are off in normal runs.
 */
final class CurrentCase {

    private final long spinNanos;
    private final long lockSleepNanos;
    private final ReentrantLock globalLock = new ReentrantLock();

    private volatile SerializableStruct output;
    private volatile boolean recording;
    private volatile SerializableStruct lastInput;

    CurrentCase() {
        this(0, 0);
    }

    /**
     * @param spinNanos busy-spin this long in every call: a known CPU cost per request
     * @param lockSleepNanos sleep this long while holding one global lock: contention that costs wall time, not CPU
     */
    CurrentCase(long spinNanos, long lockSleepNanos) {
        this.spinNanos = spinNanos;
        this.lockSleepNanos = lockSleepNanos;
    }

    void output(SerializableStruct output) {
        this.output = output;
    }

    void recording(boolean recording) {
        this.lastInput = null;
        this.recording = recording;
    }

    SerializableStruct lastInput() {
        return lastInput;
    }

    @SuppressWarnings("unchecked")
    <O> O handle(SerializableStruct input) {
        if (recording) {
            lastInput = input;
        }
        if (spinNanos > 0) {
            long deadline = System.nanoTime() + spinNanos;
            while (System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
        }
        if (lockSleepNanos > 0) {
            globalLock.lock();
            try {
                LockSupport.parkNanos(lockSleepNanos);
            } finally {
                globalLock.unlock();
            }
        }
        return (O) output;
    }
}
