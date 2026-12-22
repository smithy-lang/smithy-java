/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.http.plugins;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import software.amazon.smithy.java.client.core.AutoClientPlugin;
import software.amazon.smithy.java.client.core.CallContext;
import software.amazon.smithy.java.client.core.ClientConfig;
import software.amazon.smithy.java.client.core.ClientContext;
import software.amazon.smithy.java.client.core.ClientTransport;
import software.amazon.smithy.java.client.core.FeatureId;
import software.amazon.smithy.java.client.core.interceptors.ClientInterceptor;
import software.amazon.smithy.java.client.core.interceptors.RequestHook;
import software.amazon.smithy.java.client.http.HttpMessageExchange;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.Version;
import software.amazon.smithy.java.http.api.HeaderName;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.utils.SmithyInternalApi;

/**
 * A plugin used to apply a default User-Agent.
 *
 * <p>This plugin is applied by default by {@link HttpMessageExchange} and {@link ClientTransport}s that call it by
 * default.
 *
 * <p>Clients resolve a default {@link ClientContext#APPLICATION_ID} once per build. They use the first non-blank value
 * from the {@code aws.userAgentAppId} and {@code sdk.ua.appId} system properties, in that order. The
 * {@code AWS_SDK_UA_APP_ID} environment variable is the final source. Builder settings and per-request overrides take
 * precedence. See <a href="https://docs.aws.amazon.com/sdkref/latest/guide/feature-appid.html">Application ID</a>.
 */
@SmithyInternalApi
public final class UserAgentPlugin implements AutoClientPlugin {

    private static final List<String> APP_ID_SYSTEM_PROPERTIES = List.of("aws.userAgentAppId", "sdk.ua.appId");
    private static final String APP_ID_ENV_VAR = "AWS_SDK_UA_APP_ID";

    @Override
    public void configureClient(ClientConfig.Builder config) {
        // We can conditionally add the interceptor here because client transport can't change after construction.
        if (config.isUsingMessageExchange(HttpMessageExchange.INSTANCE)) {
            var appId = resolveDefaultAppId();
            if (appId != null) {
                config.putConfigIfAbsent(ClientContext.APPLICATION_ID, appId);
            }

            // Precompute the prefix with the client's configured app ID.
            config.addInterceptor(new UserAgentInterceptor(config.context().get(ClientContext.APPLICATION_ID)));
        }
    }

    static String resolveDefaultAppId() {
        for (var property : APP_ID_SYSTEM_PROPERTIES) {
            var value = normalizeAppId(System.getProperty(property));
            if (value != null) {
                return value;
            }
        }

        return normalizeAppId(System.getenv(APP_ID_ENV_VAR));
    }

