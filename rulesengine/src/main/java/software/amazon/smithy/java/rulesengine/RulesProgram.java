/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntFunction;
import software.amazon.smithy.rulesengine.logic.bdd.Bdd;
import software.amazon.smithy.rulesengine.logic.bdd.BddNodeConsumer;

/**
 * An executable endpoint rules program: a BDD over conditions and results, plus the registers they read
 * and write.
 *
 * <p>A program is either {@link Bytecode}, loaded from or compiled to the serialized bytecode format, or a
 * program built directly from an {@code endpointBdd} trait ({@link BddTraitProgram}). Both evaluate
 * identically: every condition and result is compiled to an evaluation tree the first time a resolution
 * reaches it, so creating a program does no per-expression work. Run either with a
 * {@link RulesEndpointResolver}.
 *
 * <p>Package-private on purpose: {@link Bytecode} is the only public program type, and its public getters
 * declared here are part of its API. Keeping the base internal leaves room to add program types, such as
 * generated code, without committing to a public shape for them.
 */
abstract sealed class RulesProgram permits Bytecode, BddTraitProgram, GeneratedProgram {

    // Packed condition tests. Low 3 bits of conditionTests[i] pick the test, the rest is its operand.
    static final int TEST_CONDITION = 0; // operand: condition index; evaluate its compiled node
    static final int TEST_IS_SET = 1; // operand: register
    static final int TEST_IS_TRUE = 2; // operand: register
    static final int TEST_IS_FALSE = 3; // operand: register
    static final int TEST_NOT_SET = 4; // operand: register
    static final int TEST_STRING_EQ = 5; // operand: condition index into stringTestRegisters/stringTestValues
    static final int TEST_SUBSTRING = 6; // operand: condition index; the link holds its SubstringTest
    static final int TEST_NOT_SUBSTRING = 7; // operand: as TEST_SUBSTRING, negated
    static final int TEST_BITS = 3;
    static final int TEST_MASK = (1 << TEST_BITS) - 1;

    private final RegisterDefinition[] registerDefinitions;
    private final int[] bddNodes;
    private final int bddRootRef;

    /**
     * Stand-ins a program's {@code smallConditions} may return for a condition that is a substring test,
     * without building it: the test itself is built from {@link #substringCondition} when the walk first
     * reaches the condition.
     */
    static final Expr.SubstringEquals SUBSTRING_TEST = new Expr.SubstringEquals(-1, 0, 0, false, "");
    static final Expr NOT_SUBSTRING_TEST = new Expr.Not(SUBSTRING_TEST);

    /**
     * Each condition's packed test, so the common trivial conditions are evaluated from the BDD link itself
     * with no further lookup.
     */
    final int[] conditionTests;
    final int[] stringTestRegisters;
    final String[] stringTestValues;

    final Object[] registerTemplate;
    final int[] builtinIndices;
    final int[] hardRequiredIndices;
    final NameIndex inputRegisterMap;

    final PropertyPlan.Interner propertyPlanInterner = new PropertyPlan.Interner();

    /**
     * Conditions and results compiled to evaluation trees, filled lazily, where null means "not compiled
     * yet". A resolution walks one path through the BDD and returns one result (for S3, roughly 15 to 30
     * conditions and 1 of hundreds of results), so compiling eagerly would mostly be wasted.
     *
     * <p>Entries are published by a plain array write and may be computed twice under a race. That is safe:
     * every field of every {@link CompiledNode} is final and nothing reachable from one is mutated after
     * construction, so the final-field semantics guarantee a reader sees a fully built tree even through a
     * data race, and racing threads build equivalent trees.
     */
    private final CompiledNode[] compiledConditions;
    private final CompiledNode[] compiledResults;

    private volatile Bdd bdd;

