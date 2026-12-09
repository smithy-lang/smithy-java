/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.credentials.sts;

import software.amazon.smithy.java.auth.api.identity.IdentityResolver;
import software.amazon.smithy.java.aws.auth.api.identity.AwsCredentialsIdentity;
import software.amazon.smithy.java.aws.config.AwsConfigCredentialSource;
import software.amazon.smithy.java.aws.credentials.chain.AssumeRoleSourcePath;
import software.amazon.smithy.java.aws.credentials.chain.AwsCredentialCaching;
import software.amazon.smithy.java.aws.credentials.chain.ChainSetup;

/**
 * Builds the immutable source-resolver path for a profile assume-role provider, assuming nested roles with STS.
 */
final class ProfileSourceResolver {
    private ProfileSourceResolver() {}

    static IdentityResolver<AwsCredentialsIdentity> resolve(
            AwsConfigCredentialSource.AssumeRole role,
            String selectedProfileName,
            ChainSetup setup
    ) {
        return AssumeRoleSourcePath.sourceFor(role, selectedProfileName, setup, (nested, nestedSource) -> {
            var endpoint = StsEndpointConfig.resolve(nested.region(), setup);
            var nestedResolver = new StsAssumeRoleResolver(nested, endpoint, nestedSource);
            return AwsCredentialCaching.staticallyStable(nestedResolver, setup.executor());
        });
    }
}
