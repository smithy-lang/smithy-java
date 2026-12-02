/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.io.InputStream;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpVersion;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.server.ConnectionInfo;

/**
 * One request and its response, as seen by the service. This is the only interface between the request pipeline and
 * whatever delivers requests: an HTTP engine, a Lambda adapter or an in-process test transport.
 *
 * <h2>Threading</h2>
 * An exchange is used by one thread at a time. {@link ExchangeHandler#handle} is called on a thread that may block,
 * and every method here may block.
 *
 * <h2>Ownership</h2>
 * <ul>
 *     <li>The request head ({@link #method}, {@link #path}, {@link #rawQuery}, {@link #headers}) is immutable and
 *     valid until the handler returns. Strings obtained from it may be kept.</li>
 *     <li>A buffer returned by {@link #readBody} belongs to the caller. The transport never reuses or modifies it,
 *     so values deserialized as views of it stay valid after the exchange ends.</li>
 *     <li>A stream returned by {@link #bodyStream} is valid until the handler returns.</li>
 *     <li>Buffers passed to {@code respond} are read before {@code respond} returns and not retained: not the
 *     buffer, not its array and not a view of either. The pipeline may pass a buffer over pooled memory, which
 *     belongs to another request as soon as {@code respond} has returned or thrown. A transport that writes
 *     later must copy what it has not written yet.</li>
 * </ul>
 *
 * <h2>Body</h2>
 * The transport cannot know whether an operation streams before the request is routed, so the pipeline chooses how
 * to read the body after routing: {@link #readBody} for a non-streaming input, {@link #bodyStream} for a streaming
 * one. Only one of the two may be used. A body that is not read is discarded by the transport.
 *
 * <h2>Response</h2>
 * Exactly one {@code respond} method must be called. It commits the response. It returns once the response has been
 * handed to the transport, or throws if the peer has gone away.
 */
public interface ServerExchange {

    String method();

    /** The request path as sent, percent-encoded, without the query string. */
    String path();

    /** The query string as sent, without the leading {@code ?}, or null if there is none. */
    String rawQuery();

    HttpHeaders headers();

    HttpVersion version();

    ConnectionInfo connection();

    /** The declared length of the request body: 0 if there is none, -1 if it is not known in advance. */
    long contentLength();

    /**
     * Reads the whole request body.
     *
     * @param maxBytes largest body to accept
     * @return the body; empty if there is none. The caller owns it.
     * @throws ServerHttpException with status 413 if the body is larger than {@code maxBytes}
     */
    ByteBuffer readBody(long maxBytes);

    /** The request body as a stream, for streaming inputs. */
    InputStream bodyStream();

    /**
     * Commits a complete response.
     *
     * @param status status code
     * @param headers response headers; the transport adds framing headers such as {@code content-length}
     * @param body response body; may be empty
     */
    void respond(int status, HttpHeaders headers, ByteBuffer body);

    /**
     * Commits a response whose body is streamed. Blocks until the body has been written.
     */
    void respond(int status, HttpHeaders headers, DataStream body);

    /** Whether a response has been committed. */
    boolean isCommitted();

    /**
     * Ends the exchange. The transport discards whatever is left of the request body and, if asked, waits until the
     * response has been written or has failed. After this the exchange and everything obtained from it must not be
     * used. The pipeline calls it once, after responding.
     *
     * @param awaitTransmission whether the caller needs the result. A transport that writes asynchronously may
     *        return at once when it is false.
     * @return false if the response is known not to have been written completely
     */
    default boolean terminate(boolean awaitTransmission) {
        return true;
    }

    /**
     * The peer's address as text for logs and metrics, or null if the transport has none: numeric, never a host
     * name, as {@link #addressText} makes it. The pipeline asks for it once per request when the server has a
     * metrics sink, so a transport whose connection serves many requests should make the text once per connection
     * and override this to return it.
     */
    default String remoteAddressText() {
        SocketAddress address = connection().remoteAddress();
        return address == null ? null : addressText(address);
    }

    /**
     * An address as text that does not change: {@code ip:port}, {@code [ip]:port} for IPv6, {@code host:port} for
     * an address that was never resolved, and {@code toString()} for any other kind of address. Never the host
     * name an {@code InetAddress} may have cached since.
     */
    static String addressText(SocketAddress address) {
        if (address instanceof InetSocketAddress inet) {
            var ip = inet.getAddress();
            if (ip == null) {
                return inet.getHostString() + ':' + inet.getPort();
            }
            String host = ip.getHostAddress();
            return ip instanceof Inet6Address ? "[" + host + "]:" + inet.getPort() : host + ':' + inet.getPort();
        }
        return address.toString();
    }

    /** Whether the peer is known to have gone away. */
    default boolean isCancelled() {
        return false;
    }
}
