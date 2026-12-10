/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.dynamicclient;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.aws.client.restjson.RestJsonClientProtocol;
import software.amazon.smithy.java.client.core.RequestOverrideConfig;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeResolver;
import software.amazon.smithy.java.client.core.interceptors.ClientInterceptor;
import software.amazon.smithy.java.client.core.interceptors.InputHook;
import software.amazon.smithy.java.client.http.mock.MockPlugin;
import software.amazon.smithy.java.client.http.mock.MockQueue;
import software.amazon.smithy.java.client.waiters.WaitOptions;
import software.amazon.smithy.java.client.waiters.Waiter;
import software.amazon.smithy.java.client.waiters.WaiterFailureException;
import software.amazon.smithy.java.client.waiters.WaiterResult;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.dynamicschemas.StructDocument;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.retries.api.RetryStrategy;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.shapes.ShapeId;

public class DynamicWaiterAndPaginatorTest {

    private static final ShapeId SERVICE = ShapeId.from("smithy.example#Sprockets");

    private static final Model MODEL = Model.assembler()
            .addUnparsedModel("test.smithy", """
                    $version: "2"
                    namespace smithy.example

                    use aws.protocols#restJson1
                    use smithy.waiters#waitable

                    @restJson1
                    @paginated(inputToken: "nextToken", outputToken: "nextToken", pageSize: "maxResults")
                    service Sprockets {
                        operations: [GetSprocket, GetGear, ListSprockets, ListGears]
                    }

                    @readonly
                    @http(method: "POST", uri: "/sprocket")
                    @waitable(
                        SprocketExists: {
                            acceptors: [
                                {
                                    state: "success"
                                    matcher: {
                                        output: { path: "status", expected: "READY", comparator: "stringEquals" }
                                    }
                                }
                                {
                                    state: "retry"
                                    matcher: { errorType: "NotFound" }
                                }
                            ]
                        }
                        SprocketDeleted: {
                            acceptors: [
                                {
                                    state: "success"
                                    matcher: { errorType: "NotFound" }
                                }
                            ]
                        }
                    )
                    operation GetSprocket {
                        input := {
                            id: String
                        }
                        output := {
                            status: String
                        }
                        errors: [NotFound]
                    }

                    @readonly
                    @http(method: "POST", uri: "/gear")
                    @waitable(
                        GearReady: {
                            acceptors: [
                                {
                                    state: "success"
                                    matcher: { success: true }
                                }
                            ]
                        }
                    )
                    operation GetGear {
                        input := {
                            id: String
                        }
                        output := {
                            status: String
                        }
                    }

                    // Token and page size settings come only from the service.
                    @readonly
                    @http(method: "POST", uri: "/sprockets")
                    @paginated(items: "sprockets")
                    operation ListSprockets {
                        input := {
                            nextToken: String
                            maxResults: Integer
                            filter: String
                        }
                        output := {
                            nextToken: String
                            sprockets: Names
                        }
                    }

                    // Overrides the service tokens with nested output paths, and inherits the page size.
                    @readonly
                    @http(method: "POST", uri: "/gears")
                    @paginated(inputToken: "marker", outputToken: "page.next", items: "page.items")
                    operation ListGears {
                        input := {
                            marker: String
                            maxResults: Integer
                        }
                        output := {
                            page: GearPage
                        }
                    }

                    structure GearPage {
                        next: String
                        items: Names
                    }

                    list Names {
                        member: String
                    }

                    @error("client")
                    @httpError(404)
                    structure NotFound {}
                    """)
            .discoverModels()
            .assemble()
            .unwrap();

    private static DynamicClient client(MockPlugin plugin) {
        return DynamicClient.builder()
                .serviceId(SERVICE)
                .model(MODEL)
                .protocol(new RestJsonClientProtocol(SERVICE))
                .addPlugin(plugin)
                // Keep each poll and page to exactly one request.
                .retryStrategy(RetryStrategy.noRetries())
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .build();
    }

