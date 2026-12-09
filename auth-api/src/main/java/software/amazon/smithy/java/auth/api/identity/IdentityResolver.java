/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.auth.api.identity;

import java.util.List;
import software.amazon.smithy.java.context.Context;

/**
 * Interface for loading {@link Identity} that is used for authentication.
 */
public interface IdentityResolver<IdentityT extends Identity> {
    /**
     * Resolve the identity from this identity resolver.
     *
     * <p>Expected errors like missing environment variables are expected to return a result that contains an
     * error string. Unexpected errors like malformed input or networking errors are allowed to throw exceptions.
     *
     * <p>Implementations must treat the request properties as read-only because the context may be unmodifiable or
     * shared with other components of the call.
     *
     * @param requestProperties The request properties used to resolve an Identity.
     * @return the resolved identity result.
     */
    IdentityResult<IdentityT> resolveIdentity(Context requestProperties);

    /**
     * Retrieve the class of the identity resolved by this identity resolver.
     *
     * @return the class of the identity.
     */
    Class<IdentityT> identityType();

    /**
     * Signals that a rejected identity should be invalidated if it is still current.
     *
     * <p>This is typically called by an interceptor when a service returns an expired- or invalid-credential error
     * (e.g., {@code ExpiredTokenException}), indicating that the identity used for the request is no longer valid.
     *
     * <p>The default implementation is a no-op. Refreshable caching resolvers such as
     * {@link CachingIdentityResolver} can require a refresh while retaining the cached identity as a fallback.
     *
     * @param rejectedIdentity identity used to sign the rejected request.
     */
    default void invalidate(IdentityT rejectedIdentity) {}

    /**
     * Returns whether {@link #invalidate(Identity)} can cause a later resolution to return a different identity.
     *
     * <p>Callers use this to decide whether retrying a request rejected for expired credentials can succeed. The
     * answer describes the resolver, not its current identity: for example, it does not depend on whether the cached
     * identity has an expiration.
     *
     * <p>The default returns {@code false}. Resolvers that return a fixed or snapshotted identity keep the default.
     * A resolver that implements {@link #invalidate(Identity)} to refresh its identity should override this to
     * return {@code true}.
     *
     * @return {@code true} if invalidation can produce a different identity.
     */
    default boolean isInvalidationSupported() {
        return false;
    }

    /**
     * Combines multiple identity resolvers with the same identity type into a single resolver.
     *
     * @param resolvers Resolvers to combine.
     * @return the combined resolvers.
     */
    static <I extends Identity> IdentityResolver<I> chain(List<IdentityResolver<I>> resolvers) {
        return new IdentityResolverChain<>(resolvers);
    }

    /**
     * Create an implementation of {@link IdentityResolver} that returns a specific, pre-defined instance of
     * {@link Identity}.
     *
     * <p>The resolver reports the runtime class of {@code identity} as its identity type. To report an identity
     * interface instead, use {@link #of(Class, Identity)}.
     */
    static <I extends Identity> IdentityResolver<I> of(I identity) {
        return new StaticIdentityResolver<>(identity);
    }

    /**
     * Create an implementation of {@link IdentityResolver} that returns a specific, pre-defined instance of
     * {@link Identity} and reports {@code identityType} as its identity type.
     *
     * @throws IllegalArgumentException if {@code identity} is not an instance of {@code identityType}.
     */
    static <I extends Identity> IdentityResolver<I> of(Class<I> identityType, I identity) {
        return new StaticIdentityResolver<>(identityType, identity);
    }
}
