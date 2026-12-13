/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import java.util.Map;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.rulesengine.traits.EndpointBddTrait;

/**
 * A rules program built directly from an {@code endpointBdd} trait, with no bytecode in between.
 *
 * <p>Creating one does only work that is linear in the program and compiles no expressions: it lays out
 * the registers, copies the BDD, and finds the conditions to test inline by their shape. Each condition and
 * result is compiled from the trait by {@link ExprCompiler} and lowered by {@link ExprLowering} the first
 * time a resolution reaches it, the same steps a {@link Bytecode} program takes after decoding, so both
 * produce the same evaluation trees. One that calls a function that is not available fails then.
 */
final class BddTraitProgram extends RulesProgram {

    private final EndpointBddTrait bdd;
    private final ExprCompiler compiler;

    private BddTraitProgram(EndpointBddTrait bdd, ExprCompiler compiler, Expr[] registerTests) {
        super(compiler.registerDefinitions(),
                RulesProgram.bddNodes(bdd.getBdd()),
                bdd.getBdd().getRootRef(),
                compiler.conditionCount(),
                compiler.resultCount(),
                i -> registerTests[i]);
        this.bdd = bdd;
        this.compiler = compiler;
    }

    /**
     * Creates a program from a BDD trait.
     *
     * @param bdd the trait.
     * @param functions functions available to the rules, by name.
     * @param builtinKeys context keys for builtins, by builtin name.
     * @return the program.
     */
    static BddTraitProgram of(
            EndpointBddTrait bdd,
            Map<String, RulesFunction> functions,
            Map<String, Context.Key<?>> builtinKeys
    ) {
        var compiler = new ExprCompiler(bdd, functions, builtinKeys);
        return new BddTraitProgram(bdd, compiler, compiler.registerTests());
    }

    @Override
    CompiledNode compileCondition(int conditionIndex) {
        try {
            return ExprLowering.lower(compiler.condition(conditionIndex), propertyPlanInterner);
        } catch (RulesEvaluationError e) {
            throw e;
        } catch (RuntimeException e) {
            throw new RulesEvaluationError("Cannot compile condition " + conditionIndex + ": " + e.getMessage(), -1);
        }
    }

    @Override
    Expr substringCondition(int conditionIndex) {
        return compiler.condition(conditionIndex);
    }

    @Override
    CompiledNode compileResult(int resultIndex) {
        try {
            return ExprLowering.lower(compiler.result(resultIndex), propertyPlanInterner);
        } catch (RulesEvaluationError e) {
            throw e;
        } catch (RuntimeException e) {
            throw new RulesEvaluationError("Cannot compile result " + resultIndex + ": " + e.getMessage(), -1);
        }
    }

    @Override
    public String describeCondition(int conditionId) {
        return bdd.getConditions().get(conditionId).toString();
    }

    @Override
    public String describeResult(int resultId) {
        var rule = bdd.getResults().get(resultId);
        return rule == null ? "no match" : rule.toString();
    }

    @Override
    public String toString() {
        return "BddTraitProgram{conditions=" + getConditionCount() + ", results=" + getResultCount()
                + ", nodes=" + getBddNodeCount() + "}";
    }
}