    private static String normalizeAppId(String value) {
        if (value == null) {
            return null;
        }
        var stripped = value.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    /**
     * Builds the stable User-Agent text once at class initialization and adds the configured app ID once per client.
     * Requests without metrics or an app ID override can use the prebuilt value directly.
     *
     * <p>Read overrides and metric IDs just before transmission. For small metric sets, sanitize each name once
     * and concatenate the full value, including any app ID override, without an intermediate builder or array.
     * An upper bound on encoded length skips the UTF-8 byte count when the names are guaranteed to fit. Larger
     * sets deduplicate names and enforce the byte budget as they append whole IDs.
     *
     * <p>When the request has no User-Agent, appending avoids searching for a value to replace. Header insertion
     * still validates the value.
     */
    static final class UserAgentInterceptor implements ClientInterceptor {

        private static final String UA_VERSION = "2.1";
        private static final String DEFAULT_UA;
        private static final String APP_PREFIX;

        // User Agent 2.1: the list after "m/" is at most 1 KiB, truncated at a comma so no partial ID is sent.
        static final int MAX_METRICS_BYTES = 1024;

        // Remember the SDK-generated header so a retry can refresh it while preserving caller-supplied values.
        private static final Context.Key<String> SDK_USER_AGENT = Context.key("SDK-generated User-Agent");

        private static final String UA_DENYLIST_CHARS = "[() ,/:;<=>?@[]{}\\]";
        private static final char REPLACEMENT = '_';
        private static final int ASCII_LIMIT = 128; // For ASCII characters
        private static final boolean[] DENYLIST = new boolean[ASCII_LIMIT];

        static {
            for (char c : UA_DENYLIST_CHARS.toCharArray()) {
                DENYLIST[c] = true;
            }

            // Replace ASCII controls, including tab and DEL, inside User-Agent tokens.
            for (char c = 0; c < 0x20; c++) {
                DENYLIST[c] = true;
            }
            DENYLIST[0x7F] = true;

            DEFAULT_UA = "smithy-java/" + Version.VERSION
                    + " ua/" + UA_VERSION
                    + " os/" + getOsFamily() + "#" + sanitizeValue(System.getProperty("os.version"))
                    + " lang/java#" + sanitizeValue(System.getProperty("java.version"));
            APP_PREFIX = DEFAULT_UA + " app/";
        }

        private final String clientAppId;
        private final String clientPrefix;

        UserAgentInterceptor() {
            this(null);
        }

        UserAgentInterceptor(String clientAppId) {
            this.clientAppId = clientAppId == null || clientAppId.isEmpty() ? null : clientAppId;
            this.clientPrefix = prefix(this.clientAppId);
        }

        @Override
        public <RequestT> RequestT modifyBeforeTransmit(RequestHook<?, ?, RequestT> hook) {
            if (!(hook.request() instanceof HttpRequest req)) {
                return hook.request();
            }

            var context = hook.context();
            var existing = req.headers().firstValue(HeaderName.USER_AGENT);
            if (existing != null) {
                var previous = context.get(SDK_USER_AGENT);
                if (previous == null || !previous.equals(existing)
                        || req.headers().allValues(HeaderName.USER_AGENT).size() != 1) {
                    return hook.request();
                }
            }

            // Identity resolution has recorded its metrics by this hook. SigV4 excludes User-Agent from signing.
            var ua = userAgent(context);
            if (ua.equals(existing)) {
                return hook.request();
            }

            var updated = req.toModifiable();
            if (existing == null) {
                // The earlier lookup found no User-Agent, so appending avoids another header scan.
                updated.headers().addHeader(HeaderName.USER_AGENT, ua);
            } else {
                updated.headers().setHeader(HeaderName.USER_AGENT, ua);
            }

            context.put(SDK_USER_AGENT, ua);
            return hook.asRequestType(updated);
        }

        String userAgent(Context context) {
            var appId = context.get(ClientContext.APPLICATION_ID);
            if (appId != null && appId.isEmpty()) {
                appId = null;
            }

            Set<FeatureId> features = context.get(CallContext.FEATURE_IDS);
            int size = features == null ? 0 : features.size();

            // Keep an override separate so it can be concatenated with the metrics in one step.
            String head = appId == null ? DEFAULT_UA : Objects.equals(appId, clientAppId) ? clientPrefix : null;
            String app = head == null ? sanitizeValue(appId) : null;

            if (size == 0) {
                return head != null ? head : APP_PREFIX + app;
            }
            if (size <= 2) {
                var iterator = features.iterator();
                var first = sanitizeValue(iterator.next().getShortName());
                var second = size == 2 ? sanitizeValue(iterator.next().getShortName()) : null;
                return renderSmall(head, app, first, second);
            }

            return renderMany(head != null ? head : APP_PREFIX + app, features, size);
        }

        private static String renderSmall(String head, String app, String first, String second) {
            if (first.equals(second)) {
                second = null;
            }

            // Each UTF-16 code unit contributes at most three UTF-8 bytes.
            long chars = first.length() + (second == null ? 0L : second.length() + 1L);
            if (chars > MAX_METRICS_BYTES / 3) {
                int firstBytes = metricUtf8Length(first);
                if (firstBytes > MAX_METRICS_BYTES) {
                    first = second != null && metricUtf8Length(second) <= MAX_METRICS_BYTES ? second : null;
                    second = null;
                } else if (second != null && firstBytes + 1 + metricUtf8Length(second) > MAX_METRICS_BYTES) {
                    second = null;
                }
            }

            if (second != null) {
                return head != null
                        ? head + " m/" + first + ',' + second
                        : APP_PREFIX + app + " m/" + first + ',' + second;
            }
            if (first != null) {
                return head != null ? head + " m/" + first : APP_PREFIX + app + " m/" + first;
            }
            return head != null ? head : APP_PREFIX + app;
        }

        private static String renderMany(String prefix, Set<FeatureId> features, int size) {
            // The SEP leaves the order of the list open, so names are appended in the set's iteration order.
            var b = new StringBuilder(prefix.length() + 3 + size * 4).append(prefix);
            String[] seen = new String[size];
            int count = 0;
            int bytes = 0;

            for (FeatureId feature : features) {
                var name = sanitizeValue(feature.getShortName());
                if (contains(seen, count, name)) {
                    continue;
                }

                int added = metricUtf8Length(name) + (count == 0 ? 0 : 1);
                if (bytes + added > MAX_METRICS_BYTES) {
                    // Whole IDs only. Keep going: a shorter later ID may still fit.
                    continue;
                }

                b.append(count == 0 ? " m/" : ",").append(name);
                seen[count++] = name;
                bytes += added;
            }

            return b.toString();
        }

        private static boolean contains(String[] names, int count, String name) {
            for (int i = 0; i < count; i++) {
                if (names[i].equals(name)) {
                    return true;
                }
            }
            return false;
        }

        private static int metricUtf8Length(String s) {
            if (s.length() > MAX_METRICS_BYTES) {
                return MAX_METRICS_BYTES + 1;
            }

            int length = 0;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c < 0x80) {
                    length++;
                } else if (c < 0x800) {
                    length += 2;
                } else if (Character.isHighSurrogate(c) && i + 1 < s.length()) {
                    length += 4;
                    i++;
                } else {
                    length += 3;
                }
            }
            return length;
        }

        private static String prefix(String appId) {
            return appId == null ? DEFAULT_UA : APP_PREFIX + sanitizeValue(appId);
        }

        private static String getOsFamily() {
            String osName = System.getProperty("os.name").toLowerCase(Locale.ENGLISH);
            if (osName.contains("win")) {
                return "windows";
            } else if (osName.contains("mac")) {
                return "macos";
            } else if (osName.contains("nux") || osName.contains("nix") || osName.contains("aix")) {
                return "linux";
            } else if (osName.contains("android")) {
                return "android";
            } else if (osName.contains("ios")) {
                return "ios";
            } else if (osName.contains("watchos")) {
                return "watchos";
            } else if (osName.contains("tvos")) {
                return "tvos";
            } else if (osName.contains("visionos")) {
                return "visionos";
            } else {
                return "other";
            }
        }

        static String sanitizeValue(String input) {
            if (input == null) {
                return "unknown";
            }

            for (var i = 0; i < input.length(); i++) {
                var c = input.charAt(i);
                if (c < ASCII_LIMIT && DENYLIST[c]) {
                    return sanitizeValueSlow(input, i);
                }
            }
            return input;
        }

        private static String sanitizeValueSlow(String input, int start) {
            char[] chars = input.toCharArray();
            for (int i = start; i < chars.length; i++) {
                char c = chars[i];
                if (c < ASCII_LIMIT && DENYLIST[c]) {
                    chars[i] = REPLACEMENT;
                }
            }
            return new String(chars);
        }
    }
}
