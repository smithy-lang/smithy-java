/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import software.amazon.smithy.java.io.uri.SmithyUri;

/**
 * Small helpers that generated rules call, so the emitted bytecode stays straight-line. Each is a one-liner
 * that HotSpot inlines into the generated method.
 */
final class GeneratedSupport {

    private GeneratedSupport() {}

    static boolean notNull(Object value) {
        return value != null;
    }

    static boolean isNull(Object value) {
        return value == null;
    }

    /** The truthiness the tree runtime uses: set and not {@code false}. */
    static boolean truthy(Object value) {
        return value != null && value != Boolean.FALSE;
    }

    static boolean isTrue(Object value) {
        return value == Boolean.TRUE;
    }

    static boolean isFalse(Object value) {
        return value == Boolean.FALSE;
    }

    /** {@code expected.equals(value)}; a literal receiver needs no null check. */
    static boolean equalsLiteral(String value, String expected) {
        return expected.equals(value);
    }

    // Joins template parts. The parts are checked non-null before the call, as the tree runtime fails on a
    // null part.
    static String join2(String a, String b) {
        return a + b;
    }

    static String join3(String a, String b, String c) {
        return a + b + c;
    }

    static String join4(String a, String b, String c, String d) {
        return a + b + c + d;
    }

    static String join5(String a, String b, String c, String d, String e) {
        return a + b + c + d + e;
    }

    static String join6(String a, String b, String c, String d, String e, String f) {
        return a + b + c + d + e + f;
    }

    static Object apply3(RulesFunction function, Object a, Object b, Object c) {
        return function.apply(a, b, c);
    }

    /** A result URL that is not statically a string or URI. */
    static SmithyUri toUri(RulesEvaluator ev, Object url) {
        return url instanceof SmithyUri uri ? uri : ev.uriFactory.createUri((String) url);
    }

    /** Rejects a resolution missing a required parameter, as {@link RegisterFiller} does. */
    static void checkRequired(long filled, long required, Object definitions) {
        long missing = required & ~filled;
        if (missing != 0) {
            var defs = (RegisterDefinition[]) definitions;
            throw new RulesEvaluationError("Missing required parameter: "
                    + defs[Long.numberOfTrailingZeros(missing)].name());
        }
    }
}
