/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.credentials.chain;

import java.util.ArrayList;
import java.util.List;
import software.amazon.smithy.java.auth.api.identity.IdentityResolver;
import software.amazon.smithy.java.aws.auth.api.identity.AwsCredentialsIdentity;
import software.amazon.smithy.java.aws.config.AwsConfigCredentialSource;
import software.amazon.smithy.java.aws.config.AwsProfile;
import software.amazon.smithy.utils.SmithyInternalApi;

/**
 * Builds and validates the source path of a profile assume-role provider during chain assembly.
 *
 * <p>The path is a finite, immutable sequence of source resolvers, not another top-level credential chain. It
 * follows the Modular AWS Credential Chains SEP and the Assume Role SEP:
 *
 * <ul>
 *   <li>A direct self-reference is valid only when the profile has complete session or static keys, which become
 *       the source credentials.</li>
 *   <li>In a referenced source profile, complete keys terminate traversal even if that profile also declares a
 *       role.</li>
 *   <li>Any other repeated profile is a cycle.</li>
 *   <li>A referenced source profile resolves only the eligible source types, in this order: session keys, static
 *       keys, another role, web identity, SSO session, legacy SSO, login, and credential process. All but keys and
 *       roles resolve through the installed {@link ProfileSourceIdentityProvider} for their slot. A
 *       {@code role_arn} with {@code web_identity_token_file} is web identity, never another assume-role hop.</li>
 *   <li>{@code credential_source} composes the named {@link SourceIdentityProvider} through
 *       {@link ChainSetup#sourceResolver(String, Class)}; it is not a second pass through the chain.</li>
 * </ul>
 *
 * <p>Every invalid path fails with a {@link ChainAssemblyException} before any service call runs. This class does
 * no I/O: the caller supplies the factory that turns each nested role into a resolver (an STS client in
 * production, a stub in conformance tests).
 */
@SmithyInternalApi
public final class AssumeRoleSourcePath {

    /**
     * Creates the resolver that assumes a nested role in a source path.
     */
    @FunctionalInterface
    public interface RoleResolverFactory {
        /**
         * @param role the nested role to assume.
         * @param source the already-validated resolver for that role's source credentials.
         * @return a resolver that assumes {@code role} using {@code source}.
         */
        IdentityResolver<AwsCredentialsIdentity> create(
                AwsConfigCredentialSource.AssumeRole role,
                IdentityResolver<AwsCredentialsIdentity> source
        );
    }

    private AssumeRoleSourcePath() {}

    /**
     * Builds the source resolver for the selected profile's role.
     *
     * @param role the selected profile's assume-role configuration.
     * @param selectedProfileName the selected profile's name.
     * @param setup the current assembly context.
     * @param nestedRoles creates resolvers for roles reached through {@code source_profile}.
     * @return the resolver for the source credentials of {@code role}.
     * @throws ChainAssemblyException if the source path is invalid.
     */
    public static IdentityResolver<AwsCredentialsIdentity> sourceFor(
            AwsConfigCredentialSource.AssumeRole role,
            String selectedProfileName,
            ChainSetup setup,
            RoleResolverFactory nestedRoles
    ) {
        return roleSource(role, selectedProfileName, setup, nestedRoles, List.of(selectedProfileName));
    }

    private static IdentityResolver<AwsCredentialsIdentity> roleSource(
            AwsConfigCredentialSource.AssumeRole role,
            String currentProfileName,
            ChainSetup setup,
            RoleResolverFactory nestedRoles,
            List<String> path
    ) {
        if (role.sourceProfile() != null && role.credentialSource() != null) {
            throw invalid(currentProfileName,
                    "Profile '" + currentProfileName
                            + "' has role_arn with both source_profile and credential_source");
        }
        if (role.sourceProfile() != null) {
            if (role.sourceProfile().equals(currentProfileName)) {
                var keys = keyResolver(requireProfile(setup, currentProfileName));
                if (keys == null) {
                    throw invalid(currentProfileName,
                            "Profile '" + currentProfileName
                                    + "' references itself as source_profile without complete static or session keys");
                }
                return keys;
            }
            return sourceProfile(role.sourceProfile(), setup, nestedRoles, path);
        }
        if (role.credentialSource() != null) {
            return setup.sourceResolver(role.credentialSource(), AwsCredentialsIdentity.class);
        }
        throw invalid(currentProfileName,
                "Profile '" + currentProfileName + "' has role_arn without source_profile or credential_source");
    }

