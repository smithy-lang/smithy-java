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
 *
 * <p>Inside a point, {@linkplain Band bands} come first, then the {@linkplain Rule rules}, and what they leave open
 * is decided by the order of the declarations on the builder. Every rule has an id, made of who declared it, the
 * point ({@code *} for the forms that hold at every point), the relation and the target, such as
 * {@code plugin:example.integrity/digest:MODIFY_BEFORE_TRANSMIT:after?:example.compression}; the report lists
 * them, and {@code ServerBuilder.waiveRule} removes one by its id.
 *
 * <p>A binding is written while the placement or the plugin's {@code assemble} runs, and is closed afterwards.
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

    /** Required rules at one point. See {@link Rule}. */
    InterceptorBinding at(Point point, Rule... rules);

    /**
     * The interceptor runs before the target at every point where both take part. The target must have a
     * contribution at one of those points at least, or the build fails.
     */
    InterceptorBinding before(Target target);

    /** As {@link #before(Target)}, after the target. */
    InterceptorBinding after(Target target);

    /** As {@link #before(Target)}, and no rule, reported as dropped, if there is no such point. */
    InterceptorBinding beforeIfPresent(Target target);

    /** As {@link #after(Target)}, and no rule, reported as dropped, if there is no such point. */
    InterceptorBinding afterIfPresent(Target target);

    /**
     * Coverage: wherever this interceptor runs at the point, some contribution of the target must run at that
     * point too. A rule orders two interceptors and says nothing about which requests the other runs for; this
     * says that, for an interceptor that reads what another one stored. It is a check of scopes made when the
     * server is built: it orders nothing and activates nothing, and if the target runs for fewer requests the
     * build fails and lists the ones that are not covered.
     */
    InterceptorBinding requiresWherever(Target target, Point point);
}
