/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client;

import java.util.Objects;
import software.amazon.smithy.java.io.uri.SmithyUri;

/**
 * Proxy configuration for HTTP connections.
 *
 * <p>Currently supports HTTP proxies (CONNECT tunnel for HTTPS targets).
 * SOCKS proxy types are defined but not yet implemented.
 *
 * @param proxyUri Proxy server URI.
 * @param type Type of proxy.
 * @param credentials Optional credentials for proxy authentication.
 */
public record ProxyConfiguration(SmithyUri proxyUri, ProxyType type, HttpCredentials credentials) {
    /**
     * Create a proxy configuration without authentication.
     *
     * @param proxyUri proxy server URI
     * @param type proxy type
     */
    public ProxyConfiguration(SmithyUri proxyUri, ProxyType type) {
        this(proxyUri, type, null);
    }

    public ProxyConfiguration {
        Objects.requireNonNull(proxyUri, "proxyUri cannot be null");
        Objects.requireNonNull(type, "type cannot be null");
    }

    /**
     * Create a proxy configuration with Basic authentication.
     *
     * @param proxyUri proxy server URI
     * @param type proxy type
     * @param username authentication username
     * @param password authentication password
     * @return proxy configuration with Basic auth credentials
     */
    public static ProxyConfiguration withBasicAuth(
            SmithyUri proxyUri,
            ProxyType type,
            String username,
            String password
    ) {
        return new ProxyConfiguration(proxyUri, type, new HttpCredentials.Basic(username, password, true));
    }

    /**
     * Returns the proxy hostname.
     *
     * @return the hostname from the proxy URI
     */
    public String hostname() {
        return proxyUri.getHost();
    }

    /**
     * Returns the proxy port.
     *
     * <p>If the port is not specified in the URI, returns the default port
     * for the proxy type: 8080 for HTTP/HTTPS, 1080 for SOCKS.
     *
     * @return the proxy port
     */
    public int port() {
        int port = proxyUri.getPort();
        if (port != -1) {
            return port;
        }
        return switch (type) {
            case HTTP -> 8080;
            case SOCKS4, SOCKS5 -> 1080;
        };
    }

    /**
     * Returns a string form of the configuration that never includes secrets.
     *
     * <p>The proxy URI is printed as scheme, host and port only, so any userInfo is left out. The
     * credentials are printed by type only, and their own {@code toString} is never called.
     */
    @Override
    public String toString() {
        String host = hostname();
        if (host != null && host.indexOf(':') >= 0) {
            host = "[" + host + "]";
        }
        String creds;
        if (credentials == null) {
            creds = "null";
        } else {
            String name = credentials.getClass().getSimpleName();
            creds = (name.isEmpty() ? "HttpCredentials" : name) + "[REDACTED]";
        }
        return "ProxyConfiguration[proxyUri=" + proxyUri.getScheme() + "://" + host + ":" + port()
                + ", type=" + type + ", credentials=" + creds + "]";
    }

    /**
     * Proxy protocol type.
     */
    public enum ProxyType {
        /** HTTP proxy (CONNECT tunnel for HTTPS targets) */
        HTTP,

        /** SOCKS4 proxy */
        SOCKS4,

        /** SOCKS5 proxy */
        SOCKS5
    }
}
