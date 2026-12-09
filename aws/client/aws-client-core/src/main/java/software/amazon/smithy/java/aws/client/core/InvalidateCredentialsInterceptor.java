/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.client.core;

import java.util.Set;
import software.amazon.smithy.java.auth.api.identity.Identity;
import software.amazon.smithy.java.auth.api.identity.IdentityResolver;
import software.amazon.smithy.java.client.core.CallContext;
import software.amazon.smithy.java.client.core.interceptors.ClientInterceptor;
import software.amazon.smithy.java.client.core.interceptors.OutputHook;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.error.CallException;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.retries.api.RetrySafety;

/**
 * Interceptor that invalidates the request's identity when a service rejects its credentials, and marks the request
 * retryable so the next attempt resolves refreshed credentials.
 *
 * <p>Per the Credential Refresh Behavior SEP and the Retry SEP, the trigger is an {@code ExpiredToken} or
 * {@code ExpiredTokenException} error code that the operation does not model. A modeled error, including one declared
 * at the service level, never triggers invalidation, because those operations use the code for failures unrelated to
 * the signing credentials. Identity is resolved again on every attempt, so the retry picks up refreshed credentials.
 */
final class InvalidateCredentialsInterceptor implements ClientInterceptor {

    static final InvalidateCredentialsInterceptor INSTANCE = new InvalidateCredentialsInterceptor();

    private static final Set<String> EXPIRED_CODES = Set.of("ExpiredToken", "ExpiredTokenException");

    private InvalidateCredentialsInterceptor() {}

    @Override
    public void readAfterAttempt(OutputHook<?, ?, ?, ?> hook, RuntimeException error) {
        invalidate(hook.context(), error);
    }

    void invalidate(Context context, RuntimeException error) {
        if (!shouldInvalidate(context, error)) {
            return;
        }

        var identity = context.get(CallContext.IDENTITY);
        var resolver = context.get(CallContext.IDENTITY_RESOLVER);
        if (identity == null || resolver == null || !resolver.identityType().isInstance(identity)) {
            return;
        }
        invalidate(resolver, identity);

        if (error instanceof CallException callException) {
            callException.isRetrySafe(RetrySafety.YES);
        }
    }

    private static <I extends Identity> void invalidate(IdentityResolver<I> resolver, Identity rejectedIdentity) {
        resolver.invalidate(resolver.identityType().cast(rejectedIdentity));
    }

    private static boolean shouldInvalidate(Context context, RuntimeException error) {
        if (error == null || error instanceof ModeledException) {
            return false;
        }
        String errorCode = context.get(CallContext.RESPONSE_ERROR_CODE);
        return errorCode != null && EXPIRED_CODES.contains(errorCode);
    }
}
