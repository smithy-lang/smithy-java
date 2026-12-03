/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

/**
 * What a plugin acquires when the server starts and releases when it stops: a connection pool, a background
 * thread, another library's own lifecycle. A plugin constructs its lifecycle in {@code assemble}, which acquires
 * nothing, and contributes it with {@link Contributions#lifecycle}; an interceptor that needs what the lifecycle
 * acquires holds a field that {@link #start()} sets before the server serves.
 *
 * <p><b>Start is all or nothing.</b> Lifecycles start before the server's listeners are bound, in the order of
 * their {@code startAfter} declarations. If one fails to start, those that had started are stopped in reverse
 * order and the server does not start; if the listeners cannot be bound, they are closed first, and then the
 * lifecycles are stopped.
 *
 * <p><b>Stop comes after the engine has shut down</b>: after it stopped accepting, let the requests in flight
 * finish within the grace period, and closed what was left. By then every request has normally been answered. But
 * the engine waits for connections, not for the last line of request code, and two kinds of request code can
 * still be running when {@link #stop()} is called, or begin afterwards: work a request does after its response
 * (completion hooks, the end of its metrics), and a handler that outlived the grace period. The server does not
 * count requests to rule these out. So:
 *
 * <ul>
 * <li>Everything a plugin contributes must be safe against {@code stop()} at any moment: for a call already
 * inside it when {@code stop()} runs, for a call that begins while it runs, and for a call made after it. Safe
 * means the call completes or fails with an exception, and corrupts nothing.
 * <li>A metrics factory may be asked to open a unit of work during or after {@code stop()}, and a writer it
 * returned earlier is still written to and still closed exactly once by the server.
 * </ul>
 *
 * <p>A lifecycle object is started by one server at a time: contributing the same object to two servers is
 * refused when the second starts.
 */
public interface ServerLifecycle {

    /** Acquires what the plugin owns. If this throws, it has released what it acquired. */
    void start() throws Exception;

    /** Releases it. Called once, and only after {@link #start()} returned. Requests may still be running. */
    void stop() throws Exception;
}
