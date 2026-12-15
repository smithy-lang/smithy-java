/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.rulesengine.language.EndpointRuleSet;
import software.amazon.smithy.rulesengine.language.evaluation.type.Type;
import software.amazon.smithy.rulesengine.language.evaluation.value.Value;
import software.amazon.smithy.rulesengine.language.syntax.Identifier;
import software.amazon.smithy.rulesengine.language.syntax.ToExpression;
import software.amazon.smithy.rulesengine.language.syntax.expressions.Expression;
import software.amazon.smithy.rulesengine.language.syntax.expressions.ExpressionVisitor;
import software.amazon.smithy.rulesengine.language.syntax.expressions.functions.FunctionDefinition;
import software.amazon.smithy.rulesengine.language.syntax.expressions.functions.FunctionNode;
import software.amazon.smithy.rulesengine.language.syntax.expressions.functions.LibraryFunction;
import software.amazon.smithy.rulesengine.language.syntax.parameters.Parameter;
import software.amazon.smithy.rulesengine.language.syntax.parameters.ParameterType;
import software.amazon.smithy.rulesengine.language.syntax.parameters.Parameters;
import software.amazon.smithy.rulesengine.language.syntax.rule.Condition;
import software.amazon.smithy.rulesengine.language.syntax.rule.NoMatchRule;
import software.amazon.smithy.rulesengine.logic.bdd.Bdd;
import software.amazon.smithy.rulesengine.logic.cfg.Cfg;
import software.amazon.smithy.rulesengine.traits.EndpointBddTrait;
import software.amazon.smithy.utils.IoUtils;

/**
 * Checks that a program created from a BDD trait is the same program its bytecode decodes to, and that
 * bytecode is a lossless serialization of {@link Expr}.
 */
class BddTraitProgramTest {

    private static final String[] RULESETS = {"example-complex-ruleset.json",
            "minimal-ruleset.json",
            "substring.json"};

    @ParameterizedTest
    @ValueSource(
            strings = {"example-complex-ruleset.json",
                    "minimal-ruleset.json",
                    "substring.json",
                    "substring-variables.json"})
    void buildsTheSameProgramAsBytecode(String resource) {
        var trait = trait(resource);
        var builder = new RulesEngineBuilder();
        Bytecode bytecode = builder.compile(trait);
        RulesProgram program = builder.createProgram(trait);

        assertArrayEquals(bytecode.getRegisterDefinitions(), program.getRegisterDefinitions(), "register layout");
        assertArrayEquals(bytecode.getBddNodes(), program.getBddNodes(), "BDD nodes");
        assertEquals(bytecode.getBddRootRef(), program.getBddRootRef(), "BDD root");
        assertArrayEquals(bytecode.conditionTests, program.conditionTests, "inline condition tests");
        assertArrayEquals(bytecode.stringTestRegisters, program.stringTestRegisters, "string test registers");
        assertArrayEquals(bytecode.stringTestValues, program.stringTestValues, "string test values");

        assertEquals(0, program.getCompiledNodeCount(), "creating a program must not compile any expression");
        for (int i = 0; i < bytecode.getConditionCount(); i++) {
            int kind = program.conditionTests[i] & RulesProgram.TEST_MASK;
            if (kind == RulesProgram.TEST_SUBSTRING || kind == RulesProgram.TEST_NOT_SUBSTRING) {
                // Built on first use, so check both programs build the same inline test.
                assertEquals(bytecode.substringCondition(i), program.substringCondition(i), "substring " + i);
            }
            assertSameTree("condition " + i, bytecode.conditionNode(i), program.conditionNode(i));
        }
        for (int i = 0; i < bytecode.getResultCount(); i++) {
            assertSameTree("result " + i, bytecode.resultNode(i), program.resultNode(i));
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"example-complex-ruleset.json",
                    "minimal-ruleset.json",
                    "substring.json",
                    "substring-variables.json"})
    void bytecodeRoundTripsEveryExpression(String resource) {
        var trait = trait(resource);
        var functions = Map.<String, RulesFunction>of();
        var compiler = new ExprCompiler(trait, functions, Map.of());
        var writer = new BytecodeWriter();
        var encoder = new BytecodeEncoder(writer);
        List<Expr> expected = new ArrayList<>();
        for (int i = 0; i < compiler.conditionCount(); i++) {
            expected.add(compiler.condition(i));
            encoder.condition(expected.getLast());
        }
        for (int i = 0; i < compiler.resultCount(); i++) {
            expected.add(compiler.result(i));
            encoder.result(expected.getLast());
        }
        var bytecode = writer.build(compiler.registerDefinitions(),
                encoder.functions(),
                RulesProgram.bddNodes(trait.getBdd()),
                trait.getBdd().getRootRef());

        var decoder = new BytecodeDecoder(bytecode.getBytecode(), bytecode.getConstantPool(), bytecode.getFunctions());
        for (int i = 0; i < compiler.conditionCount(); i++) {
            assertSameTree("condition " + i,
                    normalize(expected.get(i)),
                    normalize(decoder.decode(bytecode.getConditionStartOffset(i))));
        }
        for (int i = 0; i < compiler.resultCount(); i++) {
            assertSameTree("result " + i,
                    normalize(expected.get(compiler.conditionCount() + i)),
                    normalize(decoder.decode(bytecode.getResultOffset(i))));
        }
    }

