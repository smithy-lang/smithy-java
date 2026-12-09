/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.credentials.chain;

import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.java.auth.api.identity.IdentityResolver;
import software.amazon.smithy.java.aws.config.AwsProfile;

/**
 * A profile chain provider that can also resolve a profile referenced as an assume-role {@code source_profile}.
 *
 * <p>When a recursively referenced source profile declares an eligible source other than keys or another role
 * (web identity, SSO session, legacy SSO, login, or credential process), the assume-role source path asks the
 * provider registered for that source's {@link StandardProvider} slot to create the resolver. If no registered
 * provider for that slot implements this interface, assembly fails with
 * {@link ChainAssemblyException.Reason#MISSING_SOURCE_PROVIDER}.
 *
 * <p>The provider must claim its slot with {@link OrderingConstraint.Standard}. It should create the resolver
 * without network I/O; service calls happen when the resolver is used.
 */
public interface ProfileSourceIdentityProvider extends ChainIdentityProvider {
    /**
     * Creates a resolver for a referenced source profile.
     *
     * <p>This method is called only during chain assembly. Implementations must not retain the mutable
     * {@link ChainSetup}.
     *
     * @param identityType identity type to resolve.
     * @param profile the referenced source profile, which is not the selected profile.
     * @param setup current assembly context.
     * @return the resolver, or {@code null} if the profile has no source this provider handles.
     */
    IdentityResolver<?> createProfileResolver(
            Class<? extends Identity> identityType,
            AwsProfile profile,
            ChainSetup setup
    );
}
