/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.rulesengine;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.loader.ModelAssembler;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.shapes.ServiceShape;
import software.amazon.smithy.rulesengine.language.syntax.expressions.Expression;
import software.amazon.smithy.rulesengine.language.syntax.expressions.Reference;
import software.amazon.smithy.rulesengine.language.syntax.expressions.functions.Substring;
import software.amazon.smithy.rulesengine.language.syntax.expressions.literal.Literal;
import software.amazon.smithy.rulesengine.language.syntax.rule.Condition;
import software.amazon.smithy.rulesengine.language.syntax.rule.EndpointRule;
import software.amazon.smithy.rulesengine.language.syntax.rule.ErrorRule;
import software.amazon.smithy.rulesengine.language.syntax.rule.Rule;
import software.amazon.smithy.rulesengine.logic.bdd.Bdd;
import software.amazon.smithy.rulesengine.logic.bdd.BddNodeConsumer;
import software.amazon.smithy.rulesengine.logic.bdd.NodeReversal;
import software.amazon.smithy.rulesengine.logic.bdd.SiftingOptimization;
import software.amazon.smithy.rulesengine.logic.cfg.Cfg;
import software.amazon.smithy.rulesengine.traits.EndpointBddTrait;
import software.amazon.smithy.rulesengine.traits.EndpointRuleSetTrait;

/**
 * Proves, for every AWS model's BDD, the invariant that lets the rules engine skip storing substring
 * variables (see {@code ExprCompiler.LazySubstring}).
 *
 * <p>The engine reads a lazy variable {@code x = substring(s, start, end, reverse)} by recomputing it from
 * {@code s} where it is read, instead of reading a register that {@code x}'s binding condition wrote. Both
 * give the same value when, on every path to a read:
 * <ol>
 *     <li>the binding condition was evaluated. If it was true, the register holds {@code substring(s)};
 *     if false, the register holds null and the range can't be extracted, so the recomputation is null too.
 *     If it was never evaluated, the register would be null but the recomputation might not be: that is the
 *     case this test rules out;</li>
 *     <li>{@code s} held the same value at the binding condition as at the read: {@code s} is an input
 *     that no condition assigns, or is assigned by a condition evaluated before the binding condition on every
 *     path to it, and at most once on any path.</li>
 * </ol>
 *
 * <p>Candidates here are a superset of what the engine makes lazy: every variable assigned once, as
 * {@code substring(ref, start, end, reverse)} with {@code start < end}, from a source assigned at most once.
 * The engine also requires the source not to be lazy itself. Reads are found both by {@link Expression#getReferences()}
 * and by scanning the expression's JSON, so a missed reference in one does not hide a read.
 *
 * <p>The walk follows edges as {@code RulesProgram} does: a complemented reference to a node swaps the node's
 * high and low edges, and the edges it leads to are taken as stored.
 */
@EnabledIfSystemProperty(named = "awsModelsTests", matches = "true")
class LazySubstringDominanceTest {

    private static final AtomicInteger BDDS = new AtomicInteger();
    private static final AtomicInteger VARIABLES = new AtomicInteger();
    private static final AtomicInteger READS = new AtomicInteger();
    private static final AtomicInteger NOT_THROUGH_TRUE_EDGE = new AtomicInteger();

    static Stream<Named<URL>> awsModels() {
        return AwsEndpointRulesetTest.awsModels();
    }

