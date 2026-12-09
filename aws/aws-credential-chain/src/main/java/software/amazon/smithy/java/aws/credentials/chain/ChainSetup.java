/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.credentials.chain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Function;
import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.java.auth.api.identity.IdentityResolver;
import software.amazon.smithy.java.aws.config.AwsProfile;
import software.amazon.smithy.java.aws.config.AwsProfileFile;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.utils.SmithyInternalApi;

/**
 * Mutable assembly context passed to each {@link ChainIdentityProvider#setup} during
 * {@link IdentityChain} construction.
 *
 * <p>Providers use this to:
 * <ul>
 *   <li>Read shared state ({@link #profile()}, {@link #profileFile()}, {@link #executor()})</li>
 *   <li>Write shared state ({@link #setProfileFile(AwsProfileFile)}, {@link #setProfile(AwsProfile)})</li>
 *   <li>Register resolvers ({@link #addResolver(IdentityResolver)}, {@link #addTerminalResolver(IdentityResolver)})</li>
 *   <li>Read environment variables ({@link #getenv(String)})</li>
 * </ul>
 *
 * <p>When {@link #addTerminalResolver(IdentityResolver)} is called, assembly stops immediately
 * and no further providers are invoked.
 *
 * <p>This class is not thread-safe. It is used only during the single-threaded assembly phase.
 * Resolvers MUST NOT retain a reference to this object.
 */
public final class ChainSetup {
    private final ScheduledExecutorService executor;
    private final String profileNameOverride;
    private final String regionOverride;
    private final Context properties;
    private final List<NamedResolver> resolvers = new ArrayList<>();
    private final Set<StandardProvider> detectedSlots = EnumSet.noneOf(StandardProvider.class);
    private final Function<String, String> envFn;
    private AwsProfileFile profileFile;
    private AwsProfile profile;
    private boolean terminal;
    private ChainIdentityProvider currentProvider;
    private Map<String, SourceIdentityProvider> sourceProviders = Map.of();
    private Map<StandardProvider, ChainIdentityProvider> standardProviders = Map.of();

    private ChainSetup(Builder builder) {
        this.executor = builder.executor;
        this.profileNameOverride = builder.profileNameOverride;
        this.regionOverride = builder.regionOverride;
        this.properties = Context.create();
        this.envFn = builder.envFn;
        this.profileFile = builder.profileFile;
    }

    /**
     * Creates a new builder for {@link ChainSetup}.
     *
     * @return a new builder.
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns the shared executor for scheduling background credential refresh tasks.
     *
     * @return the scheduled executor, or {@code null} if none was configured.
     */
    public ScheduledExecutorService executor() {
        return executor;
    }

    /**
     * Returns the client-specified profile name override, or {@code null} to use the
     * default resolution order ({@code AWS_PROFILE} env var, {@code aws.profile} system
     * property, then {@code "default"}).
     *
     * @return the profile name override, or {@code null}.
     */
    public String profileNameOverride() {
        return profileNameOverride;
    }

    /**
     * Returns the client-specified region override used by providers that resolve credentials via a service call
     * (e.g., STS, SSO), or {@code null} to fall back to the {@code AWS_REGION}/{@code AWS_DEFAULT_REGION}
     * environment variables and the profile {@code region} property.
     *
     * <p>This affects only which regional endpoint those providers call; it does not parameterize the chain itself.
     *
     * @return the region override, or {@code null}.
     */
    public String regionOverride() {
        return regionOverride;
    }

    /**
     * Returns the value of the given environment variable, or {@code null} if not set.
     *
     * <p>In production this delegates to {@link System#getenv(String)}. In tests, a custom
     * function can be provided via {@link Builder#env(Function)} for isolation.
     *
     * @param name the environment variable name.
     * @return the value, or {@code null}.
     */
    public String getenv(String name) {
        return envFn.apply(name);
    }

    /**
     * Returns the environment lookup function configured for this assembly.
     *
     * <p>Resolvers that need environment values after assembly can retain this function without retaining the
     * mutable {@code ChainSetup}.
     *
     * @return the configured environment variable lookup function.
     */
    public Function<String, String> environment() {
        return envFn;
    }

    /**
     * Returns the environment variable lookup function this setup was built with, so the chain can perform slot
     * detection ({@link StandardProvider#isDetected(Function)}) against the same environment it was assembled
     * against rather than the real process environment.
     *
     * @return the environment variable lookup function.
     */
    Function<String, String> envFn() {
        return envFn;
    }

    /**
     * Returns a general-purpose typed property bag for sharing additional state between
     * providers during assembly.
     *
     * @return the shared context properties.
     */
    public Context properties() {
        return properties;
    }

