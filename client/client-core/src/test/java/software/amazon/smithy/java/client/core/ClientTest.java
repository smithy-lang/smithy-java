/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.core;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.aws.client.restjson.RestJsonClientProtocol;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeResolver;
import software.amazon.smithy.java.client.core.error.TransportException;
import software.amazon.smithy.java.client.core.interceptors.CallHook;
import software.amazon.smithy.java.client.core.interceptors.ClientInterceptor;
import software.amazon.smithy.java.client.core.interceptors.InputHook;
import software.amazon.smithy.java.client.core.plugins.ApplyModelRetryInfoPlugin;
import software.amazon.smithy.java.client.core.plugins.AutoPlugin;
import software.amazon.smithy.java.client.core.plugins.DefaultPlugin;
import software.amazon.smithy.java.client.core.plugins.DiscoverTransportPlugin;
import software.amazon.smithy.java.client.core.plugins.InjectIdempotencyTokenPlugin;
import software.amazon.smithy.java.client.http.mock.MockPlugin;
import software.amazon.smithy.java.client.http.mock.MockQueue;
import software.amazon.smithy.java.client.http.plugins.ApplyHttpRetryInfoPlugin;
import software.amazon.smithy.java.client.http.plugins.HttpChecksumPlugin;
import software.amazon.smithy.java.client.http.plugins.RequestCompressionPlugin;
import software.amazon.smithy.java.client.http.plugins.UserAgentPlugin;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.dynamicclient.DynamicClient;
import software.amazon.smithy.java.dynamicclient.plugins.DetectProtocolPlugin;
import software.amazon.smithy.java.dynamicclient.plugins.SimpleAuthDetectionPlugin;
import software.amazon.smithy.java.dynamicschemas.StructDocument;
import software.amazon.smithy.java.endpoints.EndpointContext;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.retries.StandardRetryStrategy;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.shapes.ShapeId;

public class ClientTest {

    private static final Model MODEL = Model.assembler()
            .addUnparsedModel("test.smithy", """
                    $version: "2"
                    namespace smithy.example

                    @aws.protocols#restJson1
                    service Sprockets {
                        operations: [GetSprocket]
                    }

                    @http(method: "POST", uri: "/s")
                    operation GetSprocket {
                        input := {
                            id: String
                        }
                        output := {
                            id: String
                        }
                    }
                    """)
            .discoverModels()
            .assemble()
            .unwrap();

    private static final ShapeId SERVICE = ShapeId.from("smithy.example#Sprockets");

    // TODO: this requires updates each time we add new auto or default plugins, but it's a useful test.
    private static final List<Class<?>> EXPECTED_PLUGIN_CLASSES = Arrays.asList(
            DefaultPlugin.class,
            DiscoverTransportPlugin.class,
            ApplyModelRetryInfoPlugin.class,
            InjectIdempotencyTokenPlugin.class,
            AutoPlugin.class,
            UserAgentPlugin.class,
            ApplyHttpRetryInfoPlugin.class,
            RequestCompressionPlugin.class,
            HttpChecksumPlugin.class,
            SimpleAuthDetectionPlugin.class,
            FooPlugin.class,
            // DynamicClient adds DetectProtocolPlugin after the plugins added to its builder.
            DetectProtocolPlugin.class);

    @Test
    public void pluginIntegrationTest() {
        List<Class<?>> applied = new ArrayList<>();
        DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(new FooPlugin())
                .endpointResolver(EndpointResolver.staticEndpoint("http://localhost"))
                .pluginPredicate(p -> {
                    applied.add(p.getClass());
                    return true;
                })
                .build();

        assertThat(applied, equalTo(EXPECTED_PLUGIN_CLASSES));
    }

    @Test
    public void closesResourcesCreatedByPlugins() {
        var closed = new AtomicBoolean();
        DynamicClient client = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(config -> config.addOwnedResource(() -> () -> closed.set(true)))
                .endpointResolver(EndpointResolver.staticEndpoint("http://localhost"))
                .build();

        client.close();

        Assertions.assertTrue(closed.get());
    }

