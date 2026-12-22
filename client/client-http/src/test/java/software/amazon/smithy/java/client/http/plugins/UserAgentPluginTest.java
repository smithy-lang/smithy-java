/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.http.plugins;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;

import java.net.URI;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.client.core.CallContext;
import software.amazon.smithy.java.client.core.ClientConfig;
import software.amazon.smithy.java.client.core.ClientContext;
import software.amazon.smithy.java.client.core.FeatureId;
import software.amazon.smithy.java.client.core.interceptors.RequestHook;
import software.amazon.smithy.java.client.http.JavaHttpClientTransport;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.ApiService;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.ShapeBuilder;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.model.shapes.ShapeId;

public class UserAgentPluginTest {

    private static final String KOTLIN_PROPERTY = "aws.userAgentAppId";
    private static final String JAVA_V2_PROPERTY = "sdk.ua.appId";
    private static final String STATIC_PREFIX = "smithy-java/\\S+ ua/2\\.1 os/\\S+ lang/java#\\S+";

    private String savedKotlinProperty;
    private String savedJavaV2Property;

    @BeforeEach
    public void saveProperties() {
        savedKotlinProperty = System.clearProperty(KOTLIN_PROPERTY);
        savedJavaV2Property = System.clearProperty(JAVA_V2_PROPERTY);
    }

    @AfterEach
    public void restoreProperties() {
        restore(KOTLIN_PROPERTY, savedKotlinProperty);
        restore(JAVA_V2_PROPERTY, savedJavaV2Property);
    }

    private static void restore(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }

    @Test
    public void addsDefaultAgent() throws Exception {
        var ua = userAgent(Context.create());

        assertThat(ua, matchesPattern(STATIC_PREFIX));
    }

    @Test
    public void addsApplicationId() throws Exception {
        var context = Context.create();
        context.put(ClientContext.APPLICATION_ID, "hello there");

        var ua = userAgent(context);

        assertThat(ua, matchesPattern(STATIC_PREFIX + " app/hello_there"));
    }

    @Test
    public void ignoresEmptyApplicationId() throws Exception {
        var context = Context.create();
        context.put(ClientContext.APPLICATION_ID, "");

        assertThat(userAgent(context), equalTo(userAgent(Context.create())));
    }

    private enum Features implements FeatureId {
        FOO,
        BAR,
        BAZ {
            @Override
            public String toString() {
                return "baz baz";
            }
        }
    }

    private static Set<FeatureId> features() {
        Set<FeatureId> s = new LinkedHashSet<>();
        s.add(Features.FOO);
        s.add(Features.BAR);
        s.add(Features.BAZ);
        return s;
    }

    @Test
    public void addsFeatureIds() throws Exception {
        var context = Context.create();
        context.put(CallContext.FEATURE_IDS, features());

        var ua = userAgent(context);

        assertThat(ua, matchesPattern(STATIC_PREFIX + " m/FOO,BAR,baz_baz"));
    }

    @Test
    public void addsApplicationIdAndFeatureIds() throws Exception {
        var context = Context.create();
        context.put(ClientContext.APPLICATION_ID, "hello there");
        context.put(CallContext.FEATURE_IDS, features());

        var ua = userAgent(context);

        assertThat(ua, matchesPattern(STATIC_PREFIX + " app/hello_there m/FOO,BAR,baz_baz"));
    }

    @Test
    public void defaultsApplicationIdFromSystemPropertyWhenClientIsConfigured() {
        System.setProperty(KOTLIN_PROPERTY, "from-property");

        var config = httpConfigBuilder();
        new UserAgentPlugin().configureClient(config);

        assertThat(config.context().get(ClientContext.APPLICATION_ID), equalTo("from-property"));
    }

    @Test
    public void explicitApplicationIdWinsOverSystemProperty() {
        System.setProperty(KOTLIN_PROPERTY, "from-property");

        var config = httpConfigBuilder().putConfig(ClientContext.APPLICATION_ID, "explicit");
        new UserAgentPlugin().configureClient(config);

        assertThat(config.context().get(ClientContext.APPLICATION_ID), equalTo("explicit"));
    }

    @Test
    public void fallsBackToJavaSdkPropertyName() {
        System.setProperty(JAVA_V2_PROPERTY, "from-sdk-property");

        var config = httpConfigBuilder();
        new UserAgentPlugin().configureClient(config);

        assertThat(config.context().get(ClientContext.APPLICATION_ID), equalTo("from-sdk-property"));
    }

