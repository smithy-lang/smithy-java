/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import software.amazon.smithy.java.context.Context;

final class RegisterAllocator {
    private final List<RegisterDefinition> registry;
    private final NameIndex registryIndex;
    private final Map<String, Context.Key<?>> builtinKeys;

    RegisterAllocator(Map<String, Context.Key<?>> builtinKeys) {
        this(builtinKeys, 16);
    }

    /**
     * @param builtinKeys context keys for builtins, by builtin name.
     * @param expected how many registers are expected; more may be allocated.
     */
    RegisterAllocator(Map<String, Context.Key<?>> builtinKeys, int expected) {
        this.builtinKeys = builtinKeys;
        this.registryIndex = new NameIndex(expected);
        this.registry = new ArrayList<>(expected);
    }

    // Allocate an input parameter register.
    byte allocate(String name, boolean required, Object defaultValue, String builtin, boolean temp) {
        if (registry.size() >= 256) {
            throw new IllegalStateException("Too many registers: " + registry.size());
        }
        byte index = (byte) registry.size();
        if (registryIndex.putIfAbsent(name, index & 0xFF) >= 0) {
            throw new RulesEvaluationError("Duplicate variable name found in rules: " + name);
        }
        // Resolve builtin key at compile time
        Context.Key<?> builtinKey = builtin != null ? builtinKeys.get(builtin) : null;
        registry.add(new RegisterDefinition(name, required, defaultValue, builtin, builtinKey, temp));
        return index;
    }

    // Get or allocate a temp register for a variable by name.
    byte getOrAllocateRegister(String name) {
        int existing = registryIndex.get(name);
        if (existing >= 0) {
            return (byte) existing;
        }
        return allocate(name, false, null, null, true);
    }

    // Gets a register by name, throwing if it doesn't exist.
    byte getRegister(String name) {
        int result = registryIndex.get(name);
        if (result < 0) {
            throw new IllegalStateException("Variable '" + name + "' is referenced but never defined");
        }
        return (byte) result;
    }

    List<RegisterDefinition> getRegistry() {
        return registry;
    }
}