    /**
     * @param registerDefinitions the register layout.
     * @param bddNodes BDD nodes, three ints per node: condition index, high reference, low reference.
     * @param bddRootRef reference to the root node.
     * @param conditionCount number of conditions.
     * @param resultCount number of results.
     * @param smallConditions returns a condition's expression if it is cheap to produce, else null; used to
     *                        find the conditions the evaluator can test inline.
     */
    RulesProgram(
            RegisterDefinition[] registerDefinitions,
            int[] bddNodes,
            int bddRootRef,
            int conditionCount,
            int resultCount,
            IntFunction<Expr> smallConditions
    ) {
        if (bddNodes.length % 3 != 0) {
            throw new IllegalArgumentException("BDD nodes length must be multiple of 3, got: " + bddNodes.length);
        }
        this.registerDefinitions = Objects.requireNonNull(registerDefinitions);
        this.bddNodes = bddNodes;
        this.bddRootRef = bddRootRef;
        this.registerTemplate = createRegisterTemplate(registerDefinitions);
        this.builtinIndices = findBuiltinIndices(registerDefinitions);
        this.hardRequiredIndices = findRequiredIndicesWithoutDefaultsOrBuiltins(registerDefinitions);
        this.inputRegisterMap = createInputRegisterMap(registerDefinitions);
        this.compiledConditions = new CompiledNode[conditionCount];
        this.compiledResults = new CompiledNode[resultCount];

        this.conditionTests = new int[conditionCount];
        this.stringTestRegisters = new int[conditionCount];
        this.stringTestValues = new String[conditionCount];
        for (int i = 0; i < conditionCount; i++) {
            conditionTests[i] = packTest(i, smallConditions.apply(i));
        }
    }

    /** Picks how the evaluator tests a condition; anything but a lone register test runs its node. */
    private int packTest(int conditionIndex, Expr condition) {
        return switch (condition) {
            case Expr.RegIsSet r -> pack(TEST_IS_SET, r.register());
            case Expr.RegIsTrue r -> pack(TEST_IS_TRUE, r.register());
            case Expr.RegIsFalse r -> pack(TEST_IS_FALSE, r.register());
            case Expr.RegNotSet r -> pack(TEST_NOT_SET, r.register());
            case Expr.StringEqualsRegConst s -> {
                stringTestRegisters[conditionIndex] = s.register();
                stringTestValues[conditionIndex] = s.expected();
                yield pack(TEST_STRING_EQ, conditionIndex);
            }
            case Expr.SubstringEquals s when SubstringTest.inlinable(s) -> pack(TEST_SUBSTRING, conditionIndex);
            case Expr.Not(Expr.SubstringEquals s) when SubstringTest.inlinable(s) ->
                pack(TEST_NOT_SUBSTRING, conditionIndex);
            case null, default -> pack(TEST_CONDITION, conditionIndex);
        };
    }

    /**
     * Builds the inline test of a condition packed as {@link #TEST_SUBSTRING} or {@link #TEST_NOT_SUBSTRING}.
     * The negation is in the packed test, not the result.
     */
    private SubstringTest substringTest(int conditionIndex) {
        Expr condition = substringCondition(conditionIndex);
        var test = condition instanceof Expr.Not(Expr.SubstringEquals s) ? s : (Expr.SubstringEquals) condition;
        return new SubstringTest(test.register(), test.start(), test.end(), test.reverse(), test.expected());
    }

    private static int pack(int test, int operand) {
        return (operand << TEST_BITS) | test;
    }

    /**
     * Builds the evaluation tree for a condition.
     *
     * @param conditionIndex the condition index.
     * @return the node, never null.
     * @throws RulesEvaluationError if the condition cannot be compiled.
     */
    abstract CompiledNode compileCondition(int conditionIndex);

    /**
     * Gets the expression of a condition packed as a substring test: a {@link Expr.SubstringEquals}, or the
     * negation of one.
     *
     * @param conditionIndex the condition index.
     * @return the expression.
     */
    abstract Expr substringCondition(int conditionIndex);

    /**
     * Builds the evaluation tree for a result.
     *
     * @param resultIndex the result index.
     * @return the node, never null.
     * @throws RulesEvaluationError if the result cannot be compiled.
     */
    abstract CompiledNode compileResult(int resultIndex);

    /**
     * Gets the evaluation tree for a condition, compiling it on first use.
     *
     * @param conditionIndex the condition index.
     * @return the node, never null.
     */
    final CompiledNode conditionNode(int conditionIndex) {
        CompiledNode node = compiledConditions[conditionIndex];
        return node != null ? node : (compiledConditions[conditionIndex] = compileCondition(conditionIndex));
    }

    // The BDD as linked objects for the walk, created as edges are first followed: two links per node (plain
    // and complemented) and one per result, plus one for no match. Written without locking: a racing thread
    // may create a duplicate link, which is equal to the one it replaces, and links publish safely through
    // their final fields.
    private BddLink[] nodeLinks;
    private BddLink[] resultLinks;
    private BddLink rootLink;

