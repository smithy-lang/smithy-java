/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.netty.channel.unix.DomainSocketAddress;
import io.netty.channel.unix.FileDescriptor;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

@EnabledOnOs(OS.LINUX)
class EpollChannelTest extends AbstractEpollChannelTest {

    private ServerSocket server;
    private DescriptorPass control;

    @BeforeAll
    static void requireEpoll() {
        String why = "native epoll transport unavailable: " + EpollRuntime.unavailabilityCause();
        if (System.getenv("CI") != null) {
            // CI requires native epoll. Skipping here would hide a broken native setup.
            assertTrue(EpollRuntime.isAvailable(), why);
        }
        assumeTrue(EpollRuntime.isAvailable(), why);
    }

    @Override
    void openBackend() throws IOException {
        server = new ServerSocket(0, 64, InetAddress.getLoopbackAddress());
    }

    @Override
    void closeBackend() throws IOException {
        try {
            server.close();
        } finally {
            if (control != null) {
                control.close();
                control = null;
            }
        }
    }

    @Override
    EpollRuntime runtime() {
        return EpollRuntime.shared();
    }

    @Override
    EpollKernel kernel() {
        return NativeEpollKernel.INSTANCE;
    }

    @Override
    InetSocketAddress remote() {
        return (InetSocketAddress) server.getLocalSocketAddress();
    }

    @Override
    Socket accept() throws IOException {
        return server.accept();
    }

    @Override
    InetSocketAddress refusingRemote() throws IOException {
        int port;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = probe.getLocalPort();
        }
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), port);
    }

    @Override
    Runnable holdOpen(EpollChannel channel) throws IOException {
        // Like a descriptor inherited at fork, the copy refers to the same open file description.
        if (control == null) {
            control = new DescriptorPass();
        }
        int copy = control.duplicate(channel.fd());
        return () -> {
            try {
                new FileDescriptor(copy).close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
    }

    private static final class DescriptorPass {
        private final Path path;
        private final io.netty.channel.unix.Socket listener;
        private final io.netty.channel.unix.Socket sender;
        private final io.netty.channel.unix.Socket receiver;

        DescriptorPass() throws IOException {
            Path file = null;
            io.netty.channel.unix.Socket listen = null;
            io.netty.channel.unix.Socket send = null;
            io.netty.channel.unix.Socket receive = null;
            boolean ready = false;
            try {
                file = Files.createTempFile("epoll-test", ".sock");
                Files.delete(file);
                var address = new DomainSocketAddress(file.toString());
                listen = io.netty.channel.unix.Socket.newSocketDomain();
                send = io.netty.channel.unix.Socket.newSocketDomain();
                listen.bind(address);
                listen.listen(1);
                send.connect(address);
                int accepted = listen.accept(new byte[64]);
                if (accepted < 0) {
                    throw new IOException("could not accept the control connection");
                }
                receive = new io.netty.channel.unix.Socket(accepted);
                ready = true;
            } finally {
                if (!ready) {
                    release(file, listen, send, receive);
                }
            }
            path = file;
            listener = listen;
            sender = send;
            receiver = receive;
        }

        int duplicate(int fd) throws IOException {
            if (sender.sendFd(fd) <= 0) {
                throw new IOException("could not pass descriptor " + fd);
            }
            int copy = receiver.recvFd();
            if (copy <= 0) {
                throw new IOException("could not receive the copy of descriptor " + fd);
            }
            return copy;
        }

        void close() {
            release(path, listener, sender, receiver);
        }

        private static void release(Path path, io.netty.channel.unix.Socket... sockets) {
            for (io.netty.channel.unix.Socket socket : sockets) {
                try {
                    if (socket != null) {
                        socket.close();
                    }
                } catch (IOException ignore) {
                    // Continue cleanup even if one socket fails to close.
                }
            }
            try {
                if (path != null) {
                    Files.deleteIfExists(path);
                }
            } catch (IOException ignore) {
                // Keep a deletion error from hiding an earlier failure.
            }
        }
    }

    @Override
    Stalled stalledRemote() throws IOException {
        // Fill the accept queue of a listener that never accepts, so a further SYN stays unanswered.
        ServerSocket stalled = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        var remote = (InetSocketAddress) stalled.getLocalSocketAddress();
        List<Socket> fillers = new ArrayList<>();
        Stalled result = new Stalled() {
            @Override
            public InetSocketAddress remote() {
                return remote;
            }

            @Override
            public void close() throws IOException {
                for (Socket filler : fillers) {
                    filler.close();
                }
                stalled.close();
            }
        };
        boolean full = false;
        try {
            for (int i = 0; i < 16 && !full; i++) {
                Socket filler = new Socket();
                fillers.add(filler);
                try {
                    filler.connect(remote, 300);
                } catch (SocketTimeoutException e) {
                    full = true;
                }
            }
        } finally {
            if (!full) {
                result.close();
            }
        }
        assumeTrue(full, "could not fill the accept queue on this host");
        return result;
    }
}
