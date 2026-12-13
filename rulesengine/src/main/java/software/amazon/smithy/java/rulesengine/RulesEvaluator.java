/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.IntFunction;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.endpoints.Endpoint;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.rulesengine.logic.ConditionEvaluator;
import software.amazon.smithy.rulesengine.logic.bdd.Bdd;

/**
 * Walks a program's BDD and evaluates the one condition path and one result it reaches.
 *
 * <p>Holds the per-resolution state — registers, operand scratch, the URI hot-slot cache — that the
 * shared, immutable {@link CompiledNode} trees read through. One evaluator is used by one thread at a
 * time; {@link RulesEndpointResolver} pools them.
 */
final class RulesEvaluator implements ConditionEvaluator {

    final ContextProvider.RegisterSink registerSink;

    private final RulesProgram program;
    // Package-private so the CompiledNode trees can reach the per-resolution state they need. The trees
    // are shared across evaluators and threads, so they hold no mutable state of their own.
    final Object[] registers;
    // Reused, zero-allocation live view over named registers, handed to a trace sink (one per evaluator).
    private final RegisterView registerView;
    final EndpointFactory endpointFactory;
    int resultIndex = -1;
    Object[] stack = new Object[64]; // 64 is more than enough for virtual any ruleset
    int stackPosition = 0;
    private char[] charBuffer = new char[128];
    final UriFactory uriFactory = new UriFactory();
    private final RegisterFiller registerFiller;
    Context context;
    // Hot slot for CompiledNode.BuildUriTemplate, keyed on the values rather than on an assembled
    // host and path, so a hit skips assembly instead of requiring it first.
    Object templateUriNode;
    String[] templateUriValues;
    SmithyUri templateUri;
    final IntFunction<char[]> templateUriBufferProvider = new CharBufferProvider(this);

    int templateUriCacheMisses;
    int templateUriCacheSkip;
    // The last value at each host placeholder position that passed CompiledNode.BuildUriTemplate's check.
    final Object[] checkedHostValues = new Object[8];
    // Hot-slot cache for BUILD_URI
    String cachedUriHost;
    String cachedUriPath;
    SmithyUri cachedUri;

    RulesEvaluator(RulesProgram program, RulesExtension[] extensions, RegisterFiller registerFiller) {
        this(program, registerFiller, new EndpointFactory(program, extensions));
    }

    RulesEvaluator(RulesProgram program, RegisterFiller registerFiller, EndpointFactory endpointFactory) {
        this.program = program;
        this.endpointFactory = endpointFactory;
        this.registers = new Object[program.getRegisterDefinitions().length];
        this.registerView = new RegisterView(registers, program.getRegisterNameMap());
        this.registerFiller = registerFiller;
        this.registerSink = new ContextProvider.RegisterSink(registers, program.inputRegisterMap);
    }

    /**
     * Readies the evaluator for a resolution, clearing per-resolution state and applying register
     * defaults, so that the operation binding can write parameters straight into {@link #registerSink}.
     *
     * <p>Always paired with {@link #finishRegisters}, which fills the builtins the binding did not supply
     * and validates that every required parameter arrived.
     *
     * @param context context the resolution reads builtins from.
     */
    void prepareRegisters(Context context) {
        this.context = context;
        this.stackPosition = 0;
        // Copy template to set defaults and clear old state
        System.arraycopy(registerFiller.registerTemplate, 0, registers, 0, registers.length);
        registerSink.reset();
    }

    /**
     * Completes the register setup {@link #prepareRegisters} began, filling any builtin the operation
     * binding did not supply and rejecting a resolution missing a required parameter.
     *
     * @param context context the resolution reads builtins from.
     * @throws RulesEvaluationError if a required parameter was not supplied.
     */
    void finishRegisters(Context context) {
        registerFiller.fillRegisters(registers, context, registerSink.filled);
    }

    @Override
    public boolean test(int conditionIndex) {
        // Reset stack position for fresh evaluation
        stackPosition = 0;
        try {
            return program.conditionNode(conditionIndex).test(this);
        } catch (ArrayIndexOutOfBoundsException | ClassCastException | NullPointerException e) {
            throw new RulesEvaluationError("Rules evaluation error: " + e.getMessage(), -1);
        }
    }