    final BddLink rootLink() {
        BddLink root = rootLink;
        return root != null ? root : (rootLink = link(bddRootRef));
    }

    /** Creates the link an edge of {@code from} leads to and remembers it on {@code from}. */
    final BddLink follow(BddLink from, boolean high) {
        if (high) {
            return from.high = link(from.highRef);
        }
        return from.low = link(from.lowRef);
    }

    private BddLink link(int ref) {
        if (Bdd.isNodeReference(ref)) {
            BddLink[] links = nodeLinks;
            if (links == null) {
                links = nodeLinks = new BddLink[bddNodes.length / 3 * 2];
            }
            int node = ref > 0 ? ref - 1 : -ref - 1;
            int slot = node * 2 + (ref < 0 ? 1 : 0);
            BddLink link = links[slot];
            if (link == null) {
                int base = node * 3;
                int conditionIndex = bddNodes[base];
                int packed = conditionTests[conditionIndex];
                int kind = packed & TEST_MASK;
                CompiledNode condition = kind == TEST_CONDITION ? conditionNode(conditionIndex) : null;
                SubstringTest substring = kind == TEST_SUBSTRING || kind == TEST_NOT_SUBSTRING
                        ? substringTest(conditionIndex)
                        : null;
                int high = bddNodes[base + 1];
                int low = bddNodes[base + 2];
                link = links[slot] = ref < 0
                        ? BddLink.node(packed, condition, substring, low, high)
                        : BddLink.node(packed, condition, substring, high, low);
            }
            return link;
        }
        int result = Bdd.isTerminal(ref) ? -1 : ref - Bdd.RESULT_OFFSET;
        BddLink[] links = resultLinks;
        if (links == null) {
            links = resultLinks = new BddLink[compiledResults.length + 1];
        }
        BddLink link = links[result + 1];
        return link != null ? link : (links[result + 1] = BddLink.terminal(result));
    }

    /**
     * Gets the evaluation tree for a result, compiling it on first use.
     *
     * @param resultIndex the result index.
     * @return the node, never null.
     */
    final CompiledNode resultNode(int resultIndex) {
        CompiledNode node = compiledResults[resultIndex];
        return node != null ? node : (compiledResults[resultIndex] = compileResult(resultIndex));
    }

    /** The endpoint node whose property and header plans build a result's endpoint. */
    CompiledNode endpointNode(int resultIndex) {
        return resultNode(resultIndex);
    }

    /**
     * Counts the conditions and results compiled to evaluation trees <em>so far</em>; this grows as
     * resolutions exercise the program.
     */
    final int getCompiledNodeCount() {
        return countCompiled(compiledConditions) + countCompiled(compiledResults);
    }

    private static int countCompiled(CompiledNode[] nodes) {
        int count = 0;
        for (CompiledNode node : nodes) {
            if (node != null) {
                count++;
            }
        }
        return count;
    }

    /**
     * Get the number of conditions.
     *
     * @return the count of conditions.
     */
    public final int getConditionCount() {
        return compiledConditions.length;
    }

    /**
     * Get the number of results.
     *
     * @return the result count.
     */
    public final int getResultCount() {
        return compiledResults.length;
    }

    /**
     * Get the register definitions (both input parameters and temp registers).
     *
     * @return the register definitions.
     */
    public final RegisterDefinition[] getRegisterDefinitions() {
        return registerDefinitions;
    }

    /**
     * Get the BDD nodes array.
     *
     * @return the BDD nodes as a flat array where each node occupies 3 consecutive positions: condition
     *     index, high reference, and low reference.
     */
    public final int[] getBddNodes() {
        return bddNodes;
    }

    /**
     * Gets the number of BDD nodes.
     *
     * @return the node count
     */
    public final int getBddNodeCount() {
        return bddNodes.length / 3;
    }

    /**
     * Get the BDD root reference.
     *
     * @return the root reference for BDD evaluation
     */
    public final int getBddRootRef() {
        return bddRootRef;
    }

    /**
     * Gets the BDD representation of this program.
     *
     * @return the BDD representation
     */
    public final Bdd getBdd() {
        Bdd result = bdd;
        if (result == null) {
            result = new Bdd(bddRootRef, getConditionCount(), getResultCount(), getBddNodeCount(), this::nodes);
            bdd = result;
        }
        return result;
    }