    private static MockPlugin plugin(MockQueue queue) {
        return MockPlugin.builder().addQueue(queue).build();
    }

    private static HttpResponse response(int status, String body) {
        return HttpResponse.create()
                .setStatusCode(status)
                .setBody(DataStream.ofString(body))
                .toUnmodifiable();
    }

    private static final WaitOptions NO_DELAY = WaitOptions.builder()
            .maxWaitTime(Duration.ofSeconds(5))
            .backoffStrategy((attempt, remaining) -> 0)
            .build();

    @Test
    public void listsWaiterNames() {
        var client = client(plugin(new MockQueue()));

        assertThat(client.waiterNames(), contains("GearReady", "SprocketDeleted", "SprocketExists"));
        assertThrows(UnsupportedOperationException.class, () -> client.waiterNames().add("Other"));
    }

    @Test
    public void findsAndCachesWaitersByName() {
        var client = client(plugin(new MockQueue()));

        var waiter = client.waiter("SprocketExists");

        assertThat(waiter.name(), equalTo("SprocketExists"));
        assertThat(client.waiter("SprocketExists"), sameInstance(waiter));
        assertThat(client.waiter("GearReady").name(), equalTo("GearReady"));
    }

    @Test
    public void unknownWaiterListsAvailableWaiters() {
        var client = client(plugin(new MockQueue()));

        var e = assertThrows(IllegalArgumentException.class, () -> client.waiter("Missing"));

        assertThat(e.getMessage(), containsString("Missing"));
        assertThat(e.getMessage(), containsString("[GearReady, SprocketDeleted, SprocketExists]"));
    }

    @Test
    public void waitsWithMapInput() {
        var queue = new MockQueue().enqueue(response(200, "{\"status\":\"READY\"}"));
        var plugin = plugin(queue);
        var client = client(plugin);

        var result = client.waiter("SprocketExists").waitFor(Map.of("id", "s1"), Duration.ofSeconds(5));

        assertThat(result.attempts(), is(1));
        assertThat(result.expectOutput().getMember("status").asString(), equalTo("READY"));
        assertThat(inputMember(plugin, 0, "id"), equalTo("s1"));
    }

    @Test
    public void waitsWithDocumentInput() {
        var queue = new MockQueue().enqueue(response(200, "{\"status\":\"READY\"}"));
        var plugin = plugin(queue);
        var client = client(plugin);

        var result = client.waiter("SprocketExists")
                .waitFor(Document.ofObject(Map.of("id", "s2")), Duration.ofSeconds(5));

        assertThat(result.output().getMember("status").asString(), equalTo("READY"));
        assertThat(inputMember(plugin, 0, "id"), equalTo("s2"));
    }

    @Test
    public void waitsWithOptionsAcrossPolls() {
        var queue = new MockQueue()
                .enqueue(response(404, "{\"__type\":\"NotFound\"}"))
                .enqueue(response(200, "{\"status\":\"CREATING\"}"))
                .enqueue(response(200, "{\"status\":\"READY\"}"));
        var plugin = plugin(queue);
        var client = client(plugin);

        var result = client.waiter("SprocketExists").waitFor(Document.ofObject(Map.of("id", "s3")), NO_DELAY);

        assertThat(result.attempts(), is(3));
        assertThat(result.expectOutput().getMember("status").asString(), equalTo("READY"));
        assertThat(queue.remaining(), is(0));
        for (int i = 0; i < 3; i++) {
            assertThat(inputMember(plugin, i, "id"), equalTo("s3"));
        }
    }

    @Test
    public void successOnMatchedErrorHasNoOutput() {
        var queue = new MockQueue().enqueue(response(404, "{\"__type\":\"NotFound\"}"));
        var client = client(plugin(queue));

        var result = client.waiter("SprocketDeleted").waitFor(Map.of("id", "s4"), Duration.ofSeconds(5));

        assertThat(result.output(), nullValue());
        var e = assertThrows(IllegalStateException.class, result::expectOutput);
        assertThat(e.getMessage(), equalTo("Waiter SprocketDeleted ended on matched error NotFound and has no output"));
    }

