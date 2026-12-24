/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import software.amazon.smithy.java.context.Context;

/**
 * Endpoint resolver that evaluates a {@link Bytecode} program, which it also exposes.
 */
public final class BytecodeEndpointResolver extends RulesEndpointResolver {

    private final Bytecode bytecode;

    /**
     * Creates a resolver for bytecode.
     *
     * @param bytecode the bytecode to evaluate.
     * @param extensions extensions that extract endpoint properties.
     * @param builtinProviders providers of builtin parameter values, by builtin name.
     */
    public BytecodeEndpointResolver(
            Bytecode bytecode,
            List<RulesExtension> extensions,
            Map<String, Function<Context, Object>> builtinProviders
    ) {
        super(bytecode, extensions, builtinProviders);
        this.bytecode = bytecode;
    }

    /**
     * Gets the bytecode this resolver evaluates.
     *
     * @return the bytecode.
     */
    public Bytecode getBytecode() {
        return bytecode;
    }
}
