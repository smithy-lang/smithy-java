/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import java.io.IOException;
import java.io.UncheckedIOException;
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

    final ExchangeHandler handler;
    final int maxHeaderBytes;
    private final int idleTicks;
    private final int readTicks;
    /** A coarse clock, advanced by the sweeper once per {@link #TICK_MILLIS}. */
    volatile int tick;
    private final ServerConfig config;
    private final List<ServerSocket> listeners = new ArrayList<>();
    private final List<InetSocketAddress> addresses = new ArrayList<>();
    private final Set<Http1Connection> connections = ConcurrentHashMap.newKeySet();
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
            for (var address : config.listeners()) {
                var listener = new ServerSocket();
                listener.setReuseAddress(true);
                listener.bind(address, 1024);
                listeners.add(listener);
                addresses.add((InetSocketAddress) listener.getLocalSocketAddress());
            }
        } catch (IOException e) {
            closeListeners();
            throw new UncheckedIOException("Unable to start server on " + config.listeners(), e);
        }
        Thread.ofPlatform().name("smithy-server-" + id + "-sweeper").daemon(true).start(this::sweep);
        for (int i = 0; i < listeners.size(); i++) {
            var listener = listeners.get(i);
            Thread.ofPlatform()
                    .name("smithy-server-" + id + "-accept-" + i)
                    .daemon(false)
                    .start(() -> accept(listener));
            LOGGER.info("Started listening on {}", addresses.get(i));
        }
    }

    @Override
    public synchronized List<InetSocketAddress> localAddresses() {
        return List.copyOf(addresses);
    }

    private void accept(ServerSocket listener) {
        int maxConnections = config.maxConnections();
        var threads = Thread.ofVirtual().name("smithy-server-" + id + "-connection-", 0);
        while (!draining) {
            Socket socket;
            try {
                socket = listener.accept();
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
                closeQuietly(socket);
                continue;
            }
            try {
                socket.setTcpNoDelay(true);
                var connection = new Http1Connection(this, socket);
                connections.add(connection);
                threads.start(connection);
            } catch (Throwable t) {
                connectionCount.decrementAndGet();
                closeQuietly(socket);
                LOGGER.warn("Could not start a connection", t);
            }
        }
    }

    void connectionClosed(Http1Connection connection) {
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
        draining = true;
        closeListeners();
        long graceNanos = config.shutdownGracePeriod().toNanos();
        Thread.ofPlatform().name("smithy-server-" + id + "-shutdown").start(() -> {
            try {
                // Idle connections have nothing to finish.
                for (var connection : connections) {
                    connection.closeIfIdle();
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
                stopped = true;
                result.complete(null);
            } catch (Throwable t) {
                stopped = true;
                result.completeExceptionally(t);
            }
        });
        return result;
    }

    private void closeListeners() {
        for (var listener : listeners) {
            try {
                listener.close();
            } catch (IOException e) {
                LOGGER.debug("Failed to close listener", e);
            }
        }
    }

    static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // nothing to do
        }
    }
}
