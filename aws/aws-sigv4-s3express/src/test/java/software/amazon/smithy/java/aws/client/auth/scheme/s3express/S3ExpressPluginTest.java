/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.client.auth.scheme.s3express;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.client.core.Client;
import software.amazon.smithy.java.client.core.auth.scheme.AuthSchemeResolver;
import software.amazon.smithy.java.client.core.interceptors.ClientInterceptor;
import software.amazon.smithy.java.client.http.mock.MockPlugin;
import software.amazon.smithy.java.client.http.mock.MockQueue;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.dynamicclient.DynamicClient;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.rulesengine.Bytecode;
import software.amazon.smithy.java.rulesengine.RulesEngineBuilder;
import software.amazon.smithy.java.rulesengine.RulesEngineSettings;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.shapes.ServiceShape;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.transform.ModelTransformer;
import software.amazon.smithy.rulesengine.language.EndpointRuleSet;
import software.amazon.smithy.rulesengine.logic.cfg.Cfg;
import software.amazon.smithy.rulesengine.traits.EndpointBddTrait;
import software.amazon.smithy.rulesengine.traits.EndpointRuleSetTrait;

class S3ExpressPluginTest {

    private static final CreateSessionCallback CALLBACK = (bucket, baseCredentials) -> baseCredentials;
    private static final ShapeId SERVICE_ID = ShapeId.from("com.example.storage#Storage");

    // S3-like: declares DisableS3ExpressSessionAuth and selects sigv4-s3express unless it's set.
    private static final String S3_EXPRESS_RULES =
            """
                    @smithy.rules#clientContextParams(DisableS3ExpressSessionAuth: { type: "boolean", documentation: "Disable." })
                    @smithy.rules#endpointRuleSet({
                        version: "1.1"
                        parameters: {
                            DisableS3ExpressSessionAuth: { type: "boolean", required: false, documentation: "Disable." }
                        }
                        rules: [
                            {
                                type: "endpoint"
                                conditions: [
                                    {
                                        fn: "ite"
                                        argv: [{ fn: "coalesce", argv: [{ ref: "DisableS3ExpressSessionAuth" }, false] }, "sigv4", "sigv4-s3express"]
                                        assign: "_s3e_auth"
                                    }
                                ]
                                endpoint: {
                                    url: "https://example.s3express.amazonaws.com"
                                    properties: {
                                        authSchemes: [{ name: "{_s3e_auth}", signingName: "s3express", signingRegion: "us-east-1" }]
                                    }
                                }
                            }
                        ]
                    })
                    """;

    // S3 Control-like: plain sigv4 with an s3express signing name and no DisableS3ExpressSessionAuth parameter.
    private static final String SIGV4_RULES_WITH_S3EXPRESS_SIGNING_NAME = """
            @smithy.rules#endpointRuleSet({
                version: "1.0"
                parameters: {}
                rules: [
                    {
                        type: "endpoint"
                        conditions: []
                        endpoint: {
                            url: "https://example.s3-control.amazonaws.com"
                            properties: {
                                authSchemes: [{ name: "sigv4", signingName: "s3express", signingRegion: "us-east-1" }]
                            }
                        }
                    }
                ]
            })
            """;

    @Test
    void appliesWhenEndpointRuleSetDeclaresParameter() {
        assertApplies(client(model(S3_EXPRESS_RULES), null));
    }

    @Test
    void appliesWhenEndpointBddDeclaresParameter() {
        assertApplies(client(withBdd(model(S3_EXPRESS_RULES)), null));
    }

    @Test
    void appliesWhenCompiledBytecodeDeclaresParameter() {
        // Generated clients don't keep the rules traits on the service schema; they load compiled bytecode.
        assertApplies(client(model(""), compile(model(S3_EXPRESS_RULES))));
    }

    @Test
    void doesNotApplyWhenEndpointRuleSetLacksParameter() {
        assertDoesNotApply(client(model(SIGV4_RULES_WITH_S3EXPRESS_SIGNING_NAME), null));
    }

    @Test
    void doesNotApplyWhenEndpointBddLacksParameter() {
        assertDoesNotApply(client(withBdd(model(SIGV4_RULES_WITH_S3EXPRESS_SIGNING_NAME)), null));
    }

    @Test
    void doesNotApplyWhenCompiledBytecodeLacksParameter() {
        assertDoesNotApply(client(model(""), compile(model(SIGV4_RULES_WITH_S3EXPRESS_SIGNING_NAME))));
    }

