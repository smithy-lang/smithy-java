/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * A scalar setting of the server, as a typed key. Each has one value when the server is resolved, the first of:
 * a lock of the policy; the value the application gave on the builder; a default of the policy; a default of a
 * plugin; the server's own default. Two plugins with different defaults for one setting, with nothing above them
 * to decide, fail the build.
 *
 * @param <T> the type of the value
 */
public final class ServerSetting<T> {

    /** The deadline given to each request. No deadline by default. */
    public static final ServerSetting<Duration> REQUEST_TIMEOUT =
            new ServerSetting<>("requestTimeout", Duration.class, null);
    public static final ServerSetting<Long> MAX_REQUEST_BODY_BYTES =
            new ServerSetting<>("maxRequestBodyBytes", Long.class, 8L * 1024 * 1024);
    public static final ServerSetting<Integer> MAX_HEADER_BYTES =
            new ServerSetting<>("maxHeaderBytes", Integer.class, 16 * 1024);
    public static final ServerSetting<Duration> IDLE_TIMEOUT =
            new ServerSetting<>("idleTimeout", Duration.class, Duration.ofSeconds(60));
    public static final ServerSetting<Duration> HEADER_READ_TIMEOUT =
            new ServerSetting<>("headerReadTimeout", Duration.class, Duration.ofSeconds(30));
    public static final ServerSetting<Integer> MAX_CONNECTIONS =
            new ServerSetting<>("maxConnections", Integer.class, 100_000);
    /** 0, the default, means no limit. */
    public static final ServerSetting<Integer> MAX_CONCURRENT_REQUESTS =
            new ServerSetting<>("maxConcurrentRequests", Integer.class, 0);
    public static final ServerSetting<Duration> SHUTDOWN_GRACE_PERIOD =
            new ServerSetting<>("shutdownGracePeriod", Duration.class, Duration.ofSeconds(10));
    public static final ServerSetting<Boolean> AUTHENTICATION_DISABLED =
            new ServerSetting<>("authenticationDisabled", Boolean.class, false);
    /**
     * The engine, by name. Without a value the engine with the highest priority on the classpath is used. Chosen
     * by the application or the policy, never by a plugin.
     */
    public static final ServerSetting<String> ENGINE = new ServerSetting<>("engine", String.class, null);

    private static final List<ServerSetting<?>> ALL = List.of(
            REQUEST_TIMEOUT,
            MAX_REQUEST_BODY_BYTES,
            MAX_HEADER_BYTES,
            IDLE_TIMEOUT,
            HEADER_READ_TIMEOUT,
            MAX_CONNECTIONS,
            MAX_CONCURRENT_REQUESTS,
            SHUTDOWN_GRACE_PERIOD,
            AUTHENTICATION_DISABLED,
            ENGINE);

    private final String name;
    private final Class<T> type;
    private final T defaultValue;

    private ServerSetting(String name, Class<T> type, T defaultValue) {
        this.name = name;
        this.type = type;
        this.defaultValue = defaultValue;
    }

    /** Every setting, in a fixed order. */
    public static List<ServerSetting<?>> all() {
        return ALL;
    }

    public String name() {
        return name;
    }

    public Class<T> type() {
        return type;
    }

    /** The server's own default; null where the default is "none". */
    public T defaultValue() {
        return defaultValue;
    }

    /** Checks a value's type. */
    public T cast(Object value) {
        return type.cast(Objects.requireNonNull(value, name));
    }

    @Override
    public String toString() {
        return name;
    }
}
