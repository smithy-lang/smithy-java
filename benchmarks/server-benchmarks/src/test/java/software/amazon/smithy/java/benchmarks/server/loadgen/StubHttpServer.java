/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** A test server with one thread per connection. Requests must use Content-Length framing. */
final class StubHttpServer implements AutoCloseable {

    private final ServerSocket listener;
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    final AtomicLong requests = new AtomicLong();
    final AtomicInteger connections = new AtomicInteger();
    final List<String> requestHeads = new CopyOnWriteArrayList<>();
    final List<String> requestBodies = new CopyOnWriteArrayList<>();
    volatile byte[] response;
    /** When positive, the request with this ordinal (counting from one) and all later ones get {@link #failure}. */
    volatile long failFromRequest;
    volatile byte[] failure = bytes("HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\n\r\n");
    /** When positive, wait this long before answering each request. */
    volatile long answerDelayMillis;
    /** When positive, wait this long after a request's head before reading its body, so a large body backs up. */
    volatile long bodyReadPauseMillis;
    volatile boolean recordRequests;
    /** When positive, the request with this ordinal is answered twice. */
    volatile long answerTwiceRequest;
    /** When positive, the request with this ordinal and all later ones are read and then never answered. */
    volatile long stallFromRequest;
    /** When positive, only the request with this ordinal is read and never answered. */
    volatile long stallRequest;
    /** When true, a failure response is held back until some connection is stalled, so the order is certain. */
    volatile boolean failWaitsForAStall;
    /** When true, connections stop reading at their next request, so a large request blocks in its write. */
    volatile boolean stopReading;
    final AtomicInteger stalled = new AtomicInteger();
    /** Released by {@link #close()}, which is what ends an intentional stall. */
    private final CountDownLatch closing = new CountDownLatch(1);
    private final List<Thread> servingThreads = new CopyOnWriteArrayList<>();

    StubHttpServer(String response) throws IOException {
        this.response = bytes(response);
        this.listener = new ServerSocket(0, 256, InetAddress.getLoopbackAddress());
        Thread.ofPlatform().daemon().start(this::accept);
    }

    InetSocketAddress address() {
        return new InetSocketAddress("127.0.0.1", listener.getLocalPort());
    }

    private void accept() {
        try {
            while (true) {
                Socket socket = listener.accept();
                socket.setTcpNoDelay(true);
                sockets.add(socket);
                connections.incrementAndGet();
                servingThreads.add(Thread.ofPlatform().daemon().start(() -> serve(socket)));
            }
        } catch (IOException e) {}
    }

    private void serve(Socket socket) {
        try (socket) {
            InputStream in = socket.getInputStream();
            var out = socket.getOutputStream();
            while (true) {
                String head = readHead(in);
                if (head == null) {
                    return;
                }
                if (stopReading) {
                    // The head has been read; the body is left in the socket, so the sender's write blocks.
                    stalled.incrementAndGet();
                    closing.await();
                    return;
                }
                int length = contentLength(head);
                if (bodyReadPauseMillis > 0) {
                    Thread.sleep(bodyReadPauseMillis);
                }
                byte[] body = in.readNBytes(length);
                if (recordRequests) {
                    requestHeads.add(head);
                    requestBodies.add(new String(body, StandardCharsets.ISO_8859_1));
                }
                long ordinal = requests.incrementAndGet();
                if ((stallFromRequest > 0 && ordinal >= stallFromRequest) || ordinal == stallRequest) {
                    stalled.incrementAndGet();
                    // Hold the connection open without answering until the test closes the server.
                    while (in.read() >= 0) {}
                    return;
                }
                boolean fail = failFromRequest > 0 && ordinal >= failFromRequest;
                while (fail && failWaitsForAStall && stalled.get() == 0) {
                    Thread.sleep(5);
                }
                if (answerDelayMillis > 0) {
                    Thread.sleep(answerDelayMillis);
                }
                out.write(fail ? failure : response);
                if (ordinal == answerTwiceRequest) {
                    out.write(response);
                }
                out.flush();
            }
        } catch (IOException | InterruptedException e) {}
    }

    private static String readHead(InputStream in) throws IOException {
        var head = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < 4) {
            int b = in.read();
            if (b < 0) {
                return null;
            }
            head.write(b);
            boolean expectCr = matched % 2 == 0;
            matched = (expectCr && b == '\r') || (!expectCr && b == '\n') ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        return head.toString(StandardCharsets.ISO_8859_1);
    }

    private static int contentLength(String head) {
        for (String line : head.split("\r\n")) {
            if (line.regionMatches(true, 0, "content-length:", 0, 15)) {
                return Integer.parseInt(line.substring(15).strip());
            }
        }
        return 0;
    }

    static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    /** Stops accepting, ends every stall, closes every connection and waits for the serving threads. */
    @Override
    public void close() throws IOException {
        closing.countDown();
        listener.close();
        for (Socket socket : sockets) {
            socket.close();
        }
        for (Thread thread : servingThreads) {
            try {
                thread.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Serving threads still running. Zero after {@link #close()} unless one is stuck. */
    long liveServingThreads() {
        return servingThreads.stream().filter(Thread::isAlive).count();
    }
}