    /**
     * Creates a resolver from a discovered provider using its canonical name.
     *
     * <p>The provider does not need to participate in the top-level chain. This allows an explicitly selected
     * profile to suppress top-level environment credentials while still using Environment as an assume-role
     * {@code credential_source}.
     *
     * @param providerName canonical provider name.
     * @param identityType required identity type.
     * @param <I> identity type.
     * @return a resolver created by the named provider.
     * @throws IllegalStateException if the provider is unavailable, unsupported as a source, disabled, or returns
     *     an incompatible resolver.
     */
    public <I extends Identity> IdentityResolver<I> sourceResolver(String providerName, Class<I> identityType) {
        Objects.requireNonNull(providerName, "providerName");
        Objects.requireNonNull(identityType, "identityType");
        SourceIdentityProvider provider = sourceProviders.get(providerName.toLowerCase(Locale.ROOT));
        if (provider == null) {
            throw new ChainAssemblyException(ChainAssemblyException.Reason.MISSING_SOURCE_PROVIDER,
                    providerName,
                    missingSourceMessage(providerName));
        }
        IdentityResolver<?> resolver = provider.createResolver(identityType, this);
        if (resolver == null) {
            throw new ChainAssemblyException(ChainAssemblyException.Reason.MISSING_SOURCE_PROVIDER,
                    providerName,
                    "Credential source provider '" + providerName + "' is not available for "
                            + identityType.getName());
        }
        if (!identityType.isAssignableFrom(resolver.identityType())) {
            throw new IllegalStateException(
                    "Credential source provider '" + providerName + "' created a resolver for "
                            + resolver.identityType().getName() + " when " + identityType.getName() + " is required");
        }
        @SuppressWarnings("unchecked")
        IdentityResolver<I> result = (IdentityResolver<I>) resolver;
        return result;
    }

    /**
     * Creates a resolver for a profile referenced as an assume-role {@code source_profile}, using the provider
     * registered for the given standard slot.
     *
     * @param slot the slot of the referenced profile's source, such as {@link StandardProvider#PROFILE_WEB_IDENTITY}.
     * @param providerName canonical name of that source, used in errors.
     * @param profile the referenced source profile.
     * @param identityType required identity type.
     * @param <I> identity type.
     * @return a resolver for the referenced profile.
     * @throws ChainAssemblyException with {@link ChainAssemblyException.Reason#MISSING_SOURCE_PROVIDER} if no
     *     registered provider for {@code slot} implements {@link ProfileSourceIdentityProvider} or it cannot resolve
     *     the profile.
     */
    <I extends Identity> IdentityResolver<I> profileSourceResolver(
            StandardProvider slot,
            String providerName,
            AwsProfile profile,
            Class<I> identityType
    ) {
        Objects.requireNonNull(slot, "slot");
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(identityType, "identityType");
        if (!(standardProviders.get(slot) instanceof ProfileSourceIdentityProvider provider)) {
            String message = "Source profile '" + profile.name() + "' requires the " + providerName
                    + " credential provider, which is not installed";
            if (slot.moduleSuggestion() != null) {
                message += "; add " + slot.moduleSuggestion() + " to the classpath";
            }
            throw new ChainAssemblyException(ChainAssemblyException.Reason.MISSING_SOURCE_PROVIDER,
                    providerName,
                    message);
        }
        IdentityResolver<?> resolver = provider.createProfileResolver(identityType, profile, this);
        if (resolver == null) {
            throw new ChainAssemblyException(ChainAssemblyException.Reason.MISSING_SOURCE_PROVIDER,
                    providerName,
                    "Credential provider '" + provider.name() + "' cannot resolve source profile '"
                            + profile.name() + "' for " + identityType.getName());
        }
        if (!identityType.isAssignableFrom(resolver.identityType())) {
            throw new IllegalStateException(
                    "Credential provider '" + provider.name() + "' created a resolver for "
                            + resolver.identityType().getName() + " when " + identityType.getName() + " is required");
        }
        @SuppressWarnings("unchecked")
        IdentityResolver<I> result = (IdentityResolver<I>) resolver;
        return result;
    }

    private static String missingSourceMessage(String providerName) {
        String message = "No credential source provider is registered with name '" + providerName + "'";
        // The canonical credential_source names from the Assume Role SEP, mapped to the slot whose module provides
        // them, so the error can name the module to install.
        StandardProvider slot = switch (providerName.toLowerCase(Locale.ROOT)) {
            case "environment" -> StandardProvider.ENVIRONMENT;
            case "ecscontainer" -> StandardProvider.ECS_CONTAINER;
            case "ec2instancemetadata" -> StandardProvider.EC2_INSTANCE_METADATA;
            default -> null;
        };
        if (slot == null || slot.moduleSuggestion() == null) {
            return message;
        }
        return message + "; add " + slot.moduleSuggestion() + " to the classpath";
    }