    /**
     * Walks the BDD from the root to a result by following {@link BddLink}s, which the program creates the
     * first time each edge is taken. Trivial conditions are tested straight from the packed node test (see
     * {@link RulesProgram#conditionTests}); the rest run the compiled condition the link holds.
     */
    Endpoint evaluateBdd() {
        RulesProgram program = this.program;
        if (program instanceof GeneratedProgram generated) {
            GeneratedRules rules = generated.rules;
            if (rules != null) {
                stackPosition = 0;
                try {
                    return rules.evaluate(this);
                } catch (ArrayIndexOutOfBoundsException | ClassCastException | NullPointerException e) {
                    throw new RulesEvaluationError("Rules evaluation error: " + e.getMessage(), -1);
                }
            }
            generated.resolvedOnTree();
        }
        BddLink link = program.rootLink();
        Object[] regs = this.registers;
        int packed;

        while ((packed = link.packed) != BddLink.TERMINAL) {
            if (test(packed, link, regs)) {
                BddLink next = link.high;
                link = next != null ? next : program.follow(link, true);
            } else {
                BddLink next = link.low;
                link = next != null ? next : program.follow(link, false);
            }
        }

        return resolveResult(link.result);
    }

    /** Evaluates the packed test of a link, running its compiled condition when the test is not inline. */
    private boolean test(int packed, BddLink link, Object[] regs) {
        int operand = packed >>> RulesProgram.TEST_BITS;
        return switch (packed & RulesProgram.TEST_MASK) {
            case RulesProgram.TEST_IS_SET -> regs[operand] != null;
            case RulesProgram.TEST_IS_TRUE -> regs[operand] == Boolean.TRUE;
            case RulesProgram.TEST_IS_FALSE -> regs[operand] == Boolean.FALSE;
            case RulesProgram.TEST_NOT_SET -> regs[operand] == null;
            case RulesProgram.TEST_STRING_EQ ->
                program.stringTestValues[operand].equals(regs[program.stringTestRegisters[operand]]);
            case RulesProgram.TEST_SUBSTRING -> link.substring.test(regs);
            case RulesProgram.TEST_NOT_SUBSTRING -> !link.substring.test(regs);
            default -> testCondition(link.condition);
        };
    }

    private boolean testCondition(CompiledNode condition) {
        stackPosition = 0;
        try {
            return condition.test(this);
        } catch (ArrayIndexOutOfBoundsException | ClassCastException | NullPointerException e) {
            throw new RulesEvaluationError("Rules evaluation error: " + e.getMessage(), -1);
        }
    }

    /**
     * Traced twin of {@link #evaluateBdd()}, differing only by the {@link BddTrace#node} and
     * {@link BddTrace#result} callbacks. It is a separate method, rather than a flag in the fast loop, so the
     * hot path carries no per-node trace branch; it falls back to {@link #evaluateBdd()} if the sink declines
     * to trace.
     */
    Endpoint evaluateBddTraced(BddTraceSink sink) {
        // Only bytecode programs are traced: BddTraceSink is public API, and other program types are not.
        BddTrace trace = program instanceof Bytecode bytecode ? sink.begin(bytecode, registerView) : null;
        if (trace == null) {
            return evaluateBdd();
        }

        int ref = program.getBddRootRef();
        int[] nodes = program.getBddNodes();
        int[] tests = program.conditionTests;
        Object[] regs = this.registers;

        while (isNodeReference(ref)) {
            int base = (ref > 0 ? ref - 1 : -ref - 1) * 3;
            int condition = nodes[base];
            boolean result = test(tests[condition], regs);
            boolean branch = result ^ (ref < 0);
            trace.node(ref, condition, result, branch);
            ref = branch ? nodes[base + 1] : nodes[base + 2];
        }

        if (Bdd.isTerminal(ref)) {
            trace.result(-1, null);
            return null;
        }

        int resultId = ref - Bdd.RESULT_OFFSET;
        Endpoint endpoint = resolveResult(resultId);
        trace.result(resultId, endpoint);
        return endpoint;
    }

    // Bdd.isNodeReference as one unsigned compare: a node is 1 < |ref| < RESULT_OFFSET.
    private static boolean isNodeReference(int ref) {
        return Integer.compareUnsigned(Math.abs(ref) - 2, Bdd.RESULT_OFFSET - 2) < 0;
    }