    @Test
    public void prefersKotlinPropertyNameOverJavaSdkPropertyName() {
        System.setProperty(KOTLIN_PROPERTY, "kotlin");
        System.setProperty(JAVA_V2_PROPERTY, "java");

        assertThat(UserAgentPlugin.resolveDefaultAppId(), equalTo("kotlin"));
    }

    @Test
    public void blankPropertyIsTreatedAsUnsetAndStripsWhitespace() {
        System.setProperty(KOTLIN_PROPERTY, "   ");
        System.setProperty(JAVA_V2_PROPERTY, "  padded  ");

        assertThat(UserAgentPlugin.resolveDefaultAppId(), equalTo("padded"));
    }

    @Test
    public void resolvesApplicationIdPerClientNotPerProcess() {
        System.setProperty(KOTLIN_PROPERTY, "first");

        var first = httpConfigBuilder();
        new UserAgentPlugin().configureClient(first);

        System.setProperty(KOTLIN_PROPERTY, "second");
        var second = httpConfigBuilder();
        new UserAgentPlugin().configureClient(second);

        assertThat(first.context().get(ClientContext.APPLICATION_ID), equalTo("first"));
        assertThat(second.context().get(ClientContext.APPLICATION_ID), equalTo("second"));
    }

    @Test
    public void doesNotConfigureNonHttpClients() {
        System.setProperty(KOTLIN_PROPERTY, "from-property");

        var config = ClientConfig.builder();
        new UserAgentPlugin().configureClient(config);

        assertThat(config.context().get(ClientContext.APPLICATION_ID), nullValue());
    }

    private record Metric(String id) implements FeatureId {
        @Override
        public String getShortName() {
            return id;
        }
    }

    private static Context withMetrics(String... ids) {
        var context = Context.create();
        Set<FeatureId> set = new HashSet<>();
        for (var id : ids) {
            set.add(new Metric(id));
        }
        context.put(CallContext.FEATURE_IDS, set);
        return context;
    }

    private static Set<String> metricsOf(String userAgent) {
        int at = userAgent.indexOf(" m/");
        var names = List.of(userAgent.substring(at + 3).split(","));
        var set = Set.copyOf(names);
        assertThat("duplicate metrics in " + userAgent, set.size(), equalTo(names.size()));
        return set;
    }

    private static HttpRequest plainRequest() throws Exception {
        return HttpRequest.create().setUri(new URI("/")).setMethod("GET").toUnmodifiable();
    }

    private static HttpRequest send(
            UserAgentPlugin.UserAgentInterceptor interceptor,
            Context context,
            HttpRequest req
    ) {
        return interceptor.modifyBeforeTransmit(new RequestHook<>(createOperation(), context, new Foo(), req));
    }

    @Test
    public void rendersEveryMetric() {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor();

        assertThat(metricsOf(interceptor.userAgent(withMetrics("g", "J", "a"))), equalTo(Set.of("J", "a", "g")));
    }

    @Test
    public void keepsAppIdsApartForTheSameMetrics() {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor("client-app");
        var first = withMetrics("g");
        first.put(ClientContext.APPLICATION_ID, "one");
        var second = withMetrics("g");
        second.put(ClientContext.APPLICATION_ID, "two");

        assertThat(interceptor.userAgent(first), endsWith(" app/one m/g"));
        assertThat(interceptor.userAgent(second), endsWith(" app/two m/g"));
    }

    @Test
    public void keepsMetricSetsApartForTheSameAppId() {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor("client-app");
        var g = withMetrics("g");
        g.put(ClientContext.APPLICATION_ID, "client-app");
        var gj = withMetrics("g", "J");
        gj.put(ClientContext.APPLICATION_ID, "client-app");
        var j = withMetrics("J");
        j.put(ClientContext.APPLICATION_ID, "client-app");

        assertThat(interceptor.userAgent(g), endsWith(" app/client-app m/g"));
        var both = interceptor.userAgent(gj);
        assertThat(both, containsString(" app/client-app m/"));
        assertThat(metricsOf(both), equalTo(Set.of("J", "g")));
        assertThat(interceptor.userAgent(j), endsWith(" app/client-app m/J"));
    }

    @Test
    public void rendersCurrentMetricsAfterSetChanges() {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor();
        var context = withMetrics("a");
        var ids = context.get(CallContext.FEATURE_IDS);

        assertThat(interceptor.userAgent(context), endsWith(" m/a"));

        ids.add(new Metric("b"));
        ids.add(new Metric("c"));
        assertThat(metricsOf(interceptor.userAgent(context)), equalTo(Set.of("a", "b", "c")));

        ids.remove(new Metric("b"));
        assertThat(metricsOf(interceptor.userAgent(context)), equalTo(Set.of("a", "c")));
    }

