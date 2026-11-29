/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.net.SocketAddress;
import javax.net.ssl.SSLSession;

/**
 * What is known about the connection a request arrived on.
 */
public interface ConnectionInfo {

    /** A connection with no addresses, used by transports that have none (in-process, Lambda). */
    ConnectionInfo UNKNOWN = new ConnectionInfo() {
        @Override
        public SocketAddress remoteAddress() {
            return null;
        }

        @Override
        public SocketAddress localAddress() {
            return null;
        }
    };

    /** @return the peer's address, or null if the transport has none. */
    SocketAddress remoteAddress();

    /** @return the address the request was accepted on, or null if the transport has none. */
    SocketAddress localAddress();

    /** @return the TLS session, or null for plaintext. */
    default SSLSession tlsSession() {
        return null;
    }
}