    @Test
    void decodesOnlySmallConditionsUpFront() {
        var trait = trait(RULESETS[0]);
        var bytecode = new RulesEngineBuilder().compile(trait);
        var decoder = new BytecodeDecoder(bytecode.getBytecode(), bytecode.getConstantPool(), bytecode.getFunctions());
        for (int i = 0; i < bytecode.getConditionCount(); i++) {
            int start = bytecode.getConditionStartOffset(i);
            var small = decoder.decodeWithin(start, 3);
            if (small != null) {
                assertSameTree("condition " + i, decoder.decode(start), small);
            }
        }
        // A bound that cuts a condition short must not yield its prefix.
        int longest = 0;
        int longestLength = 0;
        for (int i = 0; i + 1 < bytecode.getConditionCount(); i++) {
            int length = bytecode.getConditionStartOffset(i + 1) - bytecode.getConditionStartOffset(i);
            if (length > longestLength) {
                longest = i;
                longestLength = length;
            }
        }
        assertNull(decoder.decodeWithin(bytecode.getConditionStartOffset(longest), longestLength - 1));
        assertSameTree("condition " + longest,
                decoder.decode(bytecode.getConditionStartOffset(longest)),
                decoder.decodeWithin(bytecode.getConditionStartOffset(longest), longestLength));
    }

    @Test
    void createsTraitProgramsWithoutCompiling() {
        var program = new RulesEngineBuilder().createProgram(trait(RULESETS[0]));
        assertInstanceOf(BddTraitProgram.class, program);
        assertEquals(0, program.getCompiledNodeCount());
    }

    @Test
    void unregisteredFunctionFailsWhenFirstCompiled() {
        var definition = new UnregisteredFunction();
        var call = definition.createFunction(FunctionNode.ofExpressions(definition.getId(),
                new ToExpression[] {Expression.getReference(Identifier.of("Region"))}));
        var trait = EndpointBddTrait.builder()
                .parameters(Parameters.builder()
                        .addParameter(
                                Parameter.builder().name("Region").type(ParameterType.STRING).required(true).build())
                        .build())
                .conditions(List.of(Condition.builder().fn(call).build()))
                .results(List.of(NoMatchRule.INSTANCE))
                .bdd(new Bdd(2, 1, 1, 2, nodes -> {
                    nodes.accept(-1, 1, -1);
                    nodes.accept(0, Bdd.RESULT_OFFSET, -1);
                }))
                .build();

        // Creating the program compiles nothing, so the missing function is not noticed yet.
        var program = BddTraitProgram.of(trait, Map.of(), Map.of());
        assertEquals(0, program.getCompiledNodeCount());

        var error = assertThrows(RulesEvaluationError.class, () -> program.conditionNode(0));
        assertTrue(error.getMessage().contains(definition.getId()), error.getMessage());

        // Compiling to bytecode compiles everything, so it fails up front.
        assertThrows(RulesEvaluationError.class, () -> new BytecodeCompiler(trait, Map.of(), Map.of()).compile());
    }

