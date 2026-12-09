/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.auth.api.identity;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class InvalidationSupportTest {

    @Test
    void staticResolverDoesNotSupportInvalidation() {
        assertFalse(IdentityResolver.of(TokenIdentity.create("token")).isInvalidationSupported());
    }

    @Test
    void cachingResolverSupportsInvalidation() {
        try (var caching =
                CachingIdentityResolver.builder(IdentityResolver.of(TokenIdentity.create("token"))).build()) {
            assertTrue(caching.isInvalidationSupported());
        }
    }

    @Test
    void chainSupportsInvalidationWhenAnyResolverDoes() {
        IdentityResolver<TokenIdentity> fixed = IdentityResolver.of(TokenIdentity.class, TokenIdentity.create("a"));
        try (var caching = CachingIdentityResolver.builder(fixed).build()) {
            assertFalse(IdentityResolver.chain(List.of(fixed, fixed)).isInvalidationSupported());
            assertTrue(IdentityResolver.chain(List.of(fixed, caching)).isInvalidationSupported());
        }
    }
}