    private static IdentityResolver<AwsCredentialsIdentity> sourceProfile(
            String profileName,
            ChainSetup setup,
            RoleResolverFactory nestedRoles,
            List<String> path
    ) {
        if (path.contains(profileName)) {
            var cycle = new ArrayList<>(path);
            cycle.add(profileName);
            String rendered = String.join(" -> ", cycle);
            throw new ChainAssemblyException(ChainAssemblyException.Reason.CIRCULAR_SOURCE_PROFILE,
                    rendered,
                    "Circular source_profile reference detected: " + rendered);
        }

        AwsProfile profile = requireProfile(setup, profileName);

        // Keys in a referenced source profile terminate traversal, even when it also declares a role.
        var keys = keyResolver(profile);
        if (keys != null) {
            return keys;
        }

        for (AwsConfigCredentialSource source : profile.credentialSources()) {
            if (source instanceof AwsConfigCredentialSource.AssumeRole nested) {
                var nextPath = new ArrayList<>(path);
                nextPath.add(profileName);
                var nestedSource = roleSource(nested, profileName, setup, nestedRoles, List.copyOf(nextPath));
                return nestedRoles.create(nested, nestedSource);
            }
        }

        // The remaining eligible source types, in chain order, resolve through the installed provider for their
        // slot.
        for (AwsConfigCredentialSource source : profile.credentialSources()) {
            StandardProvider slot = null;
            String name = null;
            switch (source) {
                case AwsConfigCredentialSource.WebIdentityToken ignored -> {
                    slot = StandardProvider.PROFILE_WEB_IDENTITY;
                    name = "ProfileWebIdentity";
                }
                case AwsConfigCredentialSource.SsoSession ignored -> {
                    slot = StandardProvider.PROFILE_SSO_SESSION;
                    name = "ProfileSsoSession";
                }
                case AwsConfigCredentialSource.LegacySso ignored -> {
                    slot = StandardProvider.PROFILE_LEGACY_SSO;
                    name = "ProfileLegacySso";
                }
                case AwsConfigCredentialSource.LoginSession ignored -> {
                    slot = StandardProvider.PROFILE_LOGIN;
                    name = "Login";
                }
                case AwsConfigCredentialSource.CredentialProcess ignored -> {
                    slot = StandardProvider.PROFILE_CREDENTIAL_PROCESS;
                    name = "ProfileCredentialProcess";
                }
                default -> {
                }
            }
            if (slot != null) {
                return setup.profileSourceResolver(slot, name, profile, AwsCredentialsIdentity.class);
            }
        }

        throw invalid(profileName, "Source profile '" + profileName + "' has no eligible credential source");
    }

    private static AwsProfile requireProfile(ChainSetup setup, String profileName) {
        AwsProfile profile = setup.profileFile() == null ? null : setup.profileFile().profile(profileName);
        if (profile == null) {
            throw invalid(profileName, "Source profile '" + profileName + "' not found");
        }
        return profile;
    }

    private static ChainAssemblyException invalid(String profileName, String message) {
        return new ChainAssemblyException(ChainAssemblyException.Reason.INVALID_SOURCE_PROFILE, profileName, message);
    }

    private static IdentityResolver<AwsCredentialsIdentity> keyResolver(AwsProfile profile) {
        // Session keys are the more specific match, so they win over static keys from the same profile.
        for (AwsConfigCredentialSource source : profile.credentialSources()) {
            if (source instanceof AwsConfigCredentialSource.SessionKeys keys) {
                return IdentityResolver.of(AwsCredentialsIdentity.class,
                        AwsCredentialsIdentity.create(
                                keys.accessKeyId(),
                                keys.secretAccessKey(),
                                keys.sessionToken(),
                                null,
                                keys.accountId()));
            }
        }
        for (AwsConfigCredentialSource source : profile.credentialSources()) {
            if (source instanceof AwsConfigCredentialSource.StaticKeys keys) {
                return IdentityResolver.of(AwsCredentialsIdentity.class,
                        AwsCredentialsIdentity.create(
                                keys.accessKeyId(),
                                keys.secretAccessKey(),
                                null,
                                null,
                                keys.accountId()));
            }
        }
        return null;
    }
}
