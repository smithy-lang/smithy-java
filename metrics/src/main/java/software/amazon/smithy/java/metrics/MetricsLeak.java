/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

/**
 * A child or a record that was garbage collected without having been closed. {@link MetricsSink#leaked} is given
 * one for each place in the code that leaks, at most once an hour. {@link #toString()} says it in words.
 *
 * <p>Only a sample of the handles is watched: the first 10 made in a second, unless
 * {@code -Dsmithy.java.metrics.leakSampling} says otherwise. So the numbers say that there is a leak, not how
 * large it is.
 *
 * @param child true for a child ({@link MetricsWriter#newChild()}); false for a record that was opened with
 *        {@link MetricsRecord#open} or started with {@link MetricsRecord#newUnitOfWork()}
 * @param site where the handle was made, as a stack trace. It is not an error that was thrown.
 * @param sameSite how many leaks with this stack trace have been counted since it was last reported, this one
 *        included. The count starts again if the library has had to forget the stack trace, which it does after
 *        an hour if there are very many different ones
 * @param total how many leaks this JVM had found when this was reported, reported or not
 */
public record MetricsLeak(boolean child, Throwable site, long sameSite, long total) {

    /**
     * How many leaks this JVM has found until now, reported or not: for a gauge or an alarm.
     */
    public static long found() {
        return LeakDetector.found();
    }

    @Override
    public String toString() {
        return (child
                ? "A child of a metrics record, made with newChild(), was dropped without being closed."
                : "A metrics record, made with open() or newUnitOfWork(), was dropped without being closed, so it "
                        + "was never delivered.")
                + " The stack trace shows where it was made. Leaks counted from there since the last report or reset: "
                + sameSite
                + "; in this JVM: " + total + ". This is reported once an hour for each stack trace. By default "
                + "only a sample is watched; -D" + LeakDetector.PROPERTY + "=all watches every one.";
    }
}
