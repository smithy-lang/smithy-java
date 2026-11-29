/**
 * Non-blocking sockets with persistent epoll registration for code that blocks on virtual threads: a reader or
 * writer parks until its socket is ready and is unparked directly by a poller thread. Linux only; callers check
 * {@link software.amazon.smithy.java.http.epoll.EpollRuntime#isAvailable()} and fall back to JDK sockets.
 */
@SmithyInternalApi
package software.amazon.smithy.java.http.epoll;

import software.amazon.smithy.utils.SmithyInternalApi;