    /** A function the rules language knows but no rules engine extension registers. */
    private static final class UnregisteredFunction implements FunctionDefinition {
        @Override
        public String getId() {
            return "test.unregistered";
        }

        @Override
        public List<Type> getArguments() {
            return List.of(Type.stringType());
        }

        @Override
        public Type getReturnType() {
            return Type.optionalType(Type.stringType());
        }

        @Override
        public Value evaluate(List<Value> arguments) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LibraryFunction createFunction(FunctionNode functionNode) {
            return new LibraryFunction(this, functionNode) {
                @Override
                public <R> R accept(ExpressionVisitor<R> visitor) {
                    return visitor.visitLibraryFunction(getFunctionDefinition(), getArguments());
                }
            };
        }
    }

    private static EndpointBddTrait trait(String resource) {
        var json = IoUtils.readUtf8Resource(BddTraitProgramTest.class, resource);
        return EndpointBddTrait.from(Cfg.from(EndpointRuleSet.fromNode(Node.parse(json))));
    }

    /** Flattens nested coalesces, which bytecode cannot tell apart from one wide coalesce. */
    private static Expr normalize(Expr expr) {
        if (expr instanceof Expr.Coalesce c) {
            List<Expr> options = new ArrayList<>();
            for (Expr option : c.options()) {
                if (normalize(option) instanceof Expr.Coalesce inner && option == c.options()[c.options().length - 1]) {
                    options.addAll(List.of(inner.options()));
                } else {
                    options.add(normalize(option));
                }
            }
            return new Expr.Coalesce(options.toArray(new Expr[0]));
        }
        return expr;
    }

    private static void assertSameTree(String what, Object expected, Object actual) {
        var difference = difference(expected, actual, Collections.newSetFromMap(new IdentityHashMap<>()));
        if (difference != null) {
            fail(what + " differs: " + difference);
        }
    }

    /**
     * Compares two values field by field through this library's own types, and with {@code equals} for
     * everything else, ignoring the bytecode offset an error reports.
     */
    private static String difference(Object a, Object b, Set<Object> seen) {
        if (a == b) {
            return null;
        } else if (a == null || b == null || a.getClass() != b.getClass()) {
            return describe(a) + " vs " + describe(b);
        } else if (a.getClass().isArray()) {
            int length = Array.getLength(a);
            if (length != Array.getLength(b)) {
                return "array length " + length + " vs " + Array.getLength(b);
            }
            for (int i = 0; i < length; i++) {
                var d = difference(Array.get(a, i), Array.get(b, i), seen);
                if (d != null) {
                    return "[" + i + "] " + d;
                }
            }
            return null;
        } else if (!a.getClass().getName().startsWith("software.amazon.smithy.java.")) {
            return Objects.equals(a, b) ? null : describe(a) + " vs " + describe(b);
        } else if (!seen.add(a)) {
            return null;
        }

        for (Class<?> type = a.getClass(); type != Object.class && type != Record.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || isErrorPosition(type, field)) {
                    continue;
                }
                field.setAccessible(true);
                try {
                    var d = difference(field.get(a), field.get(b), seen);
                    if (d != null) {
                        return type.getSimpleName() + "." + field.getName() + ": " + d;
                    }
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        return null;
    }

    private static boolean isErrorPosition(Class<?> type, Field field) {
        return (type == CompiledNode.ReturnError.class || type == Expr.ReturnError.class)
                && field.getName().equals("position");
    }

    private static String describe(Object value) {
        return value == null ? "null" : value.getClass().getSimpleName() + "(" + value + ")";
    }
}