    /**
     * Returns the parsed AWS config/credentials file, or {@code null} if not yet loaded.
     *
     * <p>Populated by the {@code SHARED_CONFIG} provider during assembly.
     *
     * @return the parsed profile file, or {@code null}.
     */
    public AwsProfileFile profileFile() {
        return profileFile;
    }

    /**
     * Sets the parsed AWS config/credentials file. Called by the {@code SHARED_CONFIG}
     * provider during assembly.
     *
     * @param profileFile the parsed profile file.
     */
    public void setProfileFile(AwsProfileFile profileFile) {
        this.profileFile = profileFile;
    }

    /**
     * Returns the active AWS profile, or {@code null} if not yet loaded.
     *
     * <p>Populated by the {@code SHARED_CONFIG} provider during assembly.
     *
     * @return the active profile, or {@code null}.
     */
    public AwsProfile profile() {
        return profile;
    }

    /**
     * Sets the active AWS profile. Called by the {@code SHARED_CONFIG} provider during assembly.
     *
     * @param profile the active profile.
     */
    public void setProfile(AwsProfile profile) {
        this.profile = profile;
    }

    /**
     * Records that configuration for a standard provider slot was detected during assembly.
     *
     * <p>This is used by providers such as {@code SHARED_CONFIG}, which detects profile-based
     * sources on behalf of optional provider modules.
     *
     * @param slot detected standard provider slot.
     */
    public void markDetected(StandardProvider slot) {
        detectedSlots.add(Objects.requireNonNull(slot, "slot"));
    }

    /**
     * Returns whether configuration for a standard provider slot was detected during assembly.
     *
     * <p>Providers can use this to preserve source precedence when a higher-priority provider's module is absent.
     * For example, profile key providers defer when the selected profile declares assume-role configuration so
     * that the chain reports the missing STS module instead of silently using those keys directly.
     *
     * @param slot standard provider slot.
     * @return {@code true} if configuration for the slot was detected.
     */
    public boolean isDetected(StandardProvider slot) {
        return detectedSlots.contains(Objects.requireNonNull(slot, "slot"));
    }

    Set<StandardProvider> detectedSlots() {
        return detectedSlots;
    }

    /**
     * Registers a resolver at the current provider's position. Assembly continues after
     * this call. May be called multiple times to register multiple resolvers that stack
     * at this position.
     *
     * <p>If the resolver is {@link AutoCloseable}, ownership transfers to the assembled chain. It is closed when the
     * chain is closed or if assembly fails after registration.
     *
     * @param resolver the identity resolver to register.
     */
    public void addResolver(IdentityResolver<?> resolver) {
        addResolver(resolver, currentProvider.featureIds());
    }

    /**
     * Registers a resolver with source-specific feature IDs at the current provider's position.
     *
     * <p>If the resolver is {@link AutoCloseable}, ownership transfers to the assembled chain. It is closed when the
     * chain is closed or if assembly fails after registration.
     *
     * @param resolver resolver to register.
     * @param featureIds feature IDs emitted when this resolver succeeds.
     */
    public void addResolver(IdentityResolver<?> resolver, Set<CredentialFeatureId> featureIds) {
        resolvers.add(new NamedResolver(currentProvider.name(), featureIds, resolver));
    }

    /**
     * Registers a resolver and stops assembly immediately. No further providers will be
     * called. Use when the credential source is authoritative once detected (e.g.,
     * environment variables contain a complete set of credentials, or a profile explicitly
     * configures assume-role).
     *
     * <p>If the resolver is {@link AutoCloseable}, ownership transfers to the assembled chain. It is closed when the
     * chain is closed or if assembly fails after registration.
     *
     * @param resolver the identity resolver to register.
     */
    public void addTerminalResolver(IdentityResolver<?> resolver) {
        addTerminalResolver(resolver, currentProvider.featureIds());
    }

    /**
     * Registers a terminal resolver with source-specific feature IDs.
     *
     * <p>If the resolver is {@link AutoCloseable}, ownership transfers to the assembled chain. It is closed when the
     * chain is closed or if assembly fails after registration.
     *
     * @param resolver resolver to register.
     * @param featureIds feature IDs emitted when this resolver succeeds.
     */
    public void addTerminalResolver(IdentityResolver<?> resolver, Set<CredentialFeatureId> featureIds) {
        resolvers.add(new NamedResolver(currentProvider.name(), featureIds, resolver));
        this.terminal = true;
    }

