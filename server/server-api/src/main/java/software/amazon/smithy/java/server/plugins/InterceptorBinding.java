/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

/**
 * Says where one interceptor goes: the operations it runs for, and its place at each {@link Point} it takes part
 * in. An interceptor takes part in the points whose hook it overrides, and in {@link Point#INTERCEPT_CALL} if it
 * wraps calls; it is ordered separately at each of them, so one object can be early at one point and late at
 * another. Naming a point it does not take part in fails the build.
 */
public interface InterceptorBinding {

    /**
     * Narrows the operations the interceptor runs for. With a scope other than {@link OperationScope#ALL} the
     * binding is scoped: see {@link OperationScope} for what that leaves out. Called twice, both scopes apply.
     */
    InterceptorBinding scope(OperationScope scope);

    /**
     * Lets a scoped binding take part in {@code readBeforeExecution} and {@code modifyBeforeRouting}. Those run
     * before the operation is known, so this means every request: the interceptor then sees the start of requests
     * whose later hooks it is not part of. A scoped binding whose interceptor overrides one of the two hooks must
     * say this, or the build fails.
     */
    InterceptorBinding alsoBeforeRouting();

    /**
     * Lets a scoped binding take part in the response and completion hooks of requests that were never routed to
     * an operation. Without this it does not see them.
     */
    InterceptorBinding alsoUnrouted();

    /** The band at every point the interceptor takes part in. The default is {@link Band#NORMAL}. */
    InterceptorBinding band(Band band);

    /** The band at one point, in place of the one given with {@link #band(Band)}. */
    InterceptorBinding at(Point point, Band band);
}