    @Test
    public void unmatchedErrorsFailTheWaiter() {
        var queue = new MockQueue().enqueue(response(404, "{\"__type\":\"NotFound\"}"));
        var client = client(plugin(queue));

        assertThrows(WaiterFailureException.class,
                () -> client.waiter("GearReady").waitFor(Map.of("id", "g1"), Duration.ofSeconds(5)));
    }

    @Test
    public void isUsableAsWaiter() {
        var queue = new MockQueue().enqueue(response(200, "{\"status\":\"READY\"}"));
        var plugin = plugin(queue);
        var client = client(plugin);

        Waiter<StructDocument, StructDocument> waiter = client.waiter("SprocketExists");
        var result = waiter.waitFor(sprocketInput(client, "s5"), Duration.ofSeconds(5));

        assertThat(result.expectOutput().getMember("status").asString(), equalTo("READY"));
        assertThat(inputMember(plugin, 0, "id"), equalTo("s5"));
    }

    @Test
    public void inheritedOverloadsAcceptStructDocuments() {
        var queue = new MockQueue()
                .enqueue(response(200, "{\"status\":\"READY\"}"))
                .enqueue(response(200, "{\"status\":\"READY\"}"))
                .enqueue(response(200, "{\"status\":\"READY\"}"));
        var plugin = plugin(queue);
        var client = client(plugin);
        DynamicWaiter waiter = client.waiter("SprocketExists");

        // Each static input type resolves to exactly one overload.
        StructDocument struct = sprocketInput(client, "s6");
        Document document = Document.ofObject(Map.of("id", "s7"));
        Map<String, Object> map = Map.of("id", "s8");
        WaiterResult<StructDocument> fromStruct = waiter.waitFor(struct, Duration.ofSeconds(5));
        WaiterResult<StructDocument> fromDocument = waiter.waitFor(document, Duration.ofSeconds(5));
        WaiterResult<StructDocument> fromMap = waiter.waitFor(map, Duration.ofSeconds(5));

        assertThat(fromStruct.attempts(), is(1));
        assertThat(fromDocument.attempts(), is(1));
        assertThat(fromMap.attempts(), is(1));
        assertThat(inputMember(plugin, 0, "id"), equalTo("s6"));
        assertThat(inputMember(plugin, 1, "id"), equalTo("s7"));
        assertThat(inputMember(plugin, 2, "id"), equalTo("s8"));
    }

    @Test
    public void inheritedWaitAndOptionsAcceptStructDocuments() {
        var queue = new MockQueue()
                .enqueue(response(200, "{\"status\":\"READY\"}"))
                .enqueue(response(200, "{\"status\":\"READY\"}"));
        var plugin = plugin(queue);
        var client = client(plugin);
        var waiter = client.waiter("SprocketExists");

        waiter.wait(sprocketInput(client, "s9"), Duration.ofSeconds(5));
        var result = waiter.waitFor(sprocketInput(client, "s10"), NO_DELAY);

        assertThat(result.attempts(), is(1));
        assertThat(inputMember(plugin, 0, "id"), equalTo("s9"));
        assertThat(inputMember(plugin, 1, "id"), equalTo("s10"));
    }

