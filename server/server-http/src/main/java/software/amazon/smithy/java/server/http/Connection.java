/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import software.amazon.smithy.java.logging.InternalLogger;

/**
 * One accepted connection, running on its own virtual thread. It reads the first bytes, decides which protocol
 * the peer speaks, and hands the connection to that protocol's implementation.
 *
 * <ul>
 *     <li>With TLS: HTTP/2 if the peer chose {@code h2} through ALPN, HTTP/1.1 otherwise.</li>
 *     <li>In plaintext: HTTP/2 if the peer starts with the HTTP/2 connection preface ("prior knowledge"),
 *     HTTP/1.1 otherwise.</li>
 * </ul>
 */
final class Connection implements Runnable {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(Connection.class);
    private static final int INITIAL_BUFFER = 8 * 1024;
    static final byte[] H2_PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private final HttpServer server;
    private final TimedIo io;
    private final TlsTransport tls;
    private volatile Http2Connection http2;

    /**
     * @param tls the TLS context, or null for a plaintext connection
     */
    Connection(HttpServer server, Transport transport, SSLContext tls) {
        this.server = server;
        this.tls = tls == null ? null : new TlsTransport(transport, newEngine(tls));
        this.io = new TimedIo(server, tls == null ? transport : this.tls);
    }

    private static SSLEngine newEngine(SSLContext context) {
        SSLEngine engine = context.createSSLEngine();
        engine.setUseClientMode(false);
        SSLParameters parameters = engine.getSSLParameters();
        parameters.setApplicationProtocols(new String[] {"h2", "http/1.1"});
        engine.setSSLParameters(parameters);
        return engine;
    }

    /** The TLS session, or null for plaintext. */
    SSLSession tlsSession() {
        return tls == null ? null : tls.session();
    }

    @Override
    public void run() {
        try {
            boolean h2 = false;
            if (tls != null) {
                h2 = "h2".equals(io.handshake(tls));
            }
            byte[] buffer = new byte[INITIAL_BUFFER];
            // Until its first byte arrives a new connection is idle.
            int n = io.read(buffer, 0, buffer.length, TimedIo.IDLE, io.tick());
            if (n <= 0) {
                return;
            }
            int since = io.tick();
            // Over TLS the protocol was negotiated. In plaintext, HTTP/2 announces itself with its preface, which
            // cannot be the start of an HTTP/1 request the engine would accept, so a matching prefix is enough
            // to wait for the rest of it.
            while (n < H2_PREFACE.length && (h2 || isPrefacePrefix(buffer, n))) {
                int more = io.read(buffer, n, buffer.length - n, TimedIo.READING, since);
                if (more < 0) {
                    return;
                }
                n += more;
            }
            boolean preface = n >= H2_PREFACE.length && isPrefacePrefix(buffer, H2_PREFACE.length);
            if (h2 && !preface) {
                return;
            }
            if (preface) {
                var connection = new Http2Connection(server, io, this, buffer, H2_PREFACE.length, n);
                http2 = connection;
                if (server.draining) {
                    connection.drain();
                }
                connection.run();
            } else {
                new Http1Connection(server, io, this, buffer, n).run();
            }
        } catch (IOException | UncheckedIOException e) {
            LOGGER.debug("Connection closed", e);
        } catch (Throwable t) {
            LOGGER.error("Connection failed", t);
        } finally {
            io.close();
            server.connectionClosed(this);
        }
    }

    private static boolean isPrefacePrefix(byte[] buffer, int length) {
        for (int i = 0; i < length; i++) {
            if (buffer[i] != H2_PREFACE[i]) {
                return false;
            }
        }
        return true;
    }

    void sweep(int tick, int idleTicks, int readTicks) {
        var connection = http2;
        if (connection != null) {
            connection.sweep(tick, idleTicks, readTicks);
        } else {
            io.sweep(tick, idleTicks, readTicks);
        }
    }

    /** Closes the connection if it has nothing in flight, for shutdown. */
    void closeIfIdle() {
        var connection = http2;
        if (connection != null) {
            connection.closeIfIdle();
        } else {
            io.closeIfIdle();
        }
    }

    /** Asks an HTTP/2 peer to open no more streams. HTTP/1 connections learn it from their next response. */
    void drain() {
        var connection = http2;
        if (connection != null) {
            connection.drain();
        }
    }

    void forceClose() {
        io.close();
    }
}
