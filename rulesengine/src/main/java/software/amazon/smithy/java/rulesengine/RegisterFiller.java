/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import software.amazon.smithy.java.context.Context;

/**
 * Fills register arrays with parameter values, builtin providers, and validates required parameters.
 *
 * <p>This class optimizes for the common case where endpoint rules have fewer than 64 registers (parameters + temp
 * variables). For small register counts, we use bitmask operations in {@link FastRegisterFiller} which provides O(1)
 * checks for which registers need filling and validation.
 *
 * <p>For the rare case of 64+ registers, we fall back to {@link LargeRegisterFiller} which uses simple array
 * iteration. The selection is made at construction time based on the register count.
 */
abstract class RegisterFiller {
    // Dense arrays for key-based builtins
    protected final int[] keyBuiltinIndices; // Register indices that use keys
    protected final Context.Key<?>[] keyBuiltins; // Parallel array of keys
    protected final Object[] keyDefaults; // Parallel array of defaults

    // Dense arrays for provider-based builtins  
    protected final int[] providerBuiltinIndices; // Register indices that use providers
    protected final Function<Context, Object>[] providerBuiltins; // Parallel array of providers
    protected final Object[] providerDefaults; // Parallel array of defaults

    protected final NameIndex inputRegisterMap;
    protected final RegisterDefinition[] registerDefinitions;
    protected final Object[] registerTemplate;

    @SuppressWarnings("unchecked")
    protected RegisterFiller(
            RegisterDefinition[] registerDefinitions,
            NameIndex inputRegisterMap,
            Map<String, Function<Context, Object>> builtinProviders,
            int[] builtinIndices,
            Object[] registerTemplate
    ) {
        this.registerDefinitions = registerDefinitions;
        this.inputRegisterMap = inputRegisterMap;
        this.registerTemplate = registerTemplate;

        if (registerTemplate.length != registerDefinitions.length) {
            throw new IllegalArgumentException(String.format(
                    "Template length (%d) must match register definitions length (%d)",
                    registerTemplate.length,
                    registerDefinitions.length));
        }

        // Builtins with a default are already filled by the register template, so the runtime
        // loops can never evaluate them. Leave them out of the dense arrays entirely.
        int keyCount = 0, providerCount = 0;
        for (int regIndex : builtinIndices) {
            if (registerTemplate[regIndex] != null) {
                continue;
            }
            if (registerDefinitions[regIndex].builtinKey() != null) {
                keyCount++;
            } else {
                providerCount++;
            }
        }

        // Allocate dense arrays
        this.keyBuiltinIndices = new int[keyCount];
        this.keyBuiltins = new Context.Key[keyCount];
        this.keyDefaults = new Object[keyCount];
        this.providerBuiltinIndices = new int[providerCount];
        this.providerBuiltins = new Function[providerCount];
        this.providerDefaults = new Object[providerCount];

        // Fill dense arrays
        int ki = 0;
        int pi = 0;
        for (int regIndex : builtinIndices) {
            if (registerTemplate[regIndex] != null) {
                continue;
            }
            RegisterDefinition def = registerDefinitions[regIndex];
            if (def.builtinKey() != null) {
                keyBuiltinIndices[ki] = regIndex;
                keyBuiltins[ki] = def.builtinKey();
                keyDefaults[ki] = def.defaultValue();
                ki++;
            } else {
                Function<Context, Object> provider = builtinProviders.get(def.builtin());
                if (provider == null) {
                    throw new IllegalStateException("Missing builtin provider: " + def.builtin());
                }
                providerBuiltinIndices[pi] = regIndex;
                providerBuiltins[pi] = provider;
                providerDefaults[pi] = def.defaultValue();
                pi++;
            }
        }
    }

    /**
     * Fill the register array with parameter values, builtin providers, and validate required parameters.
     *
     * <p>First copies the register template to set up defaults and clear old state, then fills
     * parameters and builtins, and finally validates required parameters.
     *
     * @param sink the register array to fill
     * @param context the context for builtin providers
     * @param parameters the input parameters
     * @throws RulesEvaluationError if a required parameter is missing
     */
    abstract void fillRegisters(Object[] sink, Context context, Map<String, Object> parameters);

    /**
     * Fill registers using a pre-populated sink and filled bitmask from RegisterSink.
     * Skips the parameter iteration step since registers are already written.
     */
    abstract void fillRegisters(Object[] sink, Context context, long prefilled);

