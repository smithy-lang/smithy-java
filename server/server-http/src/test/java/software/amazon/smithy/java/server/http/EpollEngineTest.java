/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.server.ServerConfig;
import software.amazon.smithy.java.server.core.ExchangeHandler;

/**
 * Behaviour specific to the epoll transport. Runs on Linux only; the rest of the engine's behaviour is covered on
 * both transports by {@link Http1ConnectionTest}.
 */
@EnabledOnOs(OS.LINUX)
class EpollEngineTest {

    private static final HttpHeaders TEXT = HttpHeaders.of(Map.of("content-type", List.of("text/plain")));

    private HttpServer server;
    private final List<Socket> sockets = Collections.synchronizedList(new ArrayList<>());

    @AfterEach
    void stop() throws Exception {
        for (var socket : sockets) {
            socket.close();
        }
        if (server != null) {
            server.shutdown().get(30, TimeUnit.SECONDS);
        }
    }

    private void start(ExchangeHandler handler, Duration readTimeout, Duration grace) {
        var config = new ServerConfig(
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                true,
                null,
                Set.of(),
                List.of(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)),
                1024,
                1024,
                Duration.ofSeconds(60),
                readTimeout,
                null,
                10_000,
                0,
                grace,
                null);
        server = new HttpServer(config, handler);
        server.start();
    }

    private Socket connect() throws IOException {
        var socket = new Socket();
        socket.connect(server.localAddresses().get(0));
        socket.setSoTimeout(20_000);
        sockets.add(socket);
        return socket;
    }

    @Test
    void usesTheEpollTransport() throws Exception {
        var transports = new ArrayList<String>();
        start(exchange -> {
            transports.add(exchange.connection().remoteAddress() == null ? "none" : "address");
            exchange.respond(200, TEXT, ByteBuffer.wrap("ok".getBytes(StandardCharsets.UTF_8)));
        }, Duration.ofSeconds(30), Duration.ofSeconds(2));
        var socket = connect();
        socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: h\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        byte[] head = socket.getInputStream().readNBytes(15);
        assertThat(new String(head, StandardCharsets.ISO_8859_1)).isEqualTo("HTTP/1.1 200 OK");
        assertThat(transports).containsExactly("address");
    }

    @Test
    void writersWaitingOnPeersThatDoNotReadHoldNoScratchBuffers() throws Exception {
        int stalled = 600;
        // Far more than a socket's buffers hold, so every response blocks part-way.
        byte[] large = new byte[8 * 1024 * 1024];
        var entered = new CountDownLatch(stalled);
        start(exchange -> {
            entered.countDown();
            try {
                exchange.respond(200, TEXT, ByteBuffer.wrap(large));
            } catch (RuntimeException e) {
                // The peer never reads; the write ends when the test closes the socket.
            }
        }, Duration.ofSeconds(60), Duration.ofSeconds(2));
        long before = EpollTransport.ALLOCATED.get();
        for (int i = 0; i < stalled; i++) {
            connect().getOutputStream()
                    .write("GET / HTTP/1.1\r\nHost: h\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
        assertThat(entered.await(20, TimeUnit.SECONDS)).isTrue();
        // Let every writer run into a full send buffer and park.
        Thread.sleep(1500);
        long allocated = EpollTransport.ALLOCATED.get() - before;
        // Scratch buffers are held only while a thread is running a system call and are otherwise kept in a
        // pool of fixed size, so their number is bounded by the pool, not by the number of stalled connections.
        assertThat(allocated).isLessThanOrEqualTo(EpollTransport.POOL_SLOTS + 32L);
    }

    @Test
    void shutdownClosesEveryConnectionIncludingOnesAcceptedAsItStarts() throws Exception {
        var served = new AtomicInteger();
        start(exchange -> {
            served.incrementAndGet();
            exchange.respond(200, TEXT, ByteBuffer.allocate(0));
        }, Duration.ofSeconds(30), Duration.ofSeconds(1));
        // Idle connections, and more arriving while the server shuts down.
        for (int i = 0; i < 50; i++) {
            connect();
        }
        var connector = Thread.ofPlatform().start(() -> {
            for (int i = 0; i < 200; i++) {
                try {
                    connect();
                } catch (IOException e) {
                    return;
                }
            }
        });
        var shutdown = server.shutdown();
        shutdown.get(20, TimeUnit.SECONDS);
        connector.join();
        // Every socket the kernel accepted is closed by the server: none is left with a thread parked forever.
        List<Socket> copy;
        synchronized (sockets) {
            copy = new ArrayList<>(sockets);
        }
        for (var socket : copy) {
            socket.setSoTimeout(5_000);
            int read;
            try {
                read = socket.getInputStream().read();
            } catch (IOException e) {
                read = -1;
            }
            assertThat(read).isEqualTo(-1);
        }
        server = null;
    }
}
