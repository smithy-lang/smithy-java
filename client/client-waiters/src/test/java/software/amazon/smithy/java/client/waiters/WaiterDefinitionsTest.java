/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.waiters;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.aws.client.restjson.RestJsonClientProtocol;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeResolver;
import software.amazon.smithy.java.client.http.mock.MockPlugin;
import software.amazon.smithy.java.client.http.mock.MockQueue;
import software.amazon.smithy.java.client.waiters.models.GetFoosInput;
import software.amazon.smithy.java.client.waiters.models.GetFoosOutput;
import software.amazon.smithy.java.client.waiters.models.TestOperationWaitable;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.dynamicclient.DynamicClient;
import software.amazon.smithy.java.dynamicschemas.StructDocument;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.shapes.ShapeId;

public class WaiterDefinitionsTest {
    private static final String ID = "test-id";

    private static software.amazon.smithy.waiters.Waiter definition(String acceptors) {
        return software.amazon.smithy.waiters.Waiter.fromNode(Node.parse("""
                {"minDelay": 1, "maxDelay": 1, "acceptors": %s}
                """.formatted(acceptors)));
    }

    @Test
    public void pollsUntilModeledSuccess() {
        var client = new MockClient(ID,
                List.of(new GetFoosOutput("BUILDING"), new GetFoosOutput("DONE")));
        var waiter = Waiter.fromDefinition(client::getFoosSync, definition("""
                [{"state": "success", "matcher": {
                    "output": {"path": "status", "expected": "DONE", "comparator": "stringEquals"}}}]
                """));
        // Avoid the modeled one-second delay between polls.
        waiter.backoffStrategy((attempt, remaining) -> 0);

        assertDoesNotThrow(() -> waiter.wait(new GetFoosInput(ID), Duration.ofSeconds(5)));
    }

    @Test
    public void evaluatesAcceptorsInModeledOrderAndKeepsRepeatedStates() {
        var acceptors = """
                [
                  {"state": "failure", "matcher": {
                     "output": {"path": "status", "expected": "BROKEN", "comparator": "stringEquals"}}},
                  {"state": "failure", "matcher": {
                     "output": {"path": "status", "expected": "STOPPED", "comparator": "stringEquals"}}},
                  {"state": "success", "matcher": {"success": true}}
                ]
                """;
        var broken = new MockClient(ID, List.of(new GetFoosOutput("BROKEN")));
        var brokenWaiter = Waiter.fromDefinition(broken::getFoosSync, definition(acceptors));
        var done = new MockClient(ID, List.of(new GetFoosOutput("DONE")));
        var doneWaiter = Waiter.fromDefinition(done::getFoosSync, definition(acceptors));

        var e = assertThrows(WaiterFailureException.class,
                () -> brokenWaiter.wait(new GetFoosInput(ID), Duration.ofSeconds(5)));
        assertThat(e.getMessage(), containsString("FAILURE"));
        assertDoesNotThrow(() -> doneWaiter.wait(new GetFoosInput(ID), Duration.ofSeconds(5)));
    }

    @Test
    public void loadsDefinitionsBundledNextToAClass() {
        var client = new MockClient(ID,
                List.of(new GetFoosOutput("BUILDING"), new GetFoosOutput("DONE")));
        var waiter = Waiter.fromResource(client::getFoosSync, WaiterDefinitionsTest.class, "FooDone");
        waiter.backoffStrategy((attempt, remaining) -> 0);

        assertDoesNotThrow(() -> waiter.wait(new GetFoosInput(ID), Duration.ofSeconds(5)));

        var e = assertThrows(IllegalArgumentException.class,
                () -> Waiter.fromResource(client::getFoosSync, WaiterDefinitionsTest.class, "Missing"));
        assertThat(e.getMessage(), containsString("FooDone"));
    }

    @Test
    public void reportsMissingBundledDefinitions() {
        var client = new MockClient(ID, List.of());

        var e = assertThrows(IllegalStateException.class,
                () -> Waiter.fromResource(client::getFoosSync, MockClient.class, "FooDone"));

        assertThat(e.getMessage(), containsString("MockClient.waiters.json"));
    }