    /**
     * Factory method to create the appropriate RegisterFiller implementation.
     *
     * @param program the program whose register definitions and indices to use
     * @param builtinProviders map from builtin names to provider functions
     * @return the appropriate RegisterFiller implementation
     */
    static RegisterFiller of(RulesProgram program, Map<String, Function<Context, Object>> builtinProviders) {
        RegisterDefinition[] registerDefinitions = program.getRegisterDefinitions();
        int[] builtinIndices = program.builtinIndices;
        int[] hardRequiredIndices = program.hardRequiredIndices;
        NameIndex inputRegisterMap = program.inputRegisterMap;
        Object[] registerTemplate = program.registerTemplate;

        if (registerDefinitions.length < 64
                && program instanceof GeneratedProgram generated
                && generated.builtinProviders == builtinProviders) {
            return new GeneratedRegisterFiller(generated,
                    new FastRegisterFiller(registerDefinitions,
                            builtinIndices,
                            hardRequiredIndices,
                            inputRegisterMap,
                            builtinProviders,
                            registerTemplate),
                    builtinIndices,
                    inputRegisterMap,
                    builtinProviders,
                    registerTemplate);
        } else if (registerDefinitions.length < 64) {
            return new FastRegisterFiller(registerDefinitions,
                    builtinIndices,
                    hardRequiredIndices,
                    inputRegisterMap,
                    builtinProviders,
                    registerTemplate);
        } else {
            return new LargeRegisterFiller(registerDefinitions,
                    builtinIndices,
                    hardRequiredIndices,
                    inputRegisterMap,
                    builtinProviders,
                    registerTemplate);
        }
    }

    /**
     * Prototype: the filler generated for a {@link GeneratedProgram}, as straight-line code, once it is
     * generated; until then, the runtime filler.
     */
    private static final class GeneratedRegisterFiller extends RegisterFiller {
        private final GeneratedProgram program;
        private final RegisterFiller fallback;
        private final long defaultMask;

        GeneratedRegisterFiller(
                GeneratedProgram program,
                RegisterFiller fallback,
                int[] builtinIndices,
                NameIndex inputRegisterMap,
                Map<String, Function<Context, Object>> builtinProviders,
                Object[] registerTemplate
        ) {
            super(program.getRegisterDefinitions(),
                    inputRegisterMap,
                    builtinProviders,
                    builtinIndices,
                    registerTemplate);
            this.program = program;
            this.fallback = fallback;
            long mask = 0L;
            for (int i = 0; i < registerTemplate.length; i++) {
                if (registerTemplate[i] != null) {
                    mask |= 1L << i;
                }
            }
            this.defaultMask = mask;
        }

        @Override
        void fillRegisters(Object[] sink, Context context, Map<String, Object> parameters) {
            GeneratedRules rules = program.rules;
            if (rules == null) {
                fallback.fillRegisters(sink, context, parameters);
                return;
            }
            System.arraycopy(registerTemplate, 0, sink, 0, registerTemplate.length);
            long filled = defaultMask;
            for (var e : parameters.entrySet()) {
                int i = inputRegisterMap.get(e.getKey());
                if (i >= 0) {
                    sink[i] = e.getValue();
                    filled |= 1L << i;
                }
            }
            rules.fill(sink, context, filled);
        }

        @Override
        void fillRegisters(Object[] sink, Context context, long prefilled) {
            GeneratedRules rules = program.rules;
            if (rules == null) {
                fallback.fillRegisters(sink, context, prefilled);
                return;
            }
            rules.fill(sink, context, defaultMask | prefilled);
        }
    }

    // Fast implementation for < 64 registers using single long bitmasks.
    private static final class FastRegisterFiller extends RegisterFiller {
        private final long requiredMask;
        private final long defaultMask;

        FastRegisterFiller(
                RegisterDefinition[] registerDefinitions,
                int[] builtinIndices,
                int[] hardRequiredIndices,
                NameIndex inputRegisterMap,
                Map<String, Function<Context, Object>> builtinProviders,
                Object[] registerTemplate
        ) {
            super(registerDefinitions, inputRegisterMap, builtinProviders, builtinIndices, registerTemplate);
            this.requiredMask = makeMask(hardRequiredIndices);
            this.defaultMask = makeDefaultMask(registerTemplate);
        }

        private static long makeMask(int[] indices) {
            long mask = 0L;
            for (int i : indices) {
                mask |= 1L << i;
            }
            return mask;
        }

        private static long makeDefaultMask(Object[] registerTemplate) {
            long mask = 0L;
            for (int i = 0; i < registerTemplate.length && i < 64; i++) {
                if (registerTemplate[i] != null) {
                    mask |= 1L << i;
                }
            }
            return mask;
        }

        @Override
        void fillRegisters(Object[] sink, Context context, Map<String, Object> parameters) {
            System.arraycopy(registerTemplate, 0, sink, 0, registerTemplate.length);
            long filled = defaultMask;
            for (var e : parameters.entrySet()) {
                int i = inputRegisterMap.get(e.getKey());
                if (i >= 0) {
                    sink[i] = e.getValue();
                    filled |= 1L << i;
                }
            }
            fillBuiltinsAndValidate(sink, context, filled);
        }

        @Override
        void fillRegisters(Object[] sink, Context context, long prefilled) {
            fillBuiltinsAndValidate(sink, context, defaultMask | prefilled);
        }

