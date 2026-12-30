/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

@EnabledOnOs(OS.LINUX)
class EpollChannelTest extends AbstractEpollChannelTest {

    private ServerSocket server;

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
        server.close();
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
