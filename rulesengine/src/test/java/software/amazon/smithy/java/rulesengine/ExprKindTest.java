/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.EnumMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ExprKindTest {
    @Test
    void everyExprTypeHasItsOwnKind() throws Exception {
        Map<Expr.Kind, Class<?>> seen = new EnumMap<>(Expr.Kind.class);
        for (Class<?> type : Expr.class.getPermittedSubclasses()) {
            var components = type.getRecordComponents();
            var parameterTypes = new Class<?>[components.length];
            var args = new Object[components.length];
            for (int i = 0; i < components.length; i++) {
                parameterTypes[i] = components[i].getType();
                args[i] = defaultValue(parameterTypes[i]);
            }
            var expr = (Expr) type.getDeclaredConstructor(parameterTypes).newInstance(args);
            var previous = seen.put(expr.kind(), type);
            assertEquals(null, previous, type + " reuses the kind of " + previous);
        }
        assertEquals(Expr.Kind.values().length, seen.size(), "every kind belongs to exactly one type");
    }

    private static Object defaultValue(Class<?> type) {
        if (type == int.class) {
            return 0;
        } else if (type == boolean.class) {
            return false;
        }
        return null;
    }
}
