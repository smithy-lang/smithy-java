/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.util.Locale;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * What the load generator speaks to the server: HTTP/1.1 or HTTP/2, with or without TLS.
 *
 * <p>The workload is the same in every mode: one request in flight per connection. An HTTP/2 connection carries
 * one stream at a time, so the modes differ in what a request costs on the wire and not in how requests are
 * multiplexed.
 */
public enum Wire {
    /** HTTP/1.1 in plaintext. */
    HTTP("http", false, false),
    /** HTTP/1.1 over TLS. */
    HTTPS("https", true, false),
    /** HTTP/2 in plaintext, with prior knowledge. */
    H2C("h2c", false, true),
    /** HTTP/2 over TLS, negotiated with ALPN. */
    H2("h2", true, true);

    private final String mode;
    private final boolean tls;
    private final boolean http2;

    Wire(String mode, boolean tls, boolean http2) {
        this.mode = mode;
        this.tls = tls;
        this.http2 = http2;
    }

    /** The name used on the command line and in results. */
    public String mode() {
        return mode;
    }

    public boolean tls() {
        return tls;
    }

    public boolean http2() {
        return http2;
    }

    public static Wire of(String mode) {
        for (Wire wire : values()) {
            if (wire.mode.equals(mode.toLowerCase(Locale.ROOT))) {
                return wire;
            }
        }
        throw new IllegalArgumentException("Unknown mode '" + mode + "'. Expected: http, https, h2c, h2");
    }

    private String applicationProtocol() {
        return http2 ? "h2" : "http/1.1";
    }

    /**
     * The server is a process this benchmark started on loopback with a certificate made for the run, so the
     * generator accepts whatever certificate it is shown.
     */
    private static final class Trusting {
        static final SSLContext CONTEXT = create();

        private static SSLContext create() {
            try {
                SSLContext context = SSLContext.getInstance("TLS");
                context.init(null, new TrustManager[] {new X509TrustManager() {
                    @Override
                    public void checkClientTrusted(X509Certificate[] chain, String authType) {}

                    @Override
                    public void checkServerTrusted(X509Certificate[] chain, String authType) {}

                    @Override
                    public X509Certificate[] getAcceptedIssuers() {
                        return new X509Certificate[0];
                    }
                }}, null);
                return context;
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Cannot create a TLS context", e);
            }
        }
    }

    /** A client engine for one connection, offering this mode's application protocol and no other. */
    SSLEngine newEngine(InetSocketAddress server) {
        SSLEngine engine = Trusting.CONTEXT.createSSLEngine(server.getHostString(), server.getPort());
        engine.setUseClientMode(true);
        SSLParameters parameters = engine.getSSLParameters();
        parameters.setApplicationProtocols(new String[] {applicationProtocol()});
        engine.setSSLParameters(parameters);
        return engine;
    }

    /** Checks what a finished handshake negotiated. */
    void checkNegotiated(String applicationProtocol) throws IOException {
        if (http2 && !"h2".equals(applicationProtocol)) {
            throw new IOException("The server did not agree to HTTP/2 (ALPN gave '" + applicationProtocol + "')");
        }
    }

    /**
     * Opens a blocking socket in this mode, with the TLS handshake done.
     *
     * @param timeoutMillis for connecting and for each read
     */
    Socket openSocket(InetSocketAddress server, int timeoutMillis) throws IOException {
        Socket socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.connect(server, timeoutMillis);
            socket.setSoTimeout(timeoutMillis);
            if (!tls) {
                return socket;
            }
            SSLSocket secure = (SSLSocket) Trusting.CONTEXT.getSocketFactory()
                    .createSocket(socket, server.getHostString(), server.getPort(), true);
            SSLParameters parameters = secure.getSSLParameters();
            parameters.setApplicationProtocols(new String[] {applicationProtocol()});
            secure.setSSLParameters(parameters);
            secure.startHandshake();
            checkNegotiated(secure.getApplicationProtocol());
            return secure;
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    /** The TLS version and cipher suite a connection to the server negotiates, for the record of a run. */
    public String describeTls(InetSocketAddress server) throws IOException {
        if (!tls) {
            return "none";
        }
        try (Socket socket = openSocket(server, 10_000)) {
            var session = ((SSLSocket) socket).getSession();
            return session.getProtocol() + " " + session.getCipherSuite();
        }
    }
}