    @Test
    public void settersTakeEffect() {
        var queue = new MockQueue()
                .enqueue(response(200, "{\"status\":\"CREATING\"}"))
                .enqueue(response(200, "{\"status\":\"READY\"}"));
        var client = client(plugin(queue));
        var waiter = client.waiter("SprocketExists");
        var backoffCalls = new AtomicInteger();
        var intercepted = new AtomicInteger();

        waiter.backoffStrategy((attempt, remaining) -> {
            backoffCalls.incrementAndGet();
            return 0;
        });
        waiter.overrideConfig(RequestOverrideConfig.builder()
                .addInterceptor(new ClientInterceptor() {
                    @Override
                    public void readBeforeExecution(InputHook<?, ?> hook) {
                        intercepted.incrementAndGet();
                    }
                })
                .build());
        var result = waiter.waitFor(Map.of("id", "s11"), Duration.ofSeconds(5));

        assertThat(result.attempts(), is(2));
        assertThat(backoffCalls.get(), is(1));
        assertThat(intercepted.get(), is(2));
    }

    @Test
    public void paginatesWithServiceLevelTokens() {
        var queue = new MockQueue()
                .enqueue(response(200, "{\"nextToken\":\"t1\",\"sprockets\":[\"a\",\"b\"]}"))
                .enqueue(response(200, "{\"nextToken\":\"t2\",\"sprockets\":[\"c\",\"d\"]}"))
                .enqueue(response(200, "{\"sprockets\":[\"e\"]}"));
        var plugin = plugin(queue);
        var client = client(plugin);

        List<String> items = new ArrayList<>();
        for (StructDocument page : client.paginate("ListSprockets", Map.of("filter", "big", "maxResults", 2))) {
            for (var item : page.getMember("sprockets").asList()) {
                items.add(item.asString());
            }
        }

        assertThat(items, contains("a", "b", "c", "d", "e"));
        assertThat(queue.remaining(), is(0));
        var requests = plugin.getRequests();
        assertThat(requests.size(), is(3));
        assertThat(inputMember(plugin, 0, "nextToken"), nullValue());
        assertThat(inputMember(plugin, 1, "nextToken"), equalTo("t1"));
        assertThat(inputMember(plugin, 2, "nextToken"), equalTo("t2"));
        for (int i = 0; i < 3; i++) {
            assertThat(inputMember(plugin, i, "filter"), equalTo("big"));
            assertThat(((Document) requests.get(i).input()).getMember("maxResults").asInteger(), is(2));
        }
    }

    @Test
    public void paginatesWithNestedTokensAndNoPageSize() {
        var queue = new MockQueue()
                .enqueue(response(200, "{\"page\":{\"next\":\"m1\",\"items\":[\"x\"]}}"))
                .enqueue(response(200, "{\"page\":{\"items\":[\"y\"]}}"));
        var plugin = plugin(queue);
        var client = client(plugin);

        List<String> items = new ArrayList<>();
        for (var page : client.paginate("ListGears", Document.ofObject(Map.of()))) {
            for (var item : page.getMember("page").getMember("items").asList()) {
                items.add(item.asString());
            }
        }

        assertThat(items, contains("x", "y"));
        assertThat(inputMember(plugin, 0, "marker"), nullValue());
        assertThat(inputMember(plugin, 1, "marker"), equalTo("m1"));
        assertThat(((Document) plugin.getRequests().get(1).input()).getMember("maxResults"), nullValue());
    }

    @Test
    public void paginateRejectsOperationsThatAreNotPaginated() {
        var client = client(plugin(new MockQueue()));

        var e = assertThrows(IllegalArgumentException.class, () -> client.paginate("GetSprocket", Map.of()));

        assertThat(e.getMessage(), containsString("GetSprocket"));
        assertThat(e.getMessage(), containsString("is not paginated"));
        assertThrows(IllegalArgumentException.class, () -> client.paginate("Missing", Map.of()));
    }

    private static StructDocument sprocketInput(DynamicClient client, String id) {
        return (StructDocument) client.createStruct(
                ShapeId.from("smithy.example#GetSprocketInput"),
                Document.ofObject(Map.of("id", id)));
    }

    private static String inputMember(MockPlugin plugin, int request, String member) {
        var value = ((Document) plugin.getRequests().get(request).input()).getMember(member);
        return value == null ? null : value.asString();
    }
}