    @Test
    public void rendersDistinctObjectsWithTheSameShortNameOnce() {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor();
        var context = Context.create();
        Set<FeatureId> set = new HashSet<>();
        set.add(new Metric("g"));
        set.add(new FeatureId() {
            @Override
            public String getShortName() {
                return "g";
            }
        });
        context.put(CallContext.FEATURE_IDS, set);

        assertThat(interceptor.userAgent(context), endsWith(" m/g"));

        set.add(new Metric("b"));
        assertThat(metricsOf(interceptor.userAgent(context)), equalTo(Set.of("b", "g")));
    }

    @Test
    public void usesTheClientsAppIdAndHonorsAPerRequestOverride() {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor("client-app");
        var context = withMetrics("g");
        context.put(ClientContext.APPLICATION_ID, "client-app");

        var override = withMetrics("g");
        override.put(ClientContext.APPLICATION_ID, "per call");

        assertThat(interceptor.userAgent(context), endsWith(" app/client-app m/g"));
        assertThat(interceptor.userAgent(override), endsWith(" app/per_call m/g"));
        assertThat(interceptor.userAgent(context), endsWith(" app/client-app m/g"));
    }

    @Test
    public void truncatesTheMetricsListAtTheLastWholeId() {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor();
        var ids = new String[400];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = String.format("%04d", i);
        }

        var ua = interceptor.userAgent(withMetrics(ids));
        var list = ua.substring(ua.indexOf(" m/") + 3);

