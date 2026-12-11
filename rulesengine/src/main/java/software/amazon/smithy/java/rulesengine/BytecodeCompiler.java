/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import java.util.Map;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.rulesengine.logic.bdd.Bdd;
import software.amazon.smithy.rulesengine.traits.EndpointBddTrait;

/**
 * Compiles an {@code endpointBdd} trait to {@link Bytecode}: {@link ExprCompiler} compiles each condition and
 * result, and {@link BytecodeEncoder} serializes it.
 */
final class BytecodeCompiler {

    private final EndpointBddTrait bdd;
    private final Map<String, RulesFunction> functions;
    private final Map<String, Context.Key<?>> builtinKeys;

    BytecodeCompiler(
            EndpointBddTrait bdd,
            Map<String, RulesFunction> functions,
            Map<String, Context.Key<?>> builtinKeys
    ) {
        this.bdd = bdd;
        this.functions = functions;
        this.builtinKeys = builtinKeys;
    }

    Bytecode compile() {
        var compiler = new ExprCompiler(bdd, functions, builtinKeys);
        var writer = new BytecodeWriter();
        var encoder = new BytecodeEncoder(writer);
        for (int i = 0; i < compiler.conditionCount(); i++) {
            encoder.condition(compiler.condition(i));
        }
        for (int i = 0; i < compiler.resultCount(); i++) {
            encoder.result(compiler.result(i));
        }

        Bdd bddData = bdd.getBdd();
        return writer.build(compiler.registerDefinitions(),
                encoder.functions(),
                RulesProgram.bddNodes(bddData),
                bddData.getRootRef());
    }
}
