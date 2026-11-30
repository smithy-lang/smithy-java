/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.codegen.client;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import smithy.java.codegen.server.test.client.TestServiceClient;
import smithy.java.codegen.server.test.client.TestServiceWaiter;
import smithy.java.codegen.server.test.model.EchoInput;
import software.amazon.smithy.java.aws.client.restjson.RestJsonClientProtocol;
import software.amazon.smithy.java.client.waiters.WaiterFailureException;
import software.amazon.smithy.java.codegen.client.util.EchoServer;
import software.amazon.smithy.java.core.schema.PreludeSchemas;
import software.amazon.smithy.java.endpoints.EndpointResolver;

public class WaiterTest {
    private static final EchoServer server = new EchoServer();
    private static final int PORT = 8889;

    private TestServiceWaiter waiters;

    @BeforeEach
    public void setup() {
        server.start(PORT);
        var client = TestServiceClient.builder()
                .protocol(new RestJsonClientProtocol(PreludeSchemas.DOCUMENT.id()))
                .endpointResolver(EndpointResolver.staticHost("http://127.0.0.1:" + PORT))
                .value(1L)
                .build();
        waiters = new TestServiceWaiter(client);
    }

    @AfterEach
    public void teardown() {
        server.stop();
    }

    @Test
    public void generatedWaiterReachesSuccess() {
        var input = EchoInput.builder().string("hello").build();

        assertDoesNotThrow(() -> waiters.echoMatches().wait(input, Duration.ofSeconds(5)));
    }

    @Test
    public void generatedWaiterKeepsEveryAcceptorInModeledOrder() {
        // The first of two failure acceptors matches before the success acceptor.
        var input = EchoInput.builder().string("broken").build();

        assertThrows(WaiterFailureException.class,
                () -> waiters.echoMatches().wait(input, Duration.ofSeconds(5)));
    }
}
