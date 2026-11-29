/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.epoll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.channels.ClosedChannelException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

@EnabledOnOs(OS.LINUX)
class EpollRuntimeTest {

    private static final EpollChannel.SocketOptions OPTIONS = new EpollChannel.SocketOptions(null, null, false);

    @Test
    void acceptsConnectionsAndReportsAddresses() throws Exception {
        try (var runtime = EpollRuntime.create("test-epoll", 2, 1 << 16);
                var server = EpollServerChannel.listen(
                        runtime,
                        new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                        16)) {
            assertThat(server.localAddress().getPort()).isPositive();
            // Several connections queued before the first accept: an edge-triggered listener must drain them.
            var clients = new Socket[5];
            for (int i = 0; i < clients.length; i++) {
                clients[i] = new Socket(InetAddress.getLoopbackAddress(), server.localAddress().getPort());
            }
            for (var client : clients) {
                var channel = server.accept(OPTIONS);
                assertThat(channel.isOpen()).isTrue();
                assertThat(channel.localAddress().getPort()).isEqualTo(server.localAddress().getPort());
                assertThat(channel.remoteAddress()).isNotNull();
                // The address is kept: it is still reported after the channel is closed.
                var remote = channel.remoteAddress();
                channel.close();
                assertThat(channel.remoteAddress()).isEqualTo(remote);
                assertThat(channel.isOpen()).isFalse();
            }
            for (var client : clients) {
                client.close();
            }
        }
    }

    @Test
    void closingTheListenerReleasesAThreadWaitingInAccept() throws Exception {
        try (var runtime = EpollRuntime.create("test-epoll", 1, 1 << 16)) {
            var server = EpollServerChannel.listen(
                    runtime,
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                    16);
            var failure = new AtomicReference<Throwable>();
            var done = new CountDownLatch(1);
            Thread.ofPlatform().start(() -> {
                try {
                    server.accept(OPTIONS);
                } catch (Throwable t) {
                    failure.set(t);
                }
                done.countDown();
            });
            Thread.sleep(200);
            server.close();
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(failure.get()).isInstanceOf(ClosedChannelException.class);
        }
    }

    @Test
    void closingARuntimeIsIdempotentAndSurvivesAnInterruptedCaller() throws Exception {
        var runtime = EpollRuntime.create("test-epoll", 2, 1 << 16);
        Thread.currentThread().interrupt();
        try {
            // The pollers own their native memory until they exit; an interrupted close still waits for them.
            runtime.close();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        runtime.close();
        // The runtime is unusable afterwards, and says so rather than touching freed memory.
        assertThatThrownBy(() -> EpollServerChannel.listen(
                runtime,
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                16)).isInstanceOf(Exception.class);
    }
}
