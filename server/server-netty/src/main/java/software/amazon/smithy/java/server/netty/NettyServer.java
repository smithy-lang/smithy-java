/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.netty;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFactory;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.kqueue.KQueue;
import io.netty.channel.kqueue.KQueueIoHandler;
import io.netty.channel.kqueue.KQueueServerSocketChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.concurrent.GlobalEventExecutor;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.core.ExchangeHandler;

/**
 * The request pipeline on Netty: event loops own sockets and HTTP/1.1 framing, and each request runs on a virtual
 * thread.
 *
 * <p>Request bodies are buffered whole before the pipeline sees them, so a streaming input is limited by the
 * server's body limit on this engine.
 *
 * <p>A connection is closed when nothing has been read or written for the idle timeout, which also bounds a
 * response the peer stops reading, and when a request head that has started to arrive is not complete within the
 * head-read timeout.
 */
final class NettyServer implements Server {

    private static final InternalLogger LOG = InternalLogger.getLogger(NettyServer.class);

    private final ServerConfig config;
    private final ServerBootstrap bootstrap;
    private final EventLoopGroup bossGroup;
    private final EventLoopGroup workerGroup;
    private final ExecutorService requestExecutor;
    private final ChannelGroup channels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private final List<InetSocketAddress> addresses = new ArrayList<>();
    final AtomicInteger connectionCount = new AtomicInteger();
    volatile boolean draining;
    private CompletableFuture<Void> shutdown;

    private final ExchangeHandler handler;

    NettyServer(ServerConfig config, ExchangeHandler handler) {
        this.config = config;
        this.requestExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("smithy-netty-request-", 0).factory());
        final ChannelFactory<? extends ServerChannel> channelFactory;
        if (Epoll.isAvailable()) {
            bossGroup = new MultiThreadIoEventLoopGroup(1, EpollIoHandler.newFactory());
            workerGroup = new MultiThreadIoEventLoopGroup(EpollIoHandler.newFactory());
            channelFactory = EpollServerSocketChannel::new;
        } else if (KQueue.isAvailable()) {
            bossGroup = new MultiThreadIoEventLoopGroup(1, KQueueIoHandler.newFactory());
            workerGroup = new MultiThreadIoEventLoopGroup(KQueueIoHandler.newFactory());
            channelFactory = KQueueServerSocketChannel::new;
        } else {
            bossGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
            workerGroup = new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory());
            channelFactory = NioServerSocketChannel::new;
        }
        this.bootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channelFactory(channelFactory)
                .option(ChannelOption.SO_BACKLOG, 1024)
                .option(ChannelOption.SO_REUSEADDR, true)
                .childOption(ChannelOption.TCP_NODELAY, true);
        this.handler = handler;
    }

    void register(Channel channel) {
        channels.add(channel);
    }

    @Override
    public synchronized void start() {
        for (var listener : config.listeners()) {
            var address = listener.address();
            try {
                var channel = bootstrap.clone()
                        .childHandler(new ServerChannelInitializer(this,
                                config,
                                listener.tls() ? config.tls() : null,
                                handler,
                                requestExecutor))
                        .bind(address)
                        .sync()
                        .channel();
                channels.add(channel);
                addresses.add((InetSocketAddress) channel.localAddress());
            } catch (Throwable t) {
                // All or nothing: a listener that did bind must not go on accepting when another could not.
                channels.close().awaitUninterruptibly();
                addresses.clear();
                if (t instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                if (t instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException("Unable to start server on " + address, t);
            }
            LOG.info("Started listening on {}", address);
        }
    }

    @Override
    public synchronized List<InetSocketAddress> localAddresses() {
        return List.copyOf(addresses);
    }

    @Override
    public synchronized CompletableFuture<Void> shutdown() {
        if (shutdown != null) {
            return shutdown;
        }
        draining = true;
        var result = new CompletableFuture<Void>();
        shutdown = result;
        long graceMillis = config.shutdownGracePeriod().toMillis();
        // Stop accepting, let event loops finish what is in flight within the grace period, then close the rest.
        bossGroup.shutdownGracefully(0, graceMillis, TimeUnit.MILLISECONDS).addListener(f1 -> {
            Thread.ofPlatform().name("smithy-netty-shutdown").start(() -> {
                try {
                    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMillis);
                    while (connectionCount.get() > 0 && System.nanoTime() - deadline < 0) {
                        Thread.sleep(5);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                channels.close();
                workerGroup.shutdownGracefully(0, 1000, TimeUnit.MILLISECONDS).addListener(f2 -> {
                    requestExecutor.shutdown();
                    result.complete(null);
                });
            });
        });
        return result;
    }
}
