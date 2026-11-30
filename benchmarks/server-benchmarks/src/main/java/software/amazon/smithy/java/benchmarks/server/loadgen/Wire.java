/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.channels.SocketChannel;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.util.Locale;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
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

    /** Whether the generator's TLS runs on BoringSSL. Decided once: the native library is there or it is not. */
    private static final class Provider {
        static final boolean BORING_SSL = !Boolean.getBoolean("smithy.bench.generator.jdkTls") && boringSslLoads();

        private static boolean boringSslLoads() {
            try {
                return BoringSsl.available();
            } catch (LinkageError e) {
                return false;
            }
        }
    }

    /** The TLS implementation the load generator uses, for the record of a run. */
    public static String generatorTlsProvider() {
        return Provider.BORING_SSL ? "BoringSSL (netty-tcnative)" : "JDK";
    }

    /** A client engine for one connection, offering this mode's application protocol and no other. */
    SSLEngine newEngine(InetSocketAddress server) {
        if (Provider.BORING_SSL) {
            return BoringSsl.newEngine(server.getHostString(), server.getPort(), applicationProtocol());
        }
        SSLEngine engine = Trusting.CONTEXT.createSSLEngine(server.getHostString(), server.getPort());
        engine.setUseClientMode(true);
        SSLParameters parameters = engine.getSSLParameters();
        parameters.setApplicationProtocols(new String[] {applicationProtocol()});
        engine.setSSLParameters(parameters);
        return engine;
    }

    /** Frees what an engine from {@link #newEngine} holds outside the heap. */
    static void release(SSLEngine engine) {
        if (Provider.BORING_SSL) {
            BoringSsl.release(engine);
        }
    }

    /** Checks what a finished handshake negotiated. */
    void checkNegotiated(String applicationProtocol) throws IOException {
        if (http2 && !"h2".equals(applicationProtocol)) {
            throw new IOException("The server did not agree to HTTP/2 (ALPN gave '" + applicationProtocol + "')");
        }
    }

    /**
     * Opens a blocking connection in this mode and returns its bytes, with the TLS handshake done. The whole of
     * it has to finish within {@code timeoutMillis}.
     */
    Link openBlocking(InetSocketAddress server, int timeoutMillis) throws IOException {
        SocketChannel channel = SocketChannel.open();
        Link link = null;
        var deadline = ReplayConnection.closeAfter(channel, timeoutMillis);
        try {
            channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
            channel.socket().connect(server, timeoutMillis);
            link = Link.open(channel, this, server);
            if (link.handshake() != 0) {
                throw new IOException("The TLS handshake did not finish");
            }
            return link;
        } catch (IOException | RuntimeException e) {
            if (link != null) {
                link.close();
            } else {
                channel.close();
            }
            if (deadline.isDone() && !deadline.isCancelled()) {
                throw new IOException("The connection was not ready within " + timeoutMillis + " ms", e);
            }
            throw e;
        } finally {
            deadline.cancel(false);
        }
    }

    /**
     * The TLS version and cipher suite a connection from the load generator negotiates with the server, and the
     * implementation the generator uses, for the record of a run.
     */
    public String describeTls(InetSocketAddress server) throws IOException {
        if (!tls) {
            return "none";
        }
        Link link = openBlocking(server, 10_000);
        try {
            return link.describe() + "; load generator TLS: " + generatorTlsProvider();
        } finally {
            link.close();
        }
    }
}