    /**
     * Sets the current provider being assembled. Called by the chain before invoking
     * each provider's {@link ChainIdentityProvider#setup} method so that
     * {@link #addResolver} and {@link #addTerminalResolver} can associate the resolver
     * with the correct provider name and feature IDs.
     *
     * <p>This method is public to support unit testing of individual providers in
     * isolation. Production code should not call this directly.
     *
     * @param provider the provider currently being assembled.
     */
    @SmithyInternalApi
    public void setCurrentProvider(ChainIdentityProvider provider) {
        this.currentProvider = provider;
    }

    /**
     * Installs the source-capable providers discovered for this assembly.
     *
     * <p>This method is public for provider-level tests. Production code calls it from {@link IdentityChain}.
     *
     * @param providers all discovered chain providers.
     */
    @SmithyInternalApi
    public void setProviders(List<ChainIdentityProvider> providers) {
        Map<String, SourceIdentityProvider> result = new HashMap<>();
        Map<StandardProvider, ChainIdentityProvider> standards = new EnumMap<>(StandardProvider.class);
        for (ChainIdentityProvider provider : providers) {
            if (provider instanceof SourceIdentityProvider sourceProvider) {
                result.put(provider.name().toLowerCase(Locale.ROOT), sourceProvider);
            }
            if (provider.ordering() instanceof OrderingConstraint.Standard(StandardProvider slot)) {
                standards.putIfAbsent(slot, provider);
            }
        }
        sourceProviders = Map.copyOf(result);
        standardProviders = Collections.unmodifiableMap(standards);
    }

    /**
     * Returns the list of resolvers registered during assembly, in the order they were added.
     *
     * @return the ordered list of named resolvers.
     */
    public List<NamedResolver> resolvers() {
        return resolvers;
    }

    boolean isTerminal() {
        return terminal;
    }

    /**
     * A resolver paired with the name and feature IDs of the provider that registered it.
     *
     * @param name       the canonical name of the provider that registered this resolver.
     * @param featureIds the feature IDs to emit on successful resolution.
     * @param resolver   the identity resolver.
     */
    public record NamedResolver(String name, Set<CredentialFeatureId> featureIds, IdentityResolver<?> resolver) {
        public NamedResolver {
            Objects.requireNonNull(name, "name");
            featureIds = Set.copyOf(featureIds);
            Objects.requireNonNull(resolver, "resolver");
        }
    }

    /**
     * Builder for {@link ChainSetup}.
     */
    public static final class Builder {
        private ScheduledExecutorService executor;
        private String profileNameOverride;
        private String regionOverride;
        private Function<String, String> envFn = System::getenv;
        private AwsProfileFile profileFile;

        private Builder() {}

        /**
         * Sets the shared executor for background credential refresh.
         *
         * @param executor the scheduled executor.
         * @return this builder.
         */
        public Builder executor(ScheduledExecutorService executor) {
            this.executor = executor;
            return this;
        }

        /**
         * Sets the profile name override. When set, the {@code SHARED_CONFIG} provider
         * uses this name instead of resolving from {@code AWS_PROFILE} or system properties, and top-level
         * environment credential resolution is suppressed.
         *
         * @param profileNameOverride the profile name to use.
         * @return this builder.
         */
        public Builder profileNameOverride(String profileNameOverride) {
            this.profileNameOverride = profileNameOverride;
            return this;
        }

        /**
         * Sets the region override. When set, providers that resolve credentials via a service call (e.g., STS,
         * SSO) use this region for their endpoint instead of resolving it from {@code AWS_REGION},
         * {@code AWS_DEFAULT_REGION}, or the profile {@code region} property.
         *
         * @param regionOverride the region to use, e.g. {@code "us-west-2"}.
         * @return this builder.
         */
        public Builder regionOverride(String regionOverride) {
            this.regionOverride = regionOverride;
            return this;
        }

        /**
         * Sets the function used to resolve environment variables. Defaults to
         * {@link System#getenv(String)}. Override in tests for isolation.
         *
         * @param envFn the environment variable lookup function.
         * @return this builder.
         */
        public Builder env(Function<String, String> envFn) {
            this.envFn = envFn;
            return this;
        }

        /**
         * Supplies an already-parsed AWS config/credentials file. When set, the {@code SHARED_CONFIG} provider
         * uses this file instead of reading {@code ~/.aws/config} and {@code ~/.aws/credentials} from disk. Use
         * when the caller has already loaded the profile file, or to point the chain at a non-default location.
         *
         * @param profileFile the parsed profile file.
         * @return this builder.
         */
        public Builder profileFile(AwsProfileFile profileFile) {
            this.profileFile = profileFile;
            return this;
        }

        /**
         * Builds the {@link ChainSetup}.
         *
         * @return the constructed setup.
         */
        public ChainSetup build() {
            return new ChainSetup(this);
        }
    }
}