    @Test
    public void fromModelRequiresTheWaitableTrait() {
        var client = new MockClient(ID, List.of());

        var e = assertThrows(IllegalArgumentException.class,
                () -> Waiter.fromModel(new TestOperationWaitable(), "FooDone", client::getFoosSync));

        assertThat(e.getMessage(), containsString("smithy.waiters#waitable"));
    }

    private static final Model MODEL = Model.assembler()
            .addUnparsedModel("test.smithy", """
                    $version: "2"
                    namespace smithy.example

                    use aws.protocols#restJson1
                    use smithy.waiters#waitable

                    @restJson1
                    service Builds {
                        operations: [GetBuild]
                    }

                    @readonly
                    @http(method: "POST", uri: "/build")
                    @waitable(
                        BuildDone: {
                            minDelay: 1
                            acceptors: [
                                {
                                    state: "failure"
                                    matcher: {
                                        output: { path: "status", expected: "FAILED", comparator: "stringEquals" }
                                    }
                                }
                                {
                                    state: "success"
                                    matcher: {
                                        output: { path: "status", expected: "DONE", comparator: "stringEquals" }
                                    }
                                }
                                {
                                    state: "retry"
                                    matcher: { errorType: "BuildNotFound" }
                                }
                            ]
                        }
                    )
                    operation GetBuild {
                        input := {
                            id: String
                        }
                        output := {
                            status: String
                        }
                        errors: [BuildNotFound]
                    }

                    @error("client")
                    @httpError(404)
                    structure BuildNotFound {}
                    """)
            .discoverModels()
            .assemble()
            .unwrap();

    @Test
    public void dynamicClientsResolveWaitersFromTheModel() {
        var service = ShapeId.from("smithy.example#Builds");
        var queue = new MockQueue()
                .enqueue(response(404, "{\"__type\":\"BuildNotFound\"}"))
                .enqueue(response(200, "{\"status\":\"RUNNING\"}"))
                .enqueue(response(200, "{\"status\":\"DONE\"}"));
        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .protocol(new RestJsonClientProtocol(service))
                .addPlugin(MockPlugin.builder().addQueue(queue).build())
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .build();

        var operation = client.getOperation("GetBuild");
        Waiter<StructDocument, StructDocument> waiter = Waiter.fromModel(
                operation,
                "BuildDone",
                (input, override) -> (StructDocument) client.call("GetBuild", input, override));
        waiter.backoffStrategy((attempt, remaining) -> 0);
        var input = (StructDocument) client.createStruct(
                operation.inputSchema().id(),
                Document.ofObject(Map.of("id", "1")));

        assertThat(waiter.name(), equalTo("BuildDone"));
        assertDoesNotThrow(() -> waiter.wait(input, Duration.ofSeconds(5)));
        assertThat(queue.remaining(), is(0));
    }

    @Test
    public void dynamicClientWaitersReachModeledFailure() {
        var service = ShapeId.from("smithy.example#Builds");
        var queue = new MockQueue().enqueue(response(200, "{\"status\":\"FAILED\"}"));
        var client = DynamicClient.builder()
                .serviceId(service)
                .model(MODEL)
                .protocol(new RestJsonClientProtocol(service))
                .addPlugin(MockPlugin.builder().addQueue(queue).build())
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost"))
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .build();
        var operation = client.getOperation("GetBuild");
        Waiter<StructDocument, StructDocument> waiter = Waiter.fromModel(
                operation,
                "BuildDone",
                (input, override) -> (StructDocument) client.call("GetBuild", input, override));
        var input = (StructDocument) client.createStruct(operation.inputSchema().id(), Document.ofObject(Map.of()));

        assertThrows(WaiterFailureException.class, () -> waiter.wait(input, Duration.ofSeconds(5)));

        var e = assertThrows(IllegalArgumentException.class,
                () -> Waiter.fromModel(operation, "Missing", (i, o) -> i));
        assertThat(e.getMessage(), containsString("BuildDone"));
    }

    private static HttpResponse response(int status, String body) {
        return HttpResponse.create()
                .setStatusCode(status)
                .setBody(DataStream.ofString(body))
                .toUnmodifiable();
    }
}
