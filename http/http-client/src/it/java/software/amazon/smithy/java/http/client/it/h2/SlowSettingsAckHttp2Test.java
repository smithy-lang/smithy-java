/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.it.h2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static software.amazon.smithy.java.http.client.it.TestUtils.plainTextRequest;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.http.client.HttpClient;
import software.amazon.smithy.java.http.client.connection.HttpVersionPolicy;
import software.amazon.smithy.java.http.client.dns.DnsResolver;

/**
 * A server may take its time to acknowledge the client's SETTINGS. The connection must stay usable.
 *
 * <p>Uses a hand-written server so that the test controls when each frame is sent.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class SlowSettingsAckHttp2Test {

    private static final byte[] SETTINGS_EMPTY = {0, 0, 0, 4, 0, 0, 0, 0, 0};
    private static final byte[] SETTINGS_ACK = {0, 0, 0, 4, 1, 0, 0, 0, 0};
    // HEADERS on stream 1, END_STREAM | END_HEADERS, with the one-byte HPACK encoding of ":status: 200".
    private static final byte[] RESPONSE_200 = {0, 0, 1, 1, 5, 0, 0, 0, 1, (byte) 0x88};
    private static final int FRAME_HEADERS = 1;
    private static final int PREFACE_LENGTH = 24;

    @Test
    void aConnectionSurvivesASettingsAckThatArrivesLate() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                ExecutorService serverThread = Executors.newSingleThreadExecutor()) {
            Future<?> server = serverThread.submit(() -> {
                serveOneRequest(listener, 300);
                return null;
            });
            var dns = DnsResolver.staticMapping(Map.of("localhost", List.of(InetAddress.getLoopbackAddress())));
            try (HttpClient client = HttpClient.builder()
                    .httpVersionPolicy(HttpVersionPolicy.H2C_PRIOR_KNOWLEDGE)
                    .maxIdleTime(Duration.ofMinutes(1))
                    .dnsResolver(dns)
                    .build()) {
                var request = plainTextRequest(
                        HttpVersion.HTTP_2,
                        "http://localhost:" + listener.getLocalPort() + "/",
                        "");
                var response = client.send(request);
                assertEquals(200, response.statusCode());
            }
            server.get(10, TimeUnit.SECONDS);
        }
    }

    /**
     * Speak just enough HTTP/2 for one request: send SETTINGS at once, acknowledge the client's SETTINGS
     * only after {@code ackDelayMs}, then answer the first HEADERS frame with an empty 200 response.
     */
    private static void serveOneRequest(ServerSocket listener, long ackDelayMs) throws Exception {
        try (Socket socket = listener.accept()) {
            socket.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            in.readFully(new byte[PREFACE_LENGTH]);
            out.write(SETTINGS_EMPTY);
            out.flush();
            Thread.sleep(ackDelayMs);
            out.write(SETTINGS_ACK);
            out.flush();
            for (;;) {
                int length = (in.readUnsignedByte() << 16) | (in.readUnsignedByte() << 8) | in.readUnsignedByte();
                int type = in.readUnsignedByte();
                in.readFully(new byte[5 + length]); // flags, stream id, payload
                if (type == FRAME_HEADERS) {
                    out.write(RESPONSE_200);
                    out.flush();
                    break;
                }
            }
            // Leave the socket open until the client is done with the response.
            drainUntilClosed(in);
        }
    }

    private static void drainUntilClosed(DataInputStream in) {
        try {
            while (in.read() >= 0) {
                // discard
            }
        } catch (IOException closed) {
            // the client closed the connection
        }
    }
}