    @AfterAll
    static void summary() {
        System.out.printf("Lazy substring dominance: %d BDDs, %d substring variables, %d reads, "
                + "%d reads reachable with the binder false%n",
                BDDS.get(),
                VARIABLES.get(),
                READS.get(),
                NOT_THROUGH_TRUE_EDGE.get());
        // Guards against a vacuous pass, such as finding no candidates or no reads.
        assertTrue(VARIABLES.get() > 0, "no substring variables found");
        assertTrue(READS.get() > 0, "no reads of substring variables found");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("awsModels")
    void everyReadOfASubstringVariableFollowsItsBinder(URL modelUrl) {
        Model model = Model.assembler()
                .addImport(modelUrl)
                .putProperty(ModelAssembler.ALLOW_UNKNOWN_TRAITS, true)
                .disableValidation()
                .assemble()
                .unwrap();
        for (ServiceShape service : model.getServiceShapes()) {
            // The BDD a model ships, which generated and dynamic clients use as is.
            service.getTrait(EndpointBddTrait.class).ifPresent(bdd -> check(bdd, "endpointBdd trait", true));
            // The BDD built from the ruleset, as codegen builds it when no trait is present.
            service.getTrait(EndpointRuleSetTrait.class).ifPresent(rules -> {
                Cfg cfg = Cfg.from(rules.getEndpointRuleSet());
                EndpointBddTrait bdd = EndpointBddTrait.from(cfg);
                bdd = SiftingOptimization.builder().cfg(cfg).build().apply(bdd);
                check(new NodeReversal().apply(bdd), "built from the ruleset", true);
            });
        }
    }

    /**
     * The check is not vacuous: in S3's BDD, removing any substring variable's binder from the walk, by
     * sending every edge into it straight to its true branch, makes the check fail.
     */
    @Test
    void detectsAReadThatSkipsItsBinder() {
        URL s3 = awsModels().filter(m -> m.getName().equals("s3")).findFirst().orElseThrow().getPayload();
        EndpointBddTrait trait = Model.assembler()
                .addImport(s3)
                .putProperty(ModelAssembler.ALLOW_UNKNOWN_TRAITS, true)
                .disableValidation()
                .assemble()
                .unwrap()
                .getServiceShapes()
                .stream()
                .flatMap(service -> service.getTrait(EndpointBddTrait.class).stream())
                .findFirst()
                .orElseThrow();
        Map<String, Binder> variables = check(trait, "s3", false);
        assertTrue(variables.size() > 1, "S3 has substring variables");
        for (var entry : variables.entrySet()) {
            EndpointBddTrait bypassed = bypass(trait, entry.getValue().condition());
            assertThrows(AssertionError.class,
                    () -> check(bypassed, "s3 without " + entry.getKey() + "'s binder", false),
                    entry.getKey());
        }
    }

    /** Redirects every reference to a node testing {@code condition} to the branch it takes when true. */
    private static EndpointBddTrait bypass(EndpointBddTrait trait, int condition) {
        Bdd bdd = trait.getBdd();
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
        int[] rewritten = nodes.clone();
        for (int i = 0; i < nodes.length; i += 3) {
            rewritten[i + 1] = skip(nodes, nodes[i + 1], condition);
            rewritten[i + 2] = skip(nodes, nodes[i + 2], condition);
        }
        int root = skip(nodes, bdd.getRootRef(), condition);
        Bdd result = new Bdd(root, bdd.getConditionCount(), bdd.getResultCount(), bdd.getNodeCount(), rewritten);
        return trait.toBuilder().bdd(result).build();
    }

    private static int skip(int[] nodes, int ref, int condition) {
        if (Bdd.isNodeReference(ref)) {
            int base = (Math.abs(ref) - 1) * 3;
            if (nodes[base] == condition) {
                // The true branch: high for a plain reference, low for a complemented one.
                return ref > 0 ? nodes[base + 1] : nodes[base + 2];
            }
        }
        return ref;
    }

    private record Binder(int condition, String source) {}

    /**
     * Checks one BDD, and returns its substring variables.
     *
     * @param count whether to add to the totals reported after all models.
     */
    private static Map<String, Binder> check(EndpointBddTrait trait, String which, boolean count) {
        if (count) {
            BDDS.incrementAndGet();
        }
        List<Condition> conditions = trait.getConditions();
        int conditionCount = conditions.size();

        // Assigning conditions per variable, and the substring candidates.
        Map<String, List<Integer>> binders = new HashMap<>();
        for (int i = 0; i < conditionCount; i++) {
            int index = i;
            conditions.get(i)
                    .getResult()
                    .ifPresent(id -> binders.computeIfAbsent(id.toString(), k -> new ArrayList<>()).add(index));
        }
        Map<String, Binder> candidates = new HashMap<>();
        for (int i = 0; i < conditionCount; i++) {
            Condition condition = conditions.get(i);
            if (condition.getResult().isPresent()) {
                String variable = condition.getResult().get().toString();
                String source = substringSource(condition.getFunction());
                if (source != null && binders.get(variable).size() == 1
                        && binders.getOrDefault(source, List.of()).size() <= 1) {
                    candidates.put(variable, new Binder(i, source));
                }
            }
        }
        if (candidates.isEmpty()) {
            return candidates;
        }

        // Must-analysis over the walk: conditions evaluated on every path into each state, and conditions
        // evaluated true on every path. A state is a node seen plainly or complemented; results are separate.
        Bdd bdd = trait.getBdd();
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
        int states = nodes.length / 3 * 2;
        int results = trait.getResults().size();
        BitSet[] evaluated = new BitSet[states];
        BitSet[] wereTrue = new BitSet[states];
        BitSet[] resultEvaluated = new BitSet[results];
        BitSet[] resultTrue = new BitSet[results];
        int[] order = topologicalOrder(nodes, bdd.getRootRef(), states);

        int root = bdd.getRootRef();
        if (Bdd.isNodeReference(root)) {
            evaluated[state(root)] = new BitSet();
            wereTrue[state(root)] = new BitSet();
        }
        for (int s : order) {
            int node = s / 2;
            boolean complemented = (s & 1) == 1;
            int condition = nodes[node * 3];
            int high = complemented ? nodes[node * 3 + 2] : nodes[node * 3 + 1];
            int low = complemented ? nodes[node * 3 + 1] : nodes[node * 3 + 2];
            if (evaluated[s].get(condition)) {
                throw new AssertionError(which + ": condition " + condition + " is evaluated twice on a path");
            }
            BitSet out = (BitSet) evaluated[s].clone();
            out.set(condition);
            BitSet outTrue = (BitSet) wereTrue[s].clone();
            BitSet outFalse = (BitSet) wereTrue[s].clone();
            outTrue.set(condition);
            for (int edge = 0; edge < 2; edge++) {
                int ref = edge == 0 ? high : low;
                BitSet trueSet = edge == 0 ? outTrue : outFalse;
                if (Bdd.isNodeReference(ref)) {
                    meet(evaluated, wereTrue, state(ref), out, trueSet);
                } else if (!Bdd.isTerminal(ref)) {
                    meet(resultEvaluated, resultTrue, ref - Bdd.RESULT_OFFSET, out, trueSet);
                }
            }
        }

        for (var entry : candidates.entrySet()) {
            String variable = entry.getKey();
            Binder binder = entry.getValue();
            if (count) {
                VARIABLES.incrementAndGet();
            }
            List<Integer> sourceBinders = binders.getOrDefault(binder.source(), List.of());

            // The binder sees the same source as later reads: every path to it has already assigned the
            // source, or no condition assigns it.
            for (int s = 0; s < states; s++) {
                if (evaluated[s] != null && nodes[s / 2 * 3] == binder.condition()) {
                    for (int sourceBinder : sourceBinders) {
                        assertTrue(evaluated[s].get(sourceBinder),
                                () -> which + ": " + variable + "'s binder can be reached before its source "
                                        + binder.source() + " is assigned");
                    }
                }
            }

            // Every read is reached only through the binder.
            for (int s = 0; s < states; s++) {
                int condition = nodes[s / 2 * 3];
                if (evaluated[s] != null && condition != binder.condition()
                        && reads(conditions.get(condition), variable)) {
                    checkRead(which, variable, binder, "condition " + condition, evaluated[s], wereTrue[s], count);
                }
            }
            for (int r = 0; r < results; r++) {
                if (resultEvaluated[r] != null && reads(trait.getResults().get(r), variable)) {
                    checkRead(which, variable, binder, "result " + r, resultEvaluated[r], resultTrue[r], count);
                }
            }
        }
        return candidates;
    }

    private static void checkRead(
            String which,
            String variable,
            Binder binder,
            String reader,
            BitSet evaluated,
            BitSet wereTrue,
            boolean count
    ) {
        if (count) {
            READS.incrementAndGet();
        }
        assertTrue(evaluated.get(binder.condition()),
                () -> which + ": " + reader + " reads " + variable + " on a path that skips its binder, condition "
                        + binder.condition());
        if (count && !wereTrue.get(binder.condition())) {
            NOT_THROUGH_TRUE_EDGE.incrementAndGet();
        }
    }

    /** Intersects what one edge carries into a state with what other edges carried. */
    private static void meet(BitSet[] evaluated, BitSet[] wereTrue, int target, BitSet in, BitSet inTrue) {
        if (evaluated[target] == null) {
            evaluated[target] = (BitSet) in.clone();
            wereTrue[target] = (BitSet) inTrue.clone();
        } else {
            evaluated[target].and(in);
            wereTrue[target].and(inTrue);
        }
    }

    private static int state(int ref) {
        return ref > 0 ? (ref - 1) * 2 : (-ref - 1) * 2 + 1;
    }

    /** States reachable from the root, each after every state with an edge into it. */
    private static int[] topologicalOrder(int[] nodes, int root, int states) {
        List<Integer> postOrder = new ArrayList<>();
        byte[] mark = new byte[states];
        if (Bdd.isNodeReference(root)) {
            // Iterative depth-first search, as BDDs can be deep.
            List<int[]> stack = new ArrayList<>();
            stack.add(new int[] {state(root), 0});
            mark[state(root)] = 1;
            while (!stack.isEmpty()) {
                int[] top = stack.get(stack.size() - 1);
                int s = top[0];
                if (top[1] == 2) {
                    stack.remove(stack.size() - 1);
                    mark[s] = 2;
                    postOrder.add(s);
                    continue;
                }
                int ref = nodes[s / 2 * 3 + 1 + top[1]++];
                if (Bdd.isNodeReference(ref)) {
                    int next = state(ref);
                    if (mark[next] == 1) {
                        throw new AssertionError("cycle in BDD");
                    } else if (mark[next] == 0) {
                        mark[next] = 1;
                        stack.add(new int[] {next, 0});
                    }
                }
            }
        }
        int[] order = new int[postOrder.size()];
        for (int i = 0; i < order.length; i++) {
            order[i] = postOrder.get(order.length - 1 - i);
        }
        return order;
    }

    /** The source of {@code substring(ref, start, end, reverse)} with {@code start < end}, or null. */
    private static String substringSource(Expression expression) {
        if (expression instanceof Substring substring
                && substring.getArguments().get(0) instanceof Reference source) {
            var args = substring.getArguments();
            int start = args.get(1).toNode().expectNumberNode().getValue().intValue();
            int end = args.get(2).toNode().expectNumberNode().getValue().intValue();
            if (start < end) {
                return source.getName().toString();
            }
        }
        return null;
    }

    private static boolean reads(Condition condition, String variable) {
        return reads(condition.getFunction(), variable);
    }

    private static boolean reads(Rule rule, String variable) {
        if (rule == null) {
            return false;
        }
        Set<Expression> expressions = new HashSet<>();
        for (Condition condition : rule.getConditions()) {
            expressions.add(condition.getFunction());
        }
        if (rule instanceof EndpointRule endpointRule) {
            var endpoint = endpointRule.getEndpoint();
            expressions.add(endpoint.getUrl());
            endpoint.getHeaders().values().forEach(expressions::addAll);
            for (Literal property : endpoint.getProperties().values()) {
                expressions.add(property);
            }
        } else if (rule instanceof ErrorRule errorRule) {
            expressions.add(errorRule.getError());
        }
        for (Expression expression : expressions) {
            if (reads(expression, variable)) {
                return true;
            }
        }
        // Also by text, in case a reference is not reported: {"ref": "x"}, or a template "{x}" or "{x#...}".
        String json = Node.printJson(rule.toNode());
        return json.contains("\"ref\":\"" + variable + "\"")
                || json.contains("{" + variable + "}")
                || json.contains("{" + variable + "#");
    }

    private static boolean reads(Expression expression, String variable) {
        if (expression.getReferences().contains(variable)) {
            return true;
        }
        String json = Node.printJson(expression.toNode());
        return json.contains("\"ref\":\"" + variable + "\"")
                || json.contains("{" + variable + "}")
                || json.contains("{" + variable + "#");
    }
}