        private void fillBuiltinsAndValidate(Object[] sink, Context context, long filled) {

            // Apply key-based builtins
            for (int j = 0; j < keyBuiltinIndices.length; j++) {
                int regIdx = keyBuiltinIndices[j];
                if ((filled & (1L << regIdx)) == 0) {
                    Object result = context.get(keyBuiltins[j]);
                    if (result != null) {
                        sink[regIdx] = result;
                        filled |= 1L << regIdx;
                    } else if (keyDefaults[j] != null) {
                        sink[regIdx] = keyDefaults[j];
                        filled |= 1L << regIdx;
                    }
                }
            }

            // Apply provider-based builtins
            for (int j = 0; j < providerBuiltinIndices.length; j++) {
                int regIdx = providerBuiltinIndices[j];
                if ((filled & (1L << regIdx)) == 0) {
                    Object result = providerBuiltins[j].apply(context);
                    if (result != null) {
                        sink[regIdx] = result;
                        filled |= 1L << regIdx;
                    } else if (providerDefaults[j] != null) {
                        sink[regIdx] = providerDefaults[j];
                        filled |= 1L << regIdx;
                    }
                }
            }

            // Validate required parameters
            long missingRequired = requiredMask & ~filled;
            if (missingRequired != 0) {
                int i = Long.numberOfTrailingZeros(missingRequired);
                throw new RulesEvaluationError("Missing required parameter: " + registerDefinitions[i].name());
            }
        }
    }

    private static final class LargeRegisterFiller extends RegisterFiller {
        private final int[] hardRequiredIndices;
        private final boolean[] hasDefault;

        LargeRegisterFiller(
                RegisterDefinition[] registerDefinitions,
                int[] builtinIndices,
                int[] hardRequiredIndices,
                NameIndex inputRegisterMap,
                Map<String, Function<Context, Object>> builtinProviders,
                Object[] registerTemplate
        ) {
            super(registerDefinitions, inputRegisterMap, builtinProviders, builtinIndices, registerTemplate);
            this.hardRequiredIndices = hardRequiredIndices;

            // Precompute what registers have defaults
            this.hasDefault = new boolean[registerTemplate.length];
            for (int i = 0; i < registerTemplate.length; i++) {
                hasDefault[i] = registerTemplate[i] != null;
            }
        }

        @Override
        void fillRegisters(Object[] sink, Context context, Map<String, Object> parameters) {
            // Copy template to set up defaults and clear old state
            System.arraycopy(registerTemplate, 0, sink, 0, registerTemplate.length);

            // Track what's been filled
            boolean[] filled = Arrays.copyOf(hasDefault, hasDefault.length);

            // Apply parameters (overrides defaults and will override builtins)
            for (var e : parameters.entrySet()) {
                int i = inputRegisterMap.get(e.getKey());
                if (i >= 0) {
                    sink[i] = e.getValue();
                    filled[i] = true;
                }
            }
            fillBuiltinsAndValidate(sink, context, filled);
        }

        @Override
        void fillRegisters(Object[] sink, Context context, long prefilled) {
            // Convert bitmask to boolean array and merge with defaults
            boolean[] filled = Arrays.copyOf(hasDefault, hasDefault.length);
            for (int i = 0; i < filled.length; i++) {
                if ((prefilled & (1L << i)) != 0) {
                    filled[i] = true;
                }
            }
            fillBuiltinsAndValidate(sink, context, filled);
        }

        private void fillBuiltinsAndValidate(Object[] sink, Context context, boolean[] filled) {

            // Fill key-based builtins using dense arrays
            for (int j = 0; j < keyBuiltinIndices.length; j++) {
                int regIdx = keyBuiltinIndices[j];
                if (!filled[regIdx]) {
                    Object result = context.get(keyBuiltins[j]);
                    if (result != null) {
                        sink[regIdx] = result;
                        filled[regIdx] = true;
                    } else if (keyDefaults[j] != null) {
                        sink[regIdx] = keyDefaults[j];
                        filled[regIdx] = true;
                    }
                }
            }

            // Fill provider-based builtins using dense arrays
            for (int j = 0; j < providerBuiltinIndices.length; j++) {
                int regIdx = providerBuiltinIndices[j];
                if (!filled[regIdx]) {
                    Object result = providerBuiltins[j].apply(context);
                    if (result != null) {
                        sink[regIdx] = result;
                        filled[regIdx] = true;
                    } else if (providerDefaults[j] != null) {
                        sink[regIdx] = providerDefaults[j];
                        filled[regIdx] = true;
                    }
                }
            }

            // Validate required parameters
            for (int regIndex : hardRequiredIndices) {
                if (!filled[regIndex]) {
                    var name = registerDefinitions[regIndex].name();
                    throw new RulesEvaluationError("Missing required parameter: " + name);
                }
            }
        }
    }
}