        assertThat(list.length() <= UserAgentPlugin.UserAgentInterceptor.MAX_METRICS_BYTES, equalTo(true));
        // 205 IDs of 4 bytes plus 204 commas is exactly 1,024 bytes; one more ID would exceed it.
        assertThat(list.length(), equalTo(1024));
        assertThat(list.split(",").length, equalTo(205));
    }

    @Test
    public void omitsTheMetricsSegmentWhenNoIdFits() {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor();

        var ua = interceptor.userAgent(withMetrics("x".repeat(2000)));

        assertThat(ua, not(containsString(" m/")));
    }

    @Test
    public void honorsTheUtf8BudgetWithTwoMetrics() {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor();
        var context = Context.create();
        Set<FeatureId> ids = new LinkedHashSet<>();
        context.put(CallContext.FEATURE_IDS, ids);

        var fitsWithSecond = "é".repeat(511);
        ids.add(new Metric(fitsWithSecond));
        ids.add(new Metric("g"));
        assertThat(interceptor.userAgent(context), endsWith(" m/" + fitsWithSecond + ",g"));

        ids.clear();
        var fillsBudget = "é".repeat(512);
        ids.add(new Metric(fillsBudget));
        ids.add(new Metric("g"));
        assertThat(interceptor.userAgent(context), endsWith(" m/" + fillsBudget));

        ids.clear();
        ids.add(new Metric("é".repeat(513)));
        ids.add(new Metric("g"));
        assertThat(interceptor.userAgent(context), endsWith(" m/g"));
    }

    @Test
    public void sanitizesControlCharactersSoTheHeaderIsAccepted() throws Exception {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor("bad\napp\u007f");
        var context = withMetrics("g");
        context.put(ClientContext.APPLICATION_ID, "bad\napp\u007f");

        var updated = send(interceptor, context, plainRequest());

        assertThat(updated.headers().firstValue("user-agent"), endsWith(" app/bad_app_ m/g"));
    }

    @Test
    public void refreshesItsOwnHeaderOnARetryWithNewMetrics() throws Exception {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor();
        var context = withMetrics("g");

        var firstAttempt = send(interceptor, context, plainRequest());
        assertThat(firstAttempt.headers().firstValue("user-agent"), endsWith(" m/g"));

        // A later attempt records another metric and resends the previous attempt's request.
        CallContext.recordFeature(context, new Metric("J"));
        var retry = send(interceptor, context, firstAttempt);

        assertThat(metricsOf(retry.headers().firstValue("user-agent")), equalTo(Set.of("J", "g")));
        assertThat(retry.headers().allValues("user-agent"), hasSize(1));
    }

    @Test
    public void keepsTheSameRequestOnARetryWithUnchangedMetrics() throws Exception {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor();
        var context = withMetrics("g");

        var firstAttempt = send(interceptor, context, plainRequest());
        var retry = send(interceptor, context, firstAttempt);

        assertThat(retry, sameInstance(firstAttempt));
    }

    @Test
    public void preservesACallerSuppliedUserAgentOnEveryAttempt() throws Exception {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor();
        var context = withMetrics("g");
        var req = HttpRequest.create()
                .setUri(new URI("/"))
                .setMethod("GET")
                .setHeader("user-agent", "custom/1.0")
                .toUnmodifiable();

        var firstAttempt = send(interceptor, context, req);
        CallContext.recordFeature(context, new Metric("J"));
        var retry = send(interceptor, context, firstAttempt);

        assertThat(firstAttempt.headers().firstValue("user-agent"), equalTo("custom/1.0"));
        assertThat(retry.headers().firstValue("user-agent"), equalTo("custom/1.0"));
    }

    @Test
    public void rendersANullShortNameAsUnknownAndKeepsServingLaterCalls() {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor();

        assertThat(interceptor.userAgent(withMetrics((String) null)), endsWith(" m/unknown"));
        assertThat(interceptor.userAgent(withMetrics("g")), endsWith(" m/g"));
        assertThat(interceptor.userAgent(withMetrics((String) null)), endsWith(" m/unknown"));
        assertThat(metricsOf(interceptor.userAgent(withMetrics("g", null))), equalTo(Set.of("g", "unknown")));
    }

    @Test
    public void preservesAValueTheCallerAppendedToTheSdkHeader() throws Exception {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor();
        var context = withMetrics("g");

        var firstAttempt = send(interceptor, context, plainRequest());
        var sdkValue = firstAttempt.headers().firstValue("user-agent");
        var extended = firstAttempt.toModifiable();
        extended.headers().addHeader("user-agent", "custom/1.0");

        CallContext.recordFeature(context, new Metric("J"));
        var retry = send(interceptor, context, extended.toUnmodifiable());

        assertThat(retry.headers().allValues("user-agent"), equalTo(List.of(sdkValue, "custom/1.0")));
    }

    @Test
    public void recordFeatureAddsToTheSetOrDoesNothingWithoutOne() {
        var withSet = withMetrics();
        CallContext.recordFeature(withSet, new Metric("g"));
        assertThat(withSet.get(CallContext.FEATURE_IDS), hasSize(1));

        var callerSet = new LinkedHashSet<FeatureId>();
        var withCallerSet = Context.create();
        withCallerSet.put(CallContext.FEATURE_IDS, callerSet);
        CallContext.recordFeature(withCallerSet, new Metric("g"));
        assertThat(callerSet, hasSize(1));

        var without = Context.create();
        CallContext.recordFeature(without, new Metric("g"));
        assertThat(without.get(CallContext.FEATURE_IDS), nullValue());
    }

    private static ClientConfig.Builder httpConfigBuilder() {
        return ClientConfig.builder().transport(new JavaHttpClientTransport());
    }

    private static String userAgent(Context context) throws Exception {
        var interceptor = new UserAgentPlugin.UserAgentInterceptor();
        var req = HttpRequest.create().setUri(new URI("/")).setMethod("GET").toUnmodifiable();
        var updated = interceptor.modifyBeforeTransmit(new RequestHook<>(createOperation(), context, new Foo(), req));
        var values = updated.headers().allValues("user-agent");
        assertThat(values, hasSize(1));
        return values.get(0);
    }

    private static final class Foo implements SerializableStruct {
        @Override
        public Schema schema() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void serializeMembers(ShapeSerializer serializer) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T getMemberValue(Schema member) {
            return null;
        }
    }

    private static ApiOperation<SerializableStruct, SerializableStruct> createOperation() {
        return new ApiOperation<>() {
            @Override
            public ShapeBuilder<SerializableStruct> inputBuilder() {
                return null;
            }

            @Override
            public ShapeBuilder<SerializableStruct> outputBuilder() {
                return null;
            }

            @Override
            public Schema schema() {
                return null;
            }

            @Override
            public Schema inputSchema() {
                return null;
            }

            @Override
            public Schema outputSchema() {
                return null;
            }

            @Override
            public ApiService service() {
                return null;
            }

            @Override
            public TypeRegistry errorRegistry() {
                return null;
            }

            @Override
            public List<ShapeId> effectiveAuthSchemes() {
                return List.of();
            }

            @Override
            public List<Schema> errorSchemas() {
                return List.of();
            }
        };
    }
}