    /** Evaluates one packed node test. */
    private boolean test(int packed, Object[] regs) {
        int operand = packed >>> RulesProgram.TEST_BITS;
        return switch (packed & RulesProgram.TEST_MASK) {
            case RulesProgram.TEST_IS_SET -> regs[operand] != null;
            case RulesProgram.TEST_IS_TRUE -> regs[operand] == Boolean.TRUE;
            case RulesProgram.TEST_IS_FALSE -> regs[operand] == Boolean.FALSE;
            case RulesProgram.TEST_NOT_SET -> regs[operand] == null;
            case RulesProgram.TEST_STRING_EQ ->
                program.stringTestValues[operand].equals(regs[program.stringTestRegisters[operand]]);
            // Substring tests run their compiled condition here, which is the same test.
            default -> test(operand);
        };
    }

    public Endpoint resolveResult(int resultIndex) {
        if (resultIndex <= -1) {
            return null;
        }
        stackPosition = 0;
        this.resultIndex = resultIndex;
        try {
            return (Endpoint) program.resultNode(resultIndex).eval(this);
        } catch (ArrayIndexOutOfBoundsException | ClassCastException | NullPointerException e) {
            throw new RulesEvaluationError("Rules evaluation error: " + e.getMessage(), -1);
        }
    }

    char[] getCharBuffer(int requiredSize) {
        if (charBuffer.length >= requiredSize) {
            return charBuffer;
        }
        charBuffer = new char[Math.max(requiredSize, charBuffer.length * 2)];
        return charBuffer;
    }

    /** A named class rather than a method reference, which would bootstrap a lambda on first resolution. */
    private static final class CharBufferProvider implements IntFunction<char[]> {
        private final RulesEvaluator evaluator;

        CharBufferProvider(RulesEvaluator evaluator) {
            this.evaluator = evaluator;
        }

        @Override
        public char[] apply(int requiredSize) {
            return evaluator.getCharBuffer(requiredSize);
        }
    }

    /**
     * Live, read-only {@link Map} view over the named (non-temp) registers, handed to a
     * {@link BddTraceSink} without copying. {@code get(name)} is an O(1) index into the register array;
     * the view instance is reused, so nothing is allocated per resolution. Unmapped names and null
     * registers read as not-present, matching the original snapshot's non-null-entries semantics.
     */
    private static final class RegisterView extends AbstractMap<String, Object> {
        private final Object[] registers;
        private final Map<String, Integer> nameToIndex;
        private Set<Entry<String, Object>> entrySet;

        RegisterView(Object[] registers, Map<String, Integer> nameToIndex) {
            this.registers = registers;
            this.nameToIndex = nameToIndex;
        }

        @Override
        public Object get(Object key) {
            Integer idx = nameToIndex.get(key);
            return idx == null ? null : registers[idx];
        }

        @Override
        public boolean containsKey(Object key) {
            Integer idx = nameToIndex.get(key);
            return idx != null && registers[idx] != null;
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            Set<Entry<String, Object>> es = entrySet;
            if (es == null) {
                es = entrySet = new AbstractSet<>() {
                    @Override
                    public Iterator<Entry<String, Object>> iterator() {
                        return new Iterator<>() {
                            private final Iterator<Map.Entry<String, Integer>> it = nameToIndex.entrySet().iterator();
                            private Entry<String, Object> next;

                            @Override
                            public boolean hasNext() {
                                while (next == null && it.hasNext()) {
                                    var e = it.next();
                                    Object value = registers[e.getValue()];
                                    if (value != null) {
                                        next = new SimpleImmutableEntry<>(e.getKey(), value);
                                    }
                                }
                                return next != null;
                            }

                            @Override
                            public Entry<String, Object> next() {
                                if (!hasNext()) {
                                    throw new NoSuchElementException();
                                }
                                var result = next;
                                next = null;
                                return result;
                            }
                        };
                    }

                    @Override
                    public int size() {
                        int count = 0;
                        for (int idx : nameToIndex.values()) {
                            if (registers[idx] != null) {
                                count++;
                            }
                        }
                        return count;
                    }
                };
            }
            return es;
        }
    }
}
