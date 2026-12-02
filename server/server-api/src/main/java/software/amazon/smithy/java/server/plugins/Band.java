/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

/**
 * Where an interceptor belongs inside a {@link Point}, without naming anyone: everything {@code EARLY} runs before
 * everything {@code NORMAL}, which runs before everything {@code LATE}.
 *
 * <p>A band is a partition, not a promise: {@code LATE} does not mean last, and two interceptors in one band are
 * ordered like any two, by the order they were declared in. There are three and not a number, so that they cannot
 * be used to outbid each other.
 */
public enum Band {
    EARLY,
    /** The default. */
    NORMAL,
    LATE
}
