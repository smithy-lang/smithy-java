/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.LongAdder;

/**
 * A server that does no work: for every {@code requestBytes} bytes it receives on a connection it sends one fixed
 * response. It does not parse anything. It stands in for a server when the question is what the load generator
 * itself can do, so it is given the request length and the response of a real case. Uses only the JDK.
 */
public final class CannedResponder implements Closeable {

    private static final int READ_BUFFER = 64 * 1024;

    private final ServerSocketChannel listener;
    private final Worker[] workers;
    private final Thread acceptor;
    private final LongAdder responses = new LongAdder();
    private volatile int requestBytes = 1;
    private volatile ByteBuffer response = ByteBuffer.allocate(0);
    private volatile boolean closed;

    public CannedResponder(int threads) throws IOException {
        if (threads <= 0) {
            throw new IllegalArgumentException("threads must be positive");
        }
        listener = ServerSocketChannel.open();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 4_096);
        workers = new Worker[threads];
        for (int i = 0; i < threads; i++) {
            workers[i] = new Worker();
            var thread = new Thread(workers[i], "canned-" + i);
            thread.setDaemon(true);
            thread.start();
        }
        acceptor = new Thread(this::accept, "canned-accept");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    public InetSocketAddress address() throws IOException {
        return new InetSocketAddress("127.0.0.1", ((InetSocketAddress) listener.getLocalAddress()).getPort());
    }

    public int threads() {
        return workers.length;
    }

    /** Responses sent so far. */
    public long responses() {
        return responses.sum();
    }

    /**
     * Sets what connections accepted from now on do.
     *
     * @param requestBytes the length of every request that will be sent
     * @param response the complete response to send for each
     */
    public void answer(int requestBytes, byte[] response) {
        if (requestBytes <= 0) {
            throw new IllegalArgumentException("The request length must be positive");
        }
        this.response = ByteBuffer.allocateDirect(response.length).put(response).flip().asReadOnlyBuffer();
        this.requestBytes = requestBytes;
    }

    /**
     * The bytes of a response with this status, these header fields in this order and this body, framed as the
     * fields say: one chunk if they name chunked transfer encoding, otherwise as it is.
     */
    public static byte[] responseBytes(RawResponse response) {
        var out = new ByteArrayOutputStream();
        boolean chunked = false;
        var head = new StringBuilder("HTTP/1.1 ").append(response.status()).append(" Canned\r\n");
        for (Map.Entry<String, String> header : response.headers()) {
            head.append(header.getKey()).append(": ").append(header.getValue()).append("\r\n");
            chunked |= header.getKey().equalsIgnoreCase("transfer-encoding")
                    && header.getValue().toLowerCase(Locale.ROOT).contains("chunked");
        }
        head.append("\r\n");
        byte[] body = response.body();
        out.writeBytes(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (!chunked) {
            out.writeBytes(body);
        } else {
            if (body.length > 0) {
                out.writeBytes((Integer.toHexString(body.length) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.writeBytes(body);
                out.writeBytes("\r\n".getBytes(StandardCharsets.ISO_8859_1));
            }
            out.writeBytes("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
        return out.toByteArray();
    }

    private void accept() {
        int next = 0;
        try {
            while (!closed) {
                SocketChannel channel = listener.accept();
                channel.configureBlocking(false);
                channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
                Worker worker = workers[next++ % workers.length];
                worker.accepted.add(new Connection(channel, requestBytes, response.duplicate()));
                worker.selector.wakeup();
            }
        } catch (IOException e) {
            // Closed.
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        listener.close();
        for (Worker worker : workers) {
            worker.selector.wakeup();
        }
    }

    private static final class Connection {
        final SocketChannel channel;
        final int requestBytes;
        /** The response being written. Nothing remaining means none is in progress. */
        final ByteBuffer out;
        long received;
        /** Requests received whose response has not been started. */
        long owed;
        SelectionKey key;

        Connection(SocketChannel channel, int requestBytes, ByteBuffer response) {
            this.channel = channel;
            this.requestBytes = requestBytes;
            this.out = response;
            this.out.position(this.out.limit());
        }
    }

    private final class Worker implements Runnable {
        final Selector selector;
        final ConcurrentLinkedQueue<Connection> accepted = new ConcurrentLinkedQueue<>();
        final ByteBuffer buffer = ByteBuffer.allocateDirect(READ_BUFFER);

        Worker() throws IOException {
            selector = Selector.open();
        }

        @Override
        public void run() {
            try {
                while (!closed) {
                    selector.select(this::ready);
                    Connection connection;
                    while ((connection = accepted.poll()) != null) {
                        connection.key = connection.channel.register(selector, SelectionKey.OP_READ, connection);
                    }
                }
            } catch (IOException | ClosedSelectorException e) {
                // Closed.
            } finally {
                for (SelectionKey key : selector.keys()) {
                    try {
                        key.channel().close();
                    } catch (IOException e) {}
                }
                try {
                    selector.close();
                } catch (IOException e) {}
            }
        }

        private void ready(SelectionKey key) {
            var connection = (Connection) key.attachment();
            try {
                if (key.isReadable()) {
                    buffer.clear();
                    int n = connection.channel.read(buffer);
                    if (n < 0) {
                        connection.channel.close();
                        return;
                    }
                    connection.received += n;
                    connection.owed += connection.received / connection.requestBytes;
                    connection.received %= connection.requestBytes;
                }
                flush(connection);
            } catch (IOException | RuntimeException e) {
                try {
                    connection.channel.close();
                } catch (IOException ignored) {}
            }
        }

        private void flush(Connection connection) throws IOException {
            ByteBuffer out = connection.out;
            while (true) {
                if (out.hasRemaining()) {
                    connection.channel.write(out);
                    if (out.hasRemaining()) {
                        connection.key.interestOps(SelectionKey.OP_READ | SelectionKey.OP_WRITE);
                        return;
                    }
                    responses.increment();
                }
                if (connection.owed == 0) {
                    connection.key.interestOps(SelectionKey.OP_READ);
                    return;
                }
                connection.owed--;
                out.clear();
            }
        }
    }
}
