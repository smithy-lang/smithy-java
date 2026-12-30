/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import com.sun.management.UnixOperatingSystemMXBean;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import javax.net.ssl.SSLContext;
import software.amazon.smithy.java.http.epoll.EpollChannel;
import software.amazon.smithy.java.http.epoll.EpollRuntime;
import software.amazon.smithy.java.http.epoll.EpollServerChannel;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.core.ExchangeHandler;

/**
 * The built-in engine. One platform thread per listener accepts connections; each connection runs on its own
 * virtual thread, which reads a request, runs the pipeline and writes the response without handing off.
 */
final class HttpServer implements Server {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(HttpServer.class);
    private static final AtomicInteger IDS = new AtomicInteger();
    private static final long TICK_MILLIS = 1000;
    private static final int BACKLOG = 1024;
    private static final int DEFAULT_SHARDS = 2;
    private static final long CLOSE_WAIT_NANOS = 5_000_000_000L;
    static final String TRANSPORT_PROPERTY = "smithy.java.server.http.transport";
    static final String SHARDS_PROPERTY = "smithy.java.server.http.epollShards";

    final ExchangeHandler handler;
    final int maxHeaderBytes;
    /** The TLS context of the listeners that speak TLS, or null if none does. */
    private final SSLContext tls;
    private final int idleTicks;
    final int readTicks;
    /** A coarse clock, advanced by the sweeper once per {@link #TICK_MILLIS}. */
    volatile int tick;
    private final ServerConfig config;
    private final List<Listener> listeners = new ArrayList<>();
    private EpollRuntime epoll;
    private final List<Thread> acceptThreads = new ArrayList<>();
    private volatile Thread sweeper;
    private final Object admission = new Object();
    private final List<InetSocketAddress> addresses = new ArrayList<>();
    private final Set<Connection> connections = ConcurrentHashMap.newKeySet();
    private final AtomicInteger connectionCount = new AtomicInteger();
    private final int id = IDS.incrementAndGet();
    /** Set when shutdown starts: connections finish their current request and close. */
    volatile boolean draining;
    private volatile boolean started;
    private volatile boolean stopped;
    private CompletableFuture<Void> shutdown;

    HttpServer(ServerConfig config, ExchangeHandler handler) {
        this.config = config;
        this.handler = handler;
        this.maxHeaderBytes = config.maxHeaderBytes();
        this.tls = config.tls();
        this.idleTicks = ticks(config.idleTimeout().toMillis());
        this.readTicks = ticks(config.headerReadTimeout().toMillis());
    }

    private static int ticks(long millis) {
        return (int) Math.max(1, Math.min(Integer.MAX_VALUE / 2, (millis + TICK_MILLIS - 1) / TICK_MILLIS));
    }

    /**
     * Enforces the idle and read timeouts. Connections record what they are waiting for and since which tick; a
     * connection that has waited too long has its socket closed, which fails its read. Timeouts are therefore
     * accurate to about one tick, and no request pays for a timer.
     */
    private void sweep() {
        while (!stopped) {
            LockSupport.parkNanos(TICK_MILLIS * 1_000_000L);
            if (stopped) {
                return;
            }
            int now = tick + 1;
            tick = now;
            for (var connection : connections) {
                connection.sweep(now, idleTicks, readTicks);
            }
        }
    }

    @Override
    public synchronized void start() {
        if (started) {
            throw new IllegalStateException("Server already started");
        }
        started = true;
        try {
            boolean useEpoll = useEpoll();
            if (useEpoll) {
                epoll = EpollRuntime.create("smithy-server-" + id + "-epoll", epollShards(), epollMaxFds());
            }
            for (var listen : config.listeners()) {
                Listener listener = useEpoll
                        ? new EpollListener(epoll, listen)
                        : new JdkListener(listen);
                listeners.add(listener);
                addresses.add(listener.localAddress());
            }
            LOGGER.info("Using {} sockets", useEpoll ? "epoll" : "JDK");
        } catch (IOException e) {
            // All or nothing: a listener that did bind is closed again, and is not reported as listening.
            closeListeners();
            addresses.clear();
            closeEpoll();
            throw new UncheckedIOException("Unable to start server on " + config.listeners(), e);
        } catch (RuntimeException | Error e) {
            closeListeners();
            addresses.clear();
            closeEpoll();
            throw e;
        }
        try {
            sweeper = Thread.ofPlatform().name("smithy-server-" + id + "-sweeper").daemon(true).start(this::sweep);
            for (int i = 0; i < listeners.size(); i++) {
                var listener = listeners.get(i);
                acceptThreads.add(Thread.ofPlatform()
                        .name("smithy-server-" + id + "-accept-" + i)
                        .daemon(false)
                        .start(() -> accept(listener)));
                LOGGER.info("Started listening on {}", addresses.get(i));
            }
        } catch (RuntimeException | Error e) {
            // A thread could not be started. Undo everything: nothing may be left listening or running.
            synchronized (admission) {
                draining = true;
            }
            closeListeners();
            addresses.clear();
            joinAll(acceptThreads);
            for (var connection : connections) {
                connection.forceClose();
            }
            stopped = true;
            var sweeperThread = sweeper;
            if (sweeperThread != null) {
                LockSupport.unpark(sweeperThread);
                joinAll(List.of(sweeperThread));
            }
            closeEpoll();
            throw e;
        }
    }

