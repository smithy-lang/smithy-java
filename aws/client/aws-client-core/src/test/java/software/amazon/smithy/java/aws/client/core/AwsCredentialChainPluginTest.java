/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.client.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.auth.api.SignResult;
import software.amazon.smithy.java.auth.api.identity.IdentityResolver;
import software.amazon.smithy.java.auth.api.identity.IdentityResolvers;
import software.amazon.smithy.java.auth.api.identity.IdentityResult;
import software.amazon.smithy.java.aws.auth.api.identity.AwsCredentialsIdentity;
import software.amazon.smithy.java.aws.client.core.settings.RegionSetting;
import software.amazon.smithy.java.client.core.ClientConfig;
import software.amazon.smithy.java.client.core.RequestOverrideConfig;
import software.amazon.smithy.java.client.core.auth.scheme.AuthScheme;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.dynamicclient.DynamicClient;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.shapes.ShapeId;

class AwsCredentialChainPluginTest {

    private static final AuthScheme<Object, AwsCredentialsIdentity> SIGV4 = AuthScheme.of(
            ShapeId.from("aws.auth#sigv4"),
            Object.class,
            AwsCredentialsIdentity.class,
            (request, identity, properties) -> new SignResult<>(request));

    @Test
    void installsDefaultChainWhenNoCredentialsResolverIsRegistered() {
        var config = ClientConfig.builder().putSupportedAuthSchemes(SIGV4);

        new AwsCredentialChainPlugin().configureClient(config);

        assertEquals(1, config.identityResolvers().size());
        assertEquals(AwsCredentialsIdentity.class, config.identityResolvers().get(0).identityType());
        assertTrue(config.interceptors().contains(InvalidateCredentialsInterceptor.INSTANCE));
    }

    @Test
    void honorsStaticCredentialsRegisteredViaIdentityResolverOf() {
        // IdentityResolver.of reports the hidden record class, not AwsCredentialsIdentity.
        var userResolver = IdentityResolver.of(AwsCredentialsIdentity.create("AKID", "secret"));
        var config = ClientConfig.builder()
                .putSupportedAuthSchemes(SIGV4)
                .addIdentityResolver(userResolver);

        new AwsCredentialChainPlugin().configureClient(config);

        assertEquals(List.of(userResolver), config.identityResolvers());
        var resolved = IdentityResolvers.of(config.identityResolvers()).identityResolver(AwsCredentialsIdentity.class);
        assertSame(userResolver, resolved);
        assertEquals("AKID", resolved.resolveIdentity(Context.empty()).unwrap().accessKeyId());
    }

    @Test
    void honorsResolverTypedAsCredentialsSubtype() {
        var userResolver = new SessionCredentialsResolver();
        var config = ClientConfig.builder()
                .putSupportedAuthSchemes(SIGV4)
                .addIdentityResolver(userResolver);

        new AwsCredentialChainPlugin().configureClient(config);

        assertEquals(List.of(userResolver), config.identityResolvers());
        assertSame(userResolver,
                IdentityResolvers.of(config.identityResolvers()).identityResolver(AwsCredentialsIdentity.class));
    }

    @Test
    void requestRegionOverrideKeepsTheBuildTimeChain() throws Exception {
        var model = Model.assembler()
                .addUnparsedModel("test.smithy", """
                        $version: "2"
                        namespace smithy.example

                        @aws.protocols#restJson1
                        service Sprockets {}
                        """)
                .discoverModels()
                .assemble()
                .unwrap();
        try (var client = DynamicClient.builder()
                .serviceId(ShapeId.from("smithy.example#Sprockets"))
                .model(model)
                .putSupportedAuthSchemes(SIGV4)
                .putConfig(RegionSetting.REGION, "us-east-1")
                .endpointResolver(EndpointResolver.staticEndpoint("https://localhost"))
                .addPlugin(new AwsCredentialChainPlugin())
                .build()) {
            var config = client.config();
            var chain = resolverFor(config);

            // The chain is pinned to the build-time region, so a region override alone keeps it.
            var regionOnly = config.withRequestOverride(RequestOverrideConfig.builder()
                    .putConfig(RegionSetting.REGION, "eu-west-1")
                    .build());

            assertInstanceOf(LeasedIdentityResolver.class, chain);
            assertSame(chain, resolverFor(regionOnly));

            // An identity resolver on the override replaces the chain for that request.
            var overrideResolver = new ExactCredentialsResolver();
            var withResolver = config.withRequestOverride(RequestOverrideConfig.builder()
                    .putConfig(RegionSetting.REGION, "eu-west-1")
                    .addIdentityResolver(overrideResolver)
                    .build());

            assertSame(overrideResolver, resolverFor(withResolver));
        }
    }

    private static IdentityResolver<AwsCredentialsIdentity> resolverFor(ClientConfig config) {
        return IdentityResolvers.of(config.identityResolvers()).identityResolver(AwsCredentialsIdentity.class);
    }

    @Test
    void doesNothingWithoutAwsAuthScheme() {
        var config = ClientConfig.builder().putSupportedAuthSchemes(AuthScheme.noAuthAuthScheme());

        new AwsCredentialChainPlugin().configureClient(config);

        assertTrue(config.identityResolvers().isEmpty());
        assertTrue(config.interceptors().isEmpty());
    }

    private static final class ExactCredentialsResolver implements IdentityResolver<AwsCredentialsIdentity> {
        @Override
        public IdentityResult<AwsCredentialsIdentity> resolveIdentity(Context requestProperties) {
            return IdentityResult.of(AwsCredentialsIdentity.create("AKID", "secret"));
        }

        @Override
        public Class<AwsCredentialsIdentity> identityType() {
            return AwsCredentialsIdentity.class;
        }
    }

    private interface SessionCredentials extends AwsCredentialsIdentity {}

    private static final class SessionCredentialsResolver implements IdentityResolver<SessionCredentials> {
        @Override
        public IdentityResult<SessionCredentials> resolveIdentity(Context requestProperties) {
            return IdentityResult.of(new SessionCredentials() {
                @Override
                public String accessKeyId() {
                    return "AKID";
                }

                @Override
                public String secretAccessKey() {
                    return "secret";
                }
            });
        }

        @Override
        public Class<SessionCredentials> identityType() {
            return SessionCredentials.class;
        }
    }
}
