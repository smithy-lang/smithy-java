/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.credentials.chain;

import java.util.Objects;

/**
 * Thrown when an {@link IdentityChain} cannot be assembled, so client construction fails.
 *
 * <p>The {@link #reason()} is a stable category that callers and conformance tests can match on without parsing
 * the human-readable message. It extends {@link IllegalStateException} so existing callers that catch that type
 * keep working.
 */
public final class ChainAssemblyException extends IllegalStateException {

    /**
     * The category of assembly failure.
     */
    public enum Reason {
        /** Two registered providers share a {@link ChainIdentityProvider#name()}. */
        DUPLICATE_PROVIDER_NAME,

        /** Two registered providers claim the same {@link StandardProvider} slot. */
        DUPLICATE_STANDARD_SLOT,

        /** An assume-role {@code source_profile} path repeats a profile other than a valid direct self-reference. */
        CIRCULAR_SOURCE_PROFILE,

        /**
         * An assume-role source path is invalid: a missing source profile, a self-reference without complete keys,
         * a role with both or neither of {@code source_profile} and {@code credential_source}, or a source profile
         * with no usable credentials.
         */
        INVALID_SOURCE_PROFILE,

        /** A {@code credential_source} names a provider that is not installed or cannot act as a source. */
        MISSING_SOURCE_PROVIDER
    }

    private final Reason reason;
    private final String detail;

    /**
     * @param reason failure category.
     * @param detail the profile path, profile name, provider name, or slot associated with the failure.
     * @param message human-readable message.
     */
    ChainAssemblyException(Reason reason, String detail, String message) {
        super(message);
        this.reason = Objects.requireNonNull(reason, "reason");
        this.detail = detail;
    }

    /**
     * @return the failure category.
     */
    public Reason reason() {
        return reason;
    }

    /**
     * @return the profile path, profile name, provider name, or slot associated with the failure, or {@code null}.
     */
    public String detail() {
        return detail;
    }
}