    @Test
    public void closesSharedPluginResourcesAfterLastClient() {
        var resource = new ReusableSharedResource();
        DynamicClient first = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(config -> config.addOwnedResource(resource::acquire))
                .endpointResolver(EndpointResolver.staticEndpoint("http://localhost"))
                .build();
        DynamicClient second = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .withConfiguration(first.config())
                .build();

        first.close();
        Assertions.assertEquals(0, resource.closes);

        second.close();
        Assertions.assertEquals(1, resource.closes);
    }

    @Test
    public void resourceBearingConfigurationCanBeReusedAfterLastClientCloses() {
        var resource = new ReusableSharedResource();
        DynamicClient first = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(config -> config.addOwnedResource(resource::acquire))
                .endpointResolver(EndpointResolver.staticEndpoint("http://localhost"))
                .build();
        ClientConfig savedConfig = first.config();

        first.close();
        Assertions.assertEquals(1, resource.generations);
        Assertions.assertEquals(1, resource.closes);

        DynamicClient second = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .withConfiguration(savedConfig)
                .build();
        Assertions.assertEquals(2, resource.generations);

        second.close();
        Assertions.assertEquals(2, resource.closes);
    }

    @Test
    public void doesNotAcquirePluginResourcesWhenConfigurationFails() {
        var pluginApplied = new AtomicBoolean();
        var acquisitions = new AtomicInteger();

        Assertions.assertThrows(
                NullPointerException.class,
                () -> ClientConfig.builder()
                        .addPlugin(config -> {
                            pluginApplied.set(true);
                            config.addOwnedResource(() -> {
                                acquisitions.incrementAndGet();
                                return () -> {};
                            });
                        })
                        .build());

        Assertions.assertTrue(pluginApplied.get());
        Assertions.assertEquals(0, acquisitions.get());
    }

