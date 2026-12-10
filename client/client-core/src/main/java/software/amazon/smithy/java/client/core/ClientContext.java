/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.core;

import java.time.Duration;
import java.util.List;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Context parameters that can be provided on a client config and take effect on each request.
 *
 * <p>Other per/call settings can be found in {@link CallContext}.
 */
public final class ClientContext {
    /**
     * The name of the application, used in things like user-agent headers.
     *
     * <p>This value is used by AWS SDKs, but can be used generically for any client.
     * See <a href="https://docs.aws.amazon.com/sdkref/latest/guide/feature-appid.html">Application ID</a> for more
     * information.
     *
     * <p>This value should be less than 50 characters.
     */
    public static final Context.Key<String> APPLICATION_ID = Context.key("Application ID");

    /**
     * The total amount of time to wait for an API call to complete, including retries, and serialization.
     *
     * <p>This can be overridden per/call too.
     */
    public static final Context.Key<Duration> API_CALL_TIMEOUT = Context.key("API call timeout");

    /**
     * The amount of time to wait for a single, underlying network request to complete before giving up and timing out.
     *
     * <p>This can be overridden per/call too.
     */
    public static final Context.Key<Duration> API_CALL_ATTEMPT_TIMEOUT = Context.key("API call attempt timeout");

    /**
     * The {@link Client} instance making the call.
     *
     * <p>Set automatically on every call's context. Interceptors that need to re-enter the client
     * (for example, a wrapping interceptor that retries with different overrides) can read this key
     * and cast to the appropriate concrete client type.
     */
    public static final Context.Key<Client> CLIENT = Context.key("Client");

    /**
     * Priority ordered list of protocol trait shape IDs, from most to least preferred.
     *
     * <p>Clients that pick a protocol from the protocol traits of a service when no protocol is set, like the
     * dynamic client, use the first protocol in this list that the service supports and that has an available
     * implementation. There is no default list. Plugins that supply one should set it in
     * {@link ClientPlugin.Phase#FIRST}, before the protocol is picked, and only if it isn't already set, so a list
     * configured by the caller takes precedence.
     */
    public static final Context.Key<List<ShapeId>> PROTOCOL_PRIORITY = Context.key("Protocol priority");

    private ClientContext() {}
}
