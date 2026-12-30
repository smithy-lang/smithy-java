/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Says in the log what could not be written as it was recorded. Each kind of problem is logged when it is first seen, and
 * then at most once a minute with how many there were: a problem is usually in every request. Never the value of
 * a property, which may be private.
 */
final class ProblemLog {

    private static final System.Logger LOGGER = System.getLogger("software.amazon.smithy.java.metrics.emf");
    private static final long EVERY_NANOS = 60_000_000_000L;
    private static final int LONGEST_NAME = 100;

    private final AtomicLongArray last = new AtomicLongArray(Problem.values().length);
    private final AtomicLongArray unreported = new AtomicLongArray(Problem.values().length);

    ProblemLog() {
        long due = System.nanoTime() - EVERY_NANOS;
        for (int i = 0; i < last.length(); i++) {
            last.set(i, due);
        }
    }

    /** Never throws. {@code name} and {@code cause} may be null. */
    void report(Problem problem, String name, Throwable cause) {
        try {
            int i = problem.ordinal();
            long now = System.nanoTime();
            long before = last.get(i);
            if (now - before < EVERY_NANOS || !last.compareAndSet(i, before, now)) {
                unreported.incrementAndGet(i);
                return;
            }
            var message = new StringBuilder(problem.text);
            if (name != null) {
                message.append(". Name: \"");
                appendPrintable(message, name);
                message.append('"');
            }
            long others = unreported.getAndSet(i, 0);
            if (others != 0) {
                message.append(". ").append(others).append(" more since the last message");
            }
            LOGGER.log(System.Logger.Level.WARNING, message.toString(), cause);
        } catch (Throwable t) {
            // A log that fails must not cost the application anything.
        }
    }

    private static void appendPrintable(StringBuilder to, String name) {
        int end = Math.min(name.length(), LONGEST_NAME);
        for (int i = 0; i < end; i++) {
            char c = name.charAt(i);
            to.append(Text.isPrintableAscii(c) ? c : '?');
        }
        if (end < name.length()) {
            to.append("...");
        }
    }
}