    @Override
    public synchronized List<InetSocketAddress> localAddresses() {
        return List.copyOf(addresses);
    }

    /**
     * The epoll transport is used wherever it is available (Linux). The system property
     * {@code smithy.java.server.http.transport} forces {@code jdk} or {@code epoll}.
     */
    private static boolean useEpoll() {
        String choice = System.getProperty(TRANSPORT_PROPERTY, "auto");
        return switch (choice) {
            case "jdk" -> false;
            case "epoll" -> {
                if (!EpollRuntime.isAvailable()) {
                    throw new IllegalStateException("The epoll transport was requested but is not available",
                            EpollRuntime.unavailabilityCause());
                }
                yield true;
            }
            case "auto" -> EpollRuntime.isAvailable();
            default ->
                throw new IllegalArgumentException(TRANSPORT_PROPERTY + " must be auto, jdk or epoll: " + choice);
        };
    }

    /**
     * Poller threads: 2 unless set by system property, the same as the HTTP client's runtime. Measured on a
     * 32-processor server with 256 connections at up to 1.9 million requests a second, throughput and CPU per
     * request did not depend on the count, and p99 improved each time it was halved from 16 to 2.
     */
    private static int epollShards() {
        Integer configured = Integer.getInteger(SHARDS_PROPERTY);
        if (configured != null) {
            if (configured < 1) {
                throw new IllegalArgumentException(SHARDS_PROPERTY + " must be positive: " + configured);
            }
            return configured;
        }
        return DEFAULT_SHARDS;
    }

    /**
     * The poller maps descriptor numbers to channels, and a descriptor's number depends on everything the process
     * has open, not on this server's connections. So the table covers the process's descriptor limit, up to a
     * million entries.
     */
    private static int epollMaxFds() {
        long limit = 1 << 20;
        if (ManagementFactory.getOperatingSystemMXBean() instanceof UnixOperatingSystemMXBean os) {
            limit = os.getMaxFileDescriptorCount();
        }
        return (int) Math.max(1 << 16, Math.min(1 << 20, limit));
    }

    private void accept(Listener listener) {
        int maxConnections = config.maxConnections();
        var threads = Thread.ofVirtual().name("smithy-server-" + id + "-connection-", 0);
        while (!draining) {
            Transport transport;
            try {
                transport = listener.accept();
            } catch (IOException e) {
                if (draining || listener.isClosed()) {
                    return;
                }
                LOGGER.warn("Accept failed", e);
                // Usually file descriptor exhaustion: back off instead of spinning.
                LockSupport.parkNanos(10_000_000L);
                continue;
            }
            if (connectionCount.incrementAndGet() > maxConnections) {
                connectionCount.decrementAndGet();
                transport.close();
                continue;
            }
            try {
                var connection = new Connection(this, transport, listener.tls ? tls : null);
                // Publication and the shutdown flag are decided together: a connection is either in the set
                // shutdown will close, or it is refused here.
                synchronized (admission) {
                    if (draining) {
                        connectionCount.decrementAndGet();
                        transport.close();
                        return;
                    }
                    connections.add(connection);
                }
                threads.start(connection);
            } catch (Throwable t) {
                connectionCount.decrementAndGet();
                transport.close();
                LOGGER.warn("Could not start a connection", t);
            }
        }
    }

    /** A listening socket that produces transports. */
    private abstract static class Listener {
        final boolean tls;

        Listener(boolean tls) {
            this.tls = tls;
        }

        abstract Transport accept() throws IOException;

        abstract InetSocketAddress localAddress();

        abstract void close();

        abstract boolean isClosed();
    }

    private static final class JdkListener extends Listener {
        private final ServerSocket socket;