    @Test
    void compiledBytecodeTakesPrecedenceOverTraits() {
        assertDoesNotApply(client(model(S3_EXPRESS_RULES), compile(model(SIGV4_RULES_WITH_S3EXPRESS_SIGNING_NAME))));
    }

    @Test
    void doesNotChangePathOfServiceThatDoesNotUseS3ExpressAuth() {
        var mockQueue = new MockQueue();
        var mock = MockPlugin.builder().addQueue(mockQueue).build();
        var client = DynamicClient.builder()
                .model(model(SIGV4_RULES_WITH_S3EXPRESS_SIGNING_NAME))
                .addPlugin(mock)
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .endpointResolver(EndpointResolver.staticEndpoint("https://example.com"))
                .putConfig(S3ExpressContext.CREATE_SESSION_CALLBACK, CALLBACK)
                .build();
        mockQueue.enqueue(HttpResponse.create()
                .setStatusCode(200)
                .setBody(DataStream.ofString("{}"))
                .toUnmodifiable());

        // A bucket named like the first path segment would be stripped if the virtual-host interceptor ran.
        client.call("GetBucket", Document.of(Map.of("Bucket", Document.of("v20180820"))));

        var requests = mock.getRequests();
        assertThat(requests, hasSize(1));
        assertThat(requests.get(0).request().uri().getPath(), equalTo("/v20180820/bucket/v20180820"));
    }

    @Test
    void doesNotApplyWithoutEndpointRules() {
        assertDoesNotApply(client(model(""), null));
    }

    private static void assertApplies(Client client) {
        assertThat(client.config().interceptors(),
                hasItems(
                        S3ExpressBucketInterceptor.INSTANCE,
                        S3ExpressChecksumInterceptor.INSTANCE,
                        S3VirtualHostStyleInterceptor.INSTANCE));
        assertThat(hasS3ExpressAuthScheme(client), is(true));
    }

    private static void assertDoesNotApply(Client client) {
        for (ClientInterceptor interceptor : client.config().interceptors()) {
            assertThat(interceptor, not(sameInstance(S3ExpressBucketInterceptor.INSTANCE)));
            assertThat(interceptor, not(sameInstance(S3ExpressChecksumInterceptor.INSTANCE)));
            assertThat(interceptor, not(sameInstance(S3VirtualHostStyleInterceptor.INSTANCE)));
        }
        assertThat(hasS3ExpressAuthScheme(client), is(false));
    }

    private static boolean hasS3ExpressAuthScheme(Client client) {
        return client.config()
                .supportedAuthSchemes()
                .stream()
                .anyMatch(s -> s.schemeId().equals(S3ExpressAuthScheme.SCHEME_ID));
    }

    private static DynamicClient client(Model model, Bytecode bytecode) {
        var builder = DynamicClient.builder()
                .model(model)
                .authSchemeResolver(AuthSchemeResolver.NO_AUTH)
                .endpointResolver(EndpointResolver.staticEndpoint("https://example.com"))
                .putConfig(S3ExpressContext.CREATE_SESSION_CALLBACK, CALLBACK);
        if (bytecode != null) {
            builder.putConfig(RulesEngineSettings.BYTECODE, bytecode);
        }
        return builder.build();
    }

    private static EndpointRuleSet ruleSet(Model model) {
        return model.expectShape(SERVICE_ID).expectTrait(EndpointRuleSetTrait.class).getEndpointRuleSet();
    }

    private static Bytecode compile(Model model) {
        return new RulesEngineBuilder().compile(ruleSet(model));
    }

    private static Model withBdd(Model model) {
        var bdd = EndpointBddTrait.from(Cfg.from(ruleSet(model)));
        var service = model.expectShape(SERVICE_ID, ServiceShape.class)
                .toBuilder()
                .removeTrait(EndpointRuleSetTrait.ID)
                .addTrait(bdd)
                .build();
        return ModelTransformer.create().replaceShapes(model, List.of(service));
    }

    private static Model model(String rulesTrait) {
        return Model.assembler()
                .addUnparsedModel("test.smithy", """
                        $version: "2"
                        namespace com.example.storage

                        @aws.protocols#restJson1
                        %s
                        service Storage {
                            operations: [GetBucket]
                        }

                        @http(method: "GET", uri: "/v20180820/bucket/{Bucket}")
                        @readonly
                        operation GetBucket {
                            input := {
                                @required
                                @httpLabel
                                Bucket: String
                            }
                            output := {}
                        }
                        """.formatted(rulesTrait))
                .discoverModels()
                .assemble()
                .unwrap();
    }
}
