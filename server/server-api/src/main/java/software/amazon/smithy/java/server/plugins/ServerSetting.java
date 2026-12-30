/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.time.Duration;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * A scalar setting of the server, as a typed key. Each has one value when the server is resolved, the first of:
 * a lock of the policy; the value the application gave on the builder; a default of the policy; a default of a
 * plugin; the server's own default. Two plugins with different defaults for one setting, with nothing above them
 * to decide, fail the build.
 *
 * @param <T> the type of the value
 */
public final class ServerSetting<T> {

    private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

    /** The deadline given to each request. Null, the default, is no deadline. */
    public static final ServerSetting<Duration> REQUEST_TIMEOUT =
            new ServerSetting<>("requestTimeout", Duration.class, null, true, null);
    public static final ServerSetting<Long> MAX_REQUEST_BODY_BYTES =
            new ServerSetting<>("maxRequestBodyBytes", Long.class, 8L * 1024 * 1024, false, positive());
    public static final ServerSetting<Integer> MAX_HEADER_BYTES =
            new ServerSetting<>("maxHeaderBytes", Integer.class, 16 * 1024, false, positive());
    public static final ServerSetting<Duration> IDLE_TIMEOUT =
            new ServerSetting<>("idleTimeout", Duration.class, Duration.ofSeconds(60), false, null);
    public static final ServerSetting<Duration> HEADER_READ_TIMEOUT =
            new ServerSetting<>("headerReadTimeout", Duration.class, Duration.ofSeconds(30), false, null);
    public static final ServerSetting<Integer> MAX_CONNECTIONS =
            new ServerSetting<>("maxConnections", Integer.class, 100_000, false, positive());
    /** 0, the default, means no limit. */
    public static final ServerSetting<Integer> MAX_CONCURRENT_REQUESTS = new ServerSetting<>("maxConcurrentRequests",
            Integer.class,
            0,
            false,
            value -> value.longValue() < 0 ? "must not be negative" : null);
    public static final ServerSetting<Duration> SHUTDOWN_GRACE_PERIOD =
            new ServerSetting<>("shutdownGracePeriod", Duration.class, Duration.ofSeconds(10), false, null);
    /**
     * How long the server serves on once it is told to shut down, with its health checks failing, before it stops
     * accepting. Zero, the default, is not at all.
     */
    public static final ServerSetting<Duration> SHUTDOWN_DELAY = new ServerSetting<>("shutdownDelay",
            Duration.class,
            Duration.ZERO,
            false,
            value -> value.isNegative() ? "must not be negative" : null);
    /**
     * The header a request's id is taken from and every response to a request has. Null, the default, is none. What is
     * refused before it is a request, such as a head that cannot be parsed, has no id.
     */
    public static final ServerSetting<String> REQUEST_ID_HEADER = new ServerSetting<>("requestIdHeader",
            String.class,
            null,
            true,
            value -> HEADER_NAME.matcher(value).matches() ? null : "must be the name of a header");
    /**
     * How long a request's metrics wait for a child that the application has not closed, once the request has
     * ended. Zero is not to wait.
     */
    public static final ServerSetting<Duration> METRICS_CHILD_GRACE = new ServerSetting<>("metricsChildGrace",
            Duration.class,
            Duration.ofSeconds(5),
            false,
            value -> value.isNegative() ? "must not be negative" : null);
    public static final ServerSetting<Boolean> AUTHENTICATION_DISABLED =
            new ServerSetting<>("authenticationDisabled", Boolean.class, false, false, null);
    /**
     * The engine, by name. Without a value the engine with the highest priority on the classpath is used. Chosen
     * by the application or the policy, never by a plugin.
     */
    public static final ServerSetting<String> ENGINE = new ServerSetting<>("engine", String.class, null, false, null);

    private static <N extends Number> Function<N, String> positive() {
        return value -> value.longValue() <= 0 ? "must be positive" : null;
    }

    private static final List<ServerSetting<?>> ALL = List.of(
            REQUEST_TIMEOUT,
            MAX_REQUEST_BODY_BYTES,
            MAX_HEADER_BYTES,
            IDLE_TIMEOUT,
            HEADER_READ_TIMEOUT,
            MAX_CONNECTIONS,
            MAX_CONCURRENT_REQUESTS,
            SHUTDOWN_GRACE_PERIOD,
            SHUTDOWN_DELAY,
            REQUEST_ID_HEADER,
            METRICS_CHILD_GRACE,
            AUTHENTICATION_DISABLED,
            ENGINE);

    private final String name;
    private final Class<T> type;
    private final T defaultValue;
    private final boolean nullable;
    /** Says what is wrong with a value, or null if nothing is. */
    private final Function<T, String> check;

    private ServerSetting(String name, Class<T> type, T defaultValue, boolean nullable, Function<T, String> check) {
        this.name = name;
        this.type = type;
        this.defaultValue = defaultValue;
        this.nullable = nullable;
        this.check = check;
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

    /**
     * Checks a value for this setting, whoever gives it: its type, and what the setting accepts. Null is a value
     * only where it means something, as "no deadline" does for {@link #REQUEST_TIMEOUT}.
     *
     * @throws IllegalArgumentException if the setting does not accept the value
     */
    public T cast(Object value) {
        if (value == null) {
            if (!nullable) {
                throw new IllegalArgumentException("Setting " + name + " has no value null");
            }
            return null;
        }
        T typed = type.cast(value);
        String wrong = check == null ? null : check.apply(typed);
        if (wrong != null) {
            throw new IllegalArgumentException("Setting " + name + " " + wrong + ": " + value);
        }
        return typed;
    }

    @Override
    public String toString() {
        return name;
    }
}
