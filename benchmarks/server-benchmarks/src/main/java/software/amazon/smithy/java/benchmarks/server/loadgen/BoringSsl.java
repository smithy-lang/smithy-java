/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.ResourceLeakDetector;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;

/**
 * TLS engines backed by BoringSSL (netty-tcnative), for the load generator's side of a connection.
 *
 * <p>The JDK's AES-GCM allocates a few kilobytes for every record. At the rates the open loop offers that is
 * gigabytes a second in the generator, whose collections then stop its threads inside a window and invalidate
 * the result. BoringSSL does its work off the heap. This is only the generator's choice of TLS implementation:
 * the server under test uses whatever it is configured with.
 *
 * <p>Only this class refers to Netty, so that the generator works without the native library.
 */
final class BoringSsl {

    private static final ConcurrentHashMap<String, SslContext> CONTEXTS = new ConcurrentHashMap<>();

    private BoringSsl() {}

    static boolean available() {
        try {
            return OpenSsl.isAvailable();
        } catch (LinkageError e) {
            return false;
        }
    }

    /** A client engine that accepts any certificate and offers one application protocol. */
    static SSLEngine newEngine(String host, int port, String applicationProtocol) {
        SslContext context = CONTEXTS.computeIfAbsent(applicationProtocol, protocol -> {
            // The engines are released by hand; sampling their buffers for leaks would cost the generator.
            ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.DISABLED);
            try {
                return SslContextBuilder.forClient()
                        .sslProvider(SslProvider.OPENSSL)
                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                        // The protocol list has to be on the context: this provider ignores one set on an engine.
                        .applicationProtocolConfig(new ApplicationProtocolConfig(
                                ApplicationProtocolConfig.Protocol.ALPN,
                                ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                                ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                                protocol))
                        .build();
            } catch (SSLException e) {
                throw new IllegalStateException("Cannot create a BoringSSL context", e);
            }
        });
        SSLEngine engine = context.newEngine(ByteBufAllocator.DEFAULT, host, port);
        engine.setUseClientMode(true);
        return engine;
    }

    /** Frees an engine's native memory. A no-op for an engine that is not one of these. */
    static void release(SSLEngine engine) {
        ReferenceCountUtil.release(engine);
    }
}