        JdkListener(ServerConfig.Listener listen) throws IOException {
            super(listen.tls());
            socket = new ServerSocket();
            boolean ok = false;
            try {
                socket.setReuseAddress(true);
                socket.bind(listen.address(), BACKLOG);
                ok = true;
            } finally {
                if (!ok) {
                    socket.close();
                }
            }
        }

        @Override
        Transport accept() throws IOException {
            Socket accepted = socket.accept();
            try {
                return new JdkTransport(accepted);
            } catch (IOException | RuntimeException e) {
                accepted.close();
                throw e;
            }
        }

        @Override
        InetSocketAddress localAddress() {
            return (InetSocketAddress) socket.getLocalSocketAddress();
        }

        @Override
        void close() {
            try {
                socket.close();
            } catch (IOException e) {
                LOGGER.debug("Failed to close listener", e);
            }
        }

        @Override
        boolean isClosed() {
            return socket.isClosed();
        }
    }

    private static final class EpollListener extends Listener {
        private static final EpollChannel.SocketOptions OPTIONS = new EpollChannel.SocketOptions(null, null, false);
        private final EpollServerChannel channel;
        private volatile boolean closed;

        EpollListener(EpollRuntime runtime, ServerConfig.Listener listen) throws IOException {
            super(listen.tls());
            channel = EpollServerChannel.listen(runtime, listen.address(), BACKLOG);
        }

        @Override
        Transport accept() throws IOException {
            return new EpollTransport(channel.accept(OPTIONS));
        }

        @Override
        InetSocketAddress localAddress() {
            return channel.localAddress();
        }

        @Override
        void close() {
            closed = true;
            channel.close();
        }

        @Override
        boolean isClosed() {
            return closed;
        }
    }

    void connectionClosed(Connection connection) {
        if (connections.remove(connection)) {
            connectionCount.decrementAndGet();
        }
    }

    @Override
    public synchronized CompletableFuture<Void> shutdown() {
        if (shutdown != null) {
            return shutdown;
        }
        var result = new CompletableFuture<Void>();
        shutdown = result;
        // Under the admission lock: after this no accept thread can publish another connection.
        synchronized (admission) {
            draining = true;
        }
        closeListeners();
        long graceNanos = config.shutdownGracePeriod().toNanos();
        Thread.ofPlatform().name("smithy-server-" + id + "-shutdown").start(() -> {
            try {
                // The accept threads are out of accept() once the listeners are closed. Wait for them, so that
                // every connection that will ever exist is in the set before it is examined.
                joinAll(acceptThreads);
                // Idle connections have nothing to finish. HTTP/2 connections with requests in flight are told
                // to open no more.
                for (var connection : connections) {
                    connection.closeIfIdle();
                    connection.drain();
                }
                long deadline = System.nanoTime() + graceNanos;
                while (!connections.isEmpty() && System.nanoTime() - deadline < 0) {
                    LockSupport.parkNanos(5_000_000L);
                    for (var connection : connections) {
                        connection.closeIfIdle();
                    }
                }
                for (var connection : connections) {
                    connection.forceClose();
                }
                // forceClose returns only when the socket is closed, whoever closed it, so every descriptor is
                // gone now. End the sweeper, the only other thread that closes sockets, before the pollers stop.
                stopped = true;
                var sweeperThread = sweeper;
                if (sweeperThread != null) {
                    LockSupport.unpark(sweeperThread);
                    joinAll(List.of(sweeperThread));
                }
                // The connection threads were all just released. Give them a moment to unwind; a handler that
                // is still running holds no socket any more and cannot touch the pollers.
                long closeDeadline = System.nanoTime() + CLOSE_WAIT_NANOS;
                while (!connections.isEmpty() && System.nanoTime() - closeDeadline < 0) {
                    LockSupport.parkNanos(1_000_000L);
                }
                if (!connections.isEmpty()) {
                    LOGGER.warn("{} request(s) were still running at shutdown", connections.size());
                }
                closeEpoll();
                result.complete(null);
            } catch (Throwable t) {
                stopped = true;
                result.completeExceptionally(t);
            }
        });
        return result;
    }

    private static void joinAll(List<Thread> threads) {
        boolean interrupted = false;
        for (Thread thread : threads) {
            while (thread.isAlive()) {
                try {
                    thread.join();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void closeListeners() {
        for (var listener : listeners) {
            listener.close();
        }
    }

    private void closeEpoll() {
        var runtime = epoll;
        if (runtime != null) {
            epoll = null;
            runtime.close();
        }
    }
}