    private void nodes(BddNodeConsumer consumer) {
        for (int base = 0; base < bddNodes.length; base += 3) {
            consumer.accept(bddNodes[base], bddNodes[base + 1], bddNodes[base + 2]);
        }
    }

    /**
     * Describes a single condition in human-readable form, e.g. for tracing a {@code conditionId} reported
     * to a {@link BddTraceSink}.
     *
     * @param conditionId index of the condition, in {@code [0, getConditionCount())}.
     * @return the description.
     * @throws IndexOutOfBoundsException if {@code conditionId} is out of range.
     */
    public abstract String describeCondition(int conditionId);

    /**
     * Describes a single result in human-readable form, e.g. for tracing a {@code resultId} reported to a
     * {@link BddTraceSink}.
     *
     * @param resultId index of the result, in {@code [0, getResultCount())}.
     * @return the description.
     * @throws IndexOutOfBoundsException if {@code resultId} is out of range.
     */
    public abstract String describeResult(int resultId);

    final Object[] getRegisterTemplate() {
        return registerTemplate;
    }

    final int[] getBuiltinIndices() {
        return builtinIndices;
    }

    final int[] getHardRequiredIndices() {
        return hardRequiredIndices;
    }

    final NameIndex getInputRegisterMap() {
        return inputRegisterMap;
    }

    /**
     * Name-to-index map for <em>all</em> named registers, including temps (variables assigned during
     * evaluation, e.g. {@code partitionResult}). Unlike {@link #getInputRegisterMap}, which is limited to
     * declared input parameters for register filling, this is for inspecting the full variable set (e.g. a
     * trace's variable view). Built on demand; not used on the resolution hot path.
     */
    final Map<String, Integer> getRegisterNameMap() {
        Map<String, Integer> map = new HashMap<>(registerDefinitions.length);
        for (int i = 0; i < registerDefinitions.length; i++) {
            map.put(registerDefinitions[i].name(), i);
        }
        return map;
    }

    private static NameIndex createInputRegisterMap(RegisterDefinition[] definitions) {
        int inputs = 0;
        for (RegisterDefinition definition : definitions) {
            if (!definition.temp()) {
                inputs++;
            }
        }
        NameIndex index = new NameIndex(inputs);
        for (int i = 0; i < definitions.length; i++) {
            if (!definitions[i].temp()) {
                index.putIfAbsent(definitions[i].name(), i);
            }
        }
        return index;
    }

    static Object[] createRegisterTemplate(RegisterDefinition[] definitions) {
        Object[] template = new Object[definitions.length];
        for (int i = 0; i < definitions.length; i++) {
            // Only pre-fill defaults if there's no builtin; if there's a builtin, it's handled as a fallback
            if (definitions[i].builtin() == null) {
                template[i] = definitions[i].defaultValue();
            }
        }
        return template;
    }

    static int[] findBuiltinIndices(RegisterDefinition[] definitions) {
        // Track all registers with builtins, regardless of defaults.
        int[] indices = new int[definitions.length];
        int count = 0;
        for (int i = 0; i < definitions.length; i++) {
            if (definitions[i].builtin() != null) {
                indices[count++] = i;
            }
        }
        return Arrays.copyOf(indices, count);
    }

    static int[] findRequiredIndicesWithoutDefaultsOrBuiltins(RegisterDefinition[] definitions) {
        // Only track if truly required (no default, no builtin, not temp).
        int[] indices = new int[definitions.length];
        int count = 0;
        for (int i = 0; i < definitions.length; i++) {
            RegisterDefinition def = definitions[i];
            if (def.required() && def.defaultValue() == null && def.builtin() == null && !def.temp()) {
                indices[count++] = i;
            }
        }
        return Arrays.copyOf(indices, count);
    }

    /**
     * Copies a BDD's nodes into the flat layout programs use: three ints per node, the condition index and
     * then the high and low references.
     *
     * @param bdd the BDD.
     * @return the nodes.
     */
    static int[] bddNodes(Bdd bdd) {
        int[] nodes = new int[bdd.getNodeCount() * 3];
        bdd.getNodes(new BddNodeConsumer() {
            private int index = 0;

            @Override
            public void accept(int var, int high, int low) {
                nodes[index++] = var;
                nodes[index++] = high;
                nodes[index++] = low;
            }
        });
        return nodes;
    }
}
