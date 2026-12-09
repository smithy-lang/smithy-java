/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.client.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.smithy.java.auth.api.SignResult;
import software.amazon.smithy.java.auth.api.identity.IdentityResolver;
import software.amazon.smithy.java.auth.api.identity.IdentityResult;
import software.amazon.smithy.java.aws.auth.api.identity.AwsCredentialsIdentity;
import software.amazon.smithy.java.client.core.auth.scheme.AuthScheme;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeOption;
import software.amazon.smithy.java.client.http.mock.MockPlugin;
import software.amazon.smithy.java.client.http.mock.MockQueue;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.error.CallException;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.dynamicclient.DynamicClient;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.retries.StandardRetryStrategy;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * End-to-end check that an unmodeled expired-credential error invalidates the identity and retries the request with
 * refreshed credentials, while a modeled one does neither.
 */
class ExpiredCredentialRetryTest {

    private static final ShapeId SERVICE = ShapeId.from("smithy.example#Sprockets");
    private static final ShapeId SCHEME_ID = ShapeId.from("smithy.example#testAuth");

    private static final Model MODEL = Model.assembler()
            .addUnparsedModel("test.smithy", """
                    $version: "2"
                    namespace smithy.example

                    @aws.protocols#restJson1
                    service Sprockets {
                        operations: [GetSprocket, GetGadget]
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

                    @http(method: "POST", uri: "/g")
                    operation GetGadget {
                        input := {
                            id: String
                        }
                        output := {
                            id: String
                        }
                        errors: [ExpiredTokenException]
                    }

                    @error("client")
                    @httpError(400)
                    structure ExpiredTokenException {
                        message: String
                    }
                    """)
            .discoverModels()
            .assemble()
            .unwrap();

    @ParameterizedTest
    @ValueSource(strings = {"ExpiredToken", "ExpiredTokenException"})
    void retriesUnmodeledExpiredCredentialErrorWithRefreshedCredentials(String code) {
        var queue = new MockQueue()
                .enqueue(error(code))
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                        .toUnmodifiable());
        var resolver = new RotatingResolver();
        var signedWith = new CopyOnWriteArrayList<String>();

        var response = client(queue, resolver, signedWith)
                .call("GetSprocket", Document.ofObject(Map.of("id", "1")));

        assertEquals("1", response.getMember("id").asString());
        assertEquals(1, resolver.invalidations.get());
        assertEquals(List.of("AK1", "AK2"), signedWith);
        assertEquals(0, queue.remaining());
    }

    @Test
    void doesNotRetryModeledExpiredCredentialError() {
        var queue = new MockQueue()
                .enqueue(error("ExpiredTokenException"))
                .enqueue(HttpResponse.create()
                        .setStatusCode(200)
                        .setBody(DataStream.ofString("{\"id\":\"1\"}"))
                        .toUnmodifiable());
        var resolver = new RotatingResolver();
        var signedWith = new CopyOnWriteArrayList<String>();
        var client = client(queue, resolver, signedWith);

        assertThrows(CallException.class, () -> client.call("GetGadget", Document.ofObject(Map.of("id", "1"))));
        assertEquals(0, resolver.invalidations.get());
        assertEquals(List.of("AK1"), signedWith);
        assertEquals(1, queue.remaining());
    }

    private static HttpResponse error(String code) {
        return HttpResponse.create()
                .setStatusCode(400)
                .setBody(DataStream.ofString("{\"__type\":\"" + code + "\",\"message\":\"expired\"}"))
                .toUnmodifiable();
    }

    private static DynamicClient client(MockQueue queue, RotatingResolver resolver, List<String> signedWith) {
        var scheme = AuthScheme.of(
                SCHEME_ID,
                HttpRequest.class,
                AwsCredentialsIdentity.class,
                (request, identity, properties) -> {
                    signedWith.add(identity.accessKeyId());
                    return new SignResult<>(request);
                });
        return DynamicClient.builder()
                .serviceId(SERVICE)
                .model(MODEL)
                .addPlugin(MockPlugin.builder().addQueue(queue).build())
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost:8081"))
                .authSchemeResolver(params -> List.of(new AuthSchemeOption(SCHEME_ID)))
                .putSupportedAuthSchemes(scheme)
                .addIdentityResolver(resolver)
                .addPlugin(new AwsCredentialChainPlugin())
                .retryStrategy(StandardRetryStrategy.builder()
                        .backoffBaseDelay(Duration.ZERO)
                        .backoffMaxBackoff(Duration.ZERO)
                        .build())
                .build();
    }

    /** Returns AK1 until invalidated, then AK2. */
    private static final class RotatingResolver implements IdentityResolver<AwsCredentialsIdentity> {
        final AtomicInteger invalidations = new AtomicInteger();

        @Override
        public IdentityResult<AwsCredentialsIdentity> resolveIdentity(Context requestProperties) {
            var key = invalidations.get() == 0 ? "AK1" : "AK2";
            return IdentityResult.of(AwsCredentialsIdentity.create(key, "SK"));
        }

        @Override
        public Class<AwsCredentialsIdentity> identityType() {
            return AwsCredentialsIdentity.class;
        }

        @Override
        public void invalidate(AwsCredentialsIdentity rejectedIdentity) {
            invalidations.incrementAndGet();
        }

        @Override
        public boolean isInvalidationSupported() {
            return true;
        }
    }
}