    @Test
    public void closesResourcesCreatedByRequestOverridePlugins() {
        var queue = new MockQueue();
        queue.enqueue(HttpResponse.create().setStatusCode(200).toUnmodifiable());
        var closed = new AtomicBoolean();
        DynamicClient client = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(MockPlugin.builder().addQueue(queue).build())
                .endpointResolver(EndpointResolver.staticEndpoint("http://localhost"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .build();
        var override = RequestOverrideConfig.builder()
                .addPlugin(config -> config.addOwnedResource(() -> () -> closed.set(true)))
                .build();

        client.call("GetSprocket", Document.ofObject(Map.of()), override);

        Assertions.assertTrue(closed.get());
        client.close();
    }

    @Test
    public void closesRequestOverrideResourcesWhenModifyBeforeCallFails() {
        var closed = new AtomicBoolean();
        DynamicClient client = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(config -> config.addInterceptor(new ClientInterceptor() {
                    @Override
                    public ClientConfig modifyBeforeCall(CallHook<?, ?> hook) {
                        throw new IllegalStateException("stop");
                    }
                }))
                .endpointResolver(EndpointResolver.staticEndpoint("http://localhost"))
                .build();
        var override = RequestOverrideConfig.builder()
                .addPlugin(config -> config.addOwnedResource(() -> () -> closed.set(true)))
                .build();
        try {
            Assertions.assertThrows(
                    IllegalStateException.class,
                    () -> client.call("GetSprocket", Document.ofObject(Map.of()), override));
            Assertions.assertTrue(closed.get());
        } finally {
            client.close();
        }
    }

    @Test
    public void closesOwnedResourcesWhenClientInitializationFails() {
        var retryStrategy = StandardRetryStrategy.create();
        DynamicClient first = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .retryStrategy(retryStrategy)
                .endpointResolver(EndpointResolver.staticEndpoint("http://localhost"))
                .build();
        var closed = new AtomicBoolean();
        try {
            Assertions.assertThrows(
                    IllegalStateException.class,
                    () -> DynamicClient.builder()
                            .model(MODEL)
                            .serviceId(SERVICE)
                            .protocol(new RestJsonClientProtocol(SERVICE))
                            .retryStrategy(retryStrategy)
                            .addPlugin(config -> config.addOwnedResource(() -> () -> closed.set(true)))
                            .endpointResolver(EndpointResolver.staticEndpoint("http://localhost"))
                            .build());
            Assertions.assertTrue(closed.get());
        } finally {
            first.close();
        }
    }

    @Test
    public void canFilterPlugins() {
        List<Class<?>> applied = new ArrayList<>();
        DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(new FooPlugin())
                .endpointResolver(EndpointResolver.staticEndpoint("http://localhost"))
                .pluginPredicate(p -> {
                    if (p.getClass() != FooPlugin.class) {
                        applied.add(p.getClass());
                        return true;
                    }
                    return false;
                })
                .build();

        List<Class<?>> expected = new ArrayList<>(EXPECTED_PLUGIN_CLASSES);
        expected.remove(FooPlugin.class);

        assertThat(applied, equalTo(expected));
    }

    @Test
    public void alsoFiltersRequestOverridePlugins() {
        List<Class<?>> applied = new ArrayList<>();
        DynamicClient c = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(new FooPlugin())
                .endpointResolver(EndpointResolver.staticEndpoint("http://localhost"))
                .pluginPredicate(p -> {
                    if (p.getClass() != BazPlugin.class) {
                        applied.add(p.getClass());
                        return true;
                    }
                    return false;
                })
                .build();

        // Add a null placeholder to better demonstrate the overrides.
        applied.add(null);

        // Accepts BamPlugin, but not BazPlugin because of the predicate.
        var override = RequestOverrideConfig.builder()
                .addPlugin(new BazPlugin())
                .addPlugin(new BamPlugin())
                .build();
        var overridden = c.config().withRequestOverride(override);

        // Same interceptors in the same order.
        assertThat(overridden.interceptors(), equalTo(c.config().interceptors()));

        // Predicate should see the extra plugin, reject Baz and allow Bam.
        List<Class<?>> expected = new ArrayList<>(EXPECTED_PLUGIN_CLASSES);
        expected.add(null); // divider between runs
        expected.add(BamPlugin.class);

        assertThat(applied, equalTo(expected));
    }

    private static final class FooPlugin implements ClientPlugin {
        @Override
        public void configureClient(ClientConfig.Builder config) {}
    }

    private static final class BazPlugin implements ClientPlugin {
        @Override
        public void configureClient(ClientConfig.Builder config) {}
    }

    private static final class BamPlugin implements ClientPlugin {
        @Override
        public void configureClient(ClientConfig.Builder config) {}
    }

    @Test
    public void correctlyWrapsTransportExceptions() throws URISyntaxException {
        var expectedException = new IOException("A");
        var queue = new MockQueue();
        queue.enqueueError(expectedException);

        DynamicClient c = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(MockPlugin.builder().addQueue(queue).build())
                .endpointResolver(EndpointResolver.staticEndpoint(new URI("http://localhost")))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .build();

        var exception = Assertions.assertThrows(TransportException.class, () -> c.call("GetSprocket"));
        assertSame(expectedException, exception.getCause());
    }

    @Test
    public void allowsInterceptorRequestOverrides() throws URISyntaxException {
        var queue = new MockQueue();
        queue.enqueue(HttpResponse.create().setStatusCode(200).toUnmodifiable());
        var id = "abc";

        DynamicClient c = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(MockPlugin.builder().addQueue(queue).build())
                .addPlugin(config -> config.addInterceptor(new ClientInterceptor() {
                    @Override
                    public ClientConfig modifyBeforeCall(CallHook<?, ?> hook) {
                        var override = RequestOverrideConfig.builder()
                                .putConfig(ClientContext.APPLICATION_ID, id)
                                .build();
                        return hook.config().withRequestOverride(override);
                    }

                    @Override
                    public void readBeforeExecution(InputHook<?, ?> hook) {
                        assertThat(hook.context().get(ClientContext.APPLICATION_ID), equalTo(id));
                    }
                }))
                .endpointResolver(EndpointResolver.staticEndpoint(new URI("http://localhost")))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .build();

        c.call("GetSprocket");
    }

    @Test
    public void requestOverridesPerCallTakePrecedence() throws URISyntaxException {
        var queue = new MockQueue();
        queue.enqueue(HttpResponse.create().setStatusCode(200).toUnmodifiable());
        var id = "abc";

        DynamicClient c = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(MockPlugin.builder().addQueue(queue).build())
                .addPlugin(config -> config.addInterceptor(new ClientInterceptor() {
                    @Override
                    public ClientConfig modifyBeforeCall(CallHook<?, ?> hook) {
                        //RequestOverrides config should be visible here.
                        assertThat(hook.config().context().get(ClientContext.APPLICATION_ID), equalTo(id));
                        // Note that the overrides given to the call itself will override interceptors.
                        var override = RequestOverrideConfig.builder()
                                .putConfig(ClientContext.APPLICATION_ID, "foo")
                                .build();
                        return hook.config().withRequestOverride(override);
                    }

                    @Override
                    public void readBeforeExecution(InputHook<?, ?> hook) {
                        assertThat(hook.context().get(ClientContext.APPLICATION_ID), equalTo(id));
                        assertThat(hook.context().get(ClientContext.API_CALL_TIMEOUT), equalTo(Duration.ofMinutes(2)));
                    }
                }))
                .endpointResolver(EndpointResolver.staticEndpoint(new URI("http://localhost")))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .build();

        // Provide request-level overrides here.
        c.call("GetSprocket",
                Document.ofObject(new HashMap<>()),
                RequestOverrideConfig.builder()
                        .putConfig(ClientContext.API_CALL_TIMEOUT, Duration.ofMinutes(2))
                        .putConfig(ClientContext.APPLICATION_ID, id) // this will be take precedence
                        .build());
    }

    @Test
    public void setsCustomEndpoint() {
        var queue = new MockQueue();
        queue.enqueue(HttpResponse.create().setStatusCode(200).toUnmodifiable());

        DynamicClient c = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(MockPlugin.builder().addQueue(queue).build())
                .addPlugin(config -> config.addInterceptor(new ClientInterceptor() {
                    @Override
                    public void readBeforeExecution(InputHook<?, ?> hook) {
                        assertThat(hook.context().get(EndpointContext.CUSTOM_ENDPOINT).uri().toString(),
                                equalTo("https://example.com"));
                    }
                }))
                .endpoint("https://example.com")
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .build();

        c.call("GetSprocket");
    }

    @Test
    public void interceptCallSeesContextAndShortCircuits() throws URISyntaxException {
        var queue = new MockQueue();
        queue.enqueue(HttpResponse.create().setStatusCode(200).toUnmodifiable());

        DynamicClient c = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(MockPlugin.builder().addQueue(queue).build())
                .addPlugin(config -> config.addInterceptor(new ClientInterceptor() {
                    @Override
                    public boolean interceptCalls() {
                        return true;
                    }

                    @Override
                    public <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
                            InputHook<I, O> hook,
                            NextCall<I, O> next
                    ) {
                        assertThat(hook.context().get(ClientContext.APPLICATION_ID), equalTo("foo"));
                        assertThat(hook.context().get(ClientContext.CLIENT),
                                equalTo(hook.context().get(ClientContext.CLIENT)));
                        throw new IllegalStateException("Prevent calling the service");
                    }
                }))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .endpointResolver(EndpointResolver.staticEndpoint(new URI("http://localhost")))
                .build();

        Assertions.assertThrows(IllegalStateException.class, () -> {
            c.call("GetSprocket",
                    Document.ofObject(new HashMap<>()),
                    RequestOverrideConfig.builder()
                            .putConfig(ClientContext.APPLICATION_ID, "foo")
                            .build());
        }, "Prevent calling the service");
    }

    @Test
    public void chainsInterceptCalls() throws URISyntaxException {
        var queue = new MockQueue();
        queue.enqueue(HttpResponse.create().setStatusCode(200).toUnmodifiable());
        var order = new ArrayList<String>();

        ClientInterceptor outer = new ClientInterceptor() {
            @Override
            public boolean interceptCalls() {
                return true;
            }

            @Override
            public <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
                    InputHook<I, O> hook,
                    NextCall<I, O> next
            ) {
                order.add("outer-before");
                try {
                    return next.invoke(hook);
                } finally {
                    order.add("outer-after");
                }
            }
        };

        ClientInterceptor inner = new ClientInterceptor() {
            @Override
            public boolean interceptCalls() {
                return true;
            }

            @Override
            public <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
                    InputHook<I, O> hook,
                    NextCall<I, O> next
            ) {
                order.add("inner-before");
                try {
                    throw new IllegalStateException("stop");
                } finally {
                    order.add("inner-after");
                }
            }
        };

