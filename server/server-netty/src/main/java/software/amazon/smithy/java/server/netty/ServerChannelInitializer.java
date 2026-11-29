/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.netty;

import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.handler.codec.http.HttpResponseEncoder;
import io.netty.handler.timeout.IdleStateHandler;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.core.ExchangeHandler;

final class ServerChannelInitializer extends ChannelInitializer<Channel> {

    private final NettyServer server;
    private final ServerConfig config;
    private final ExchangeHandler handler;
    private final Executor requestExecutor;

    ServerChannelInitializer(NettyServer server, ServerConfig config, ExchangeHandler handler, Executor executor) {
        this.server = server;
        this.config = config;
        this.handler = handler;
        this.requestExecutor = executor;
    }

    @Override
    protected void initChannel(Channel channel) {
        if (server.connectionCount.incrementAndGet() > config.maxConnections()) {
            server.connectionCount.decrementAndGet();
            channel.close();
            return;
        }
        channel.closeFuture().addListener(f -> server.connectionCount.decrementAndGet());
        server.register(channel);
        int maxHead = config.maxHeaderBytes();
        var decoder = new HttpRequestHandler.RequestDecoder(maxHead, maxHead);
        channel.pipeline()
                .addLast("decoder", decoder)
                .addLast("encoder", new HttpResponseEncoder())
                .addLast("idle", new IdleStateHandler(0, 0, config.idleTimeout().toMillis(), TimeUnit.MILLISECONDS))
                .addLast("requests", new HttpRequestHandler(server, handler, requestExecutor, config, decoder));
    }
}