        DynamicClient c = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(MockPlugin.builder().addQueue(queue).build())
                .addPlugin(config -> config.addInterceptor(outer))
                .addPlugin(config -> config.addInterceptor(inner))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .endpointResolver(EndpointResolver.staticEndpoint(new URI("http://localhost")))
                .build();

        Assertions.assertThrows(IllegalStateException.class, () -> {
            c.call("GetSprocket", Document.ofObject(new HashMap<>()));
        });

        // outer was added first, so it wraps inner: outer-before -> inner-before -> inner-after -> outer-after
        assertThat(order, equalTo(List.of("outer-before", "inner-before", "inner-after", "outer-after")));
    }

    @Test
    public void modifyBeforeCallCanInstallInterceptor() throws URISyntaxException {
        var queue = new MockQueue();
        queue.enqueue(HttpResponse.create().setStatusCode(200).toUnmodifiable());

        ClientInterceptor installed = new ClientInterceptor() {
            @Override
            public boolean interceptCalls() {
                return true;
            }

            @Override
            public <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
                    InputHook<I, O> hook,
                    NextCall<I, O> next
            ) {
                throw new IllegalStateException("installed-by-modifyBeforeCall");
            }
        };

        DynamicClient c = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(MockPlugin.builder().addQueue(queue).build())
                .addPlugin(config -> config.addInterceptor(new ClientInterceptor() {
                    @Override
                    public ClientConfig modifyBeforeCall(CallHook<?, ?> hook) {
                        return hook.config().toBuilder().addInterceptor(installed).build();
                    }
                }))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .endpointResolver(EndpointResolver.staticEndpoint(new URI("http://localhost")))
                .build();

        Assertions.assertThrows(
                IllegalStateException.class,
                () -> c.call("GetSprocket", Document.ofObject(new HashMap<>())),
                "installed-by-modifyBeforeCall");
    }

    @Test
    public void interceptCallCanSwapInput() throws URISyntaxException {
        var queue = new MockQueue();
        queue.enqueue(HttpResponse.create().setStatusCode(200).toUnmodifiable());
        var seenInputs = new ArrayList<Object>();

        ClientInterceptor swapper = new ClientInterceptor() {
            @Override
            public boolean interceptCalls() {
                return true;
            }

            @SuppressWarnings("unchecked")
            @Override
            public <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
                    InputHook<I, O> hook,
                    NextCall<I, O> next
            ) {
                var inputSchema = hook.operation().inputSchema();
                I rewritten = (I) StructDocument.of(
                        inputSchema,
                        Document.ofObject(Map.of("id", "swapped")),
                        SERVICE);
                return next.invoke(hook.withInput(rewritten));
            }
        };

        DynamicClient c = DynamicClient.builder()
                .model(MODEL)
                .serviceId(SERVICE)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(MockPlugin.builder().addQueue(queue).build())
                .addPlugin(config -> config.addInterceptor(swapper))
                .addPlugin(config -> config.addInterceptor(new ClientInterceptor() {
                    @Override
                    public void readBeforeExecution(InputHook<?, ?> hook) {
                        seenInputs.add(hook.input());
                    }
                }))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .endpointResolver(EndpointResolver.staticEndpoint(new URI("http://localhost")))
                .build();

        c.call("GetSprocket", Document.ofObject(Map.of("id", "original")));

        assertThat(seenInputs.size(), equalTo(1));
        var seen = (StructDocument) seenInputs.get(0);
        assertThat(seen.getMember("id").asString(), equalTo("swapped"));
    }

    private static final class ReusableSharedResource {
        private int leases;
        private int generations;
        private int closes;

        synchronized AutoCloseable acquire() {
            if (leases == 0) {
                generations++;
            }
            leases++;
            return new ResourceLease(this);
        }

        private synchronized void release() {
            if (--leases == 0) {
                closes++;
            }
        }
    }

    private static final class ResourceLease implements AutoCloseable {
        private final ReusableSharedResource resource;
        private boolean closed;

        ResourceLease(ReusableSharedResource resource) {
            this.resource = resource;
        }

        @Override
        public synchronized void close() {
            if (!closed) {
                closed = true;
                resource.release();
            }
        }
    }
}
