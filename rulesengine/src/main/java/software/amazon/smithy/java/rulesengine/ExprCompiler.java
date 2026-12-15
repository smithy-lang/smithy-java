/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.rulesengine.language.evaluation.value.Value;
import software.amazon.smithy.rulesengine.language.syntax.expressions.Expression;
import software.amazon.smithy.rulesengine.language.syntax.expressions.ExpressionVisitor;
import software.amazon.smithy.rulesengine.language.syntax.expressions.Reference;
import software.amazon.smithy.rulesengine.language.syntax.expressions.Template;
import software.amazon.smithy.rulesengine.language.syntax.expressions.functions.BooleanEquals;
import software.amazon.smithy.rulesengine.language.syntax.expressions.functions.Coalesce;
import software.amazon.smithy.rulesengine.language.syntax.expressions.functions.FunctionDefinition;
import software.amazon.smithy.rulesengine.language.syntax.expressions.functions.GetAttr;
import software.amazon.smithy.rulesengine.language.syntax.expressions.functions.IsSet;
import software.amazon.smithy.rulesengine.language.syntax.expressions.functions.Not;
import software.amazon.smithy.rulesengine.language.syntax.expressions.functions.Split;
import software.amazon.smithy.rulesengine.language.syntax.expressions.functions.StringEquals;
import software.amazon.smithy.rulesengine.language.syntax.expressions.functions.Substring;
import software.amazon.smithy.rulesengine.language.syntax.expressions.literal.BooleanLiteral;
import software.amazon.smithy.rulesengine.language.syntax.expressions.literal.IntegerLiteral;
import software.amazon.smithy.rulesengine.language.syntax.expressions.literal.Literal;
import software.amazon.smithy.rulesengine.language.syntax.expressions.literal.RecordLiteral;
import software.amazon.smithy.rulesengine.language.syntax.expressions.literal.StringLiteral;
import software.amazon.smithy.rulesengine.language.syntax.expressions.literal.TupleLiteral;
import software.amazon.smithy.rulesengine.language.syntax.rule.Condition;
import software.amazon.smithy.rulesengine.language.syntax.rule.EndpointRule;
import software.amazon.smithy.rulesengine.language.syntax.rule.ErrorRule;
import software.amazon.smithy.rulesengine.language.syntax.rule.NoMatchRule;
import software.amazon.smithy.rulesengine.language.syntax.rule.Rule;
import software.amazon.smithy.rulesengine.traits.EndpointBddTrait;

/**
 * Compiles the conditions and results of an {@code endpointBdd} trait into {@link Expr}.
 *
 * <p>This is the rules engine's only front end, so it owns every compilation decision: the register layout,
 * and the shortcut form each expression takes. Both {@link BytecodeCompiler} and {@link BddTraitProgram}
 * compile through it.
 *
 * <p>The register layout is fixed at construction: parameters first, in declaration order, then every
 * variable a condition assigns, in condition order. Assigned names are global in a BDD, so this is known
 * before any expression is compiled, and compiling is then a pure function of the expression. An instance
 * holds no mutable state after construction and can compile on any thread.
 */
final class ExprCompiler {

    private final EndpointBddTrait bdd;
    private final Map<String, RulesFunction> functions;
    private final RegisterAllocator registers;
    private final ExpressionVisitor<Expr> visitor = new Visitor();

    /**
     * A variable a condition assigns as {@code substring(source, start, end, reverse)}. It is never stored:
     * a presence test is "the range can be extracted", a comparison with a string literal is a bounded region
     * comparison of {@code source}, and any other read extracts the substring from {@code source} where it is
     * read.
     */
    private record LazySubstring(String source, int start, int end, boolean reverse) {}

    /** Variables assigned a substring, found by shape when the compiler is created. */
    private final Map<String, LazySubstring> substringCandidates = new HashMap<>();

    /**
     * @param bdd the trait to compile.
     * @param functions functions available to the rules, by name.
     * @param builtinKeys context keys for builtins, by builtin name.
     */
    ExprCompiler(EndpointBddTrait bdd, Map<String, RulesFunction> functions, Map<String, Context.Key<?>> builtinKeys) {
        this.bdd = bdd;
        this.functions = functions;
        // At most one register per parameter and per assigning condition.
        this.registers = new RegisterAllocator(builtinKeys,
                bdd.getParameters().toList().size() + bdd.getConditions().size());
        for (var param : bdd.getParameters()) {
            var defaultValue = param.getDefault().map(Value::toObject).orElse(null);
            var builtin = param.getBuiltIn().orElse(null);
            registers.allocate(param.getName().toString(), param.isRequired(), defaultValue, builtin, false);
        }
        var conditions = bdd.getConditions();
        // Assignments per register, counted to 2. Registers are bytes, so there are at most 256.
        byte[] assignments = new byte[256];
        for (int i = 0; i < conditions.size(); i++) {
            var result = conditions.get(i).getResult();
            if (result.isPresent()) {
                String name = result.get().toString();
                int register = registers.getOrAllocateRegister(name) & 0xFF;
                if (assignments[register] < 2) {
                    assignments[register]++;
                }
                LazySubstring substring = substringOf(conditions.get(i).getFunction());
                if (substring != null) {
                    substringCandidates.put(name, substring);
                }
            }
        }
        // The source must hold the same value whenever the variable is read: an input, or a variable
        // assigned once and not itself lazy.
        if (!substringCandidates.isEmpty()) {
            substringCandidates.entrySet()
                    .removeIf(e -> assignments[registers.getRegister(e.getKey()) & 0xFF] != 1
                            || assignments[registers.getRegister(e.getValue().source()) & 0xFF] > 1
                            || substringCandidates.containsKey(e.getValue().source()));
        }
    }

    /** {@code substring(ref, start, end, reverse)} with a non-empty range, or null for anything else. */
    private static LazySubstring substringOf(Expression expression) {
        if (expression instanceof Substring substring
                && substring.getArguments().get(0) instanceof Reference source) {
            var args = substring.getArguments();
            int start = intArgument(args.get(1));
            int end = intArgument(args.get(2));
            if (start < end) {
                return new LazySubstring(source.getName().toString(),
                        start,
                        end,
                        args.get(3).toNode().expectBooleanNode().getValue());
            }
        }
        return null;
    }

    /**
     * A substring whose value is discarded, tested as a presence test of its source register; null when it is
     * not one. The source must not be lazy, as a lazy variable has no register to test.
     */
    private LazySubstring unassignedSubstring(Expression expression) {
        LazySubstring substring = substringOf(expression);
        return substring != null && !substringCandidates.containsKey(substring.source()) ? substring : null;
    }

    private LazySubstring lazy(Expression expression) {
        return expression instanceof Reference ref ? substringCandidates.get(ref.getName().toString()) : null;
    }

    /** Whether a lazy substring is set: whether its range can be extracted from the source. */
    private Expr present(LazySubstring lazy) {
        return new Expr.Not(absent(lazy));
    }

    /** {@code substringEquals} with an empty literal is true exactly when the range cannot be extracted. */
    private Expr absent(LazySubstring lazy) {
        return new Expr.SubstringEquals(register(lazy.source()), lazy.start(), lazy.end(), lazy.reverse(), "");
    }

    /** A lazy substring compared with a literal, without extracting it. */
    private Expr lazyEquals(LazySubstring lazy, String expected) {
        // An extracted range is never empty, so it never equals "". For anything else, SubstringEquals is
        // the same comparison: equal to an ASCII literal of the range's length, and nothing else.
        return expected.isEmpty()
                ? new Expr.Const(Boolean.FALSE)
                : new Expr.SubstringEquals(register(lazy.source()),
                        lazy.start(),
                        lazy.end(),
                        lazy.reverse(),
                        expected);
    }

    /** Whether a variable is a lazy substring, which has a register that is never written. */
    boolean isLazySubstring(String name) {
        return substringCandidates.containsKey(name);
    }

    RegisterDefinition[] registerDefinitions() {
        return registers.getRegistry().toArray(new RegisterDefinition[0]);
    }

    int conditionCount() {
        return bdd.getConditions().size();
    }

    int resultCount() {
        return bdd.getResults().size();
    }

    /**
     * Compiles a condition. A condition that assigns a variable is a {@link Expr.SetReg} at its root.
     *
     * @param index the condition index.
     * @return the expression.
     */
    Expr condition(int index) {
        Condition condition = bdd.getConditions().get(index);
        var result = condition.getResult();
        if (result.isPresent()) {
            LazySubstring lazy = substringCandidates.get(result.get().toString());
            if (lazy != null) {
                return present(lazy);
            }
        } else {
            // A substring condition whose value is discarded only asks whether the range can be extracted.
            LazySubstring unassigned = unassignedSubstring(condition.getFunction());
            if (unassigned != null) {
                return present(unassigned);
            }
        }
        Expr value = compile(condition.getFunction());
        return result.isPresent() ? new Expr.SetReg(register(result.get().toString()), value) : value;
    }

    /** A condition shaped like a substring test that does not compile to an inline one. */
    private static final Expr NOT_INLINE = new Expr.Const(null);

    /**
     * Finds the conditions that compile to a single-register test, which a program tests inline, by
     * matching their shape; nothing is compiled. A substring test is reported as
     * {@link RulesProgram#SUBSTRING_TEST} or {@link RulesProgram#NOT_SUBSTRING_TEST}, and built from
     * {@link #condition} only when first reached.
     *
     * @return per condition, the register test it compiles to, or null if it is not one.
     */
    Expr[] registerTests() {
        var conditions = bdd.getConditions();
        var tests = new Expr[conditions.size()];
        for (int i = 0; i < tests.length; i++) {
            Condition condition = conditions.get(i);
            Expression fn = condition.getFunction();
            var result = condition.getResult();
            if (result.isPresent()) {
                // An assignment is never a register test, but a lazy substring assignment is a presence test.
                tests[i] = substringCandidates.containsKey(result.get().toString())
                        ? RulesProgram.NOT_SUBSTRING_TEST
                        : null;
            } else if (unassignedSubstring(fn) != null) {
                tests[i] = RulesProgram.NOT_SUBSTRING_TEST;
            } else {
                Expr kind = substringKind(fn);
                tests[i] = kind == null ? registerTest(fn) : kind == NOT_INLINE ? null : kind;
            }
        }
        return tests;
    }

    /**
     * The kind of substring test a condition's function compiles to, by shape: a presence test or literal
     * comparison of a lazy substring, or a literal comparison of {@code coalesce(substring(ref, ...), "")}.
     * Matches what {@link #lazyIsSet}, {@link #lazyNotSet} and {@link #substringEquals} build.
     *
     * @return {@link RulesProgram#SUBSTRING_TEST} or {@link RulesProgram#NOT_SUBSTRING_TEST},
     *     {@link #NOT_INLINE} for a substring comparison that cannot be tested inline, or null if the
     *     function is not a substring test.
     */
    private Expr substringKind(Expression fn) {
        if (fn instanceof IsSet isSet) {
            return lazy(isSet.getArguments().getFirst()) != null ? RulesProgram.NOT_SUBSTRING_TEST : null;
        } else if (fn instanceof Not not) {
            return not.getArguments().getFirst() instanceof IsSet isSet && lazy(isSet.getArguments().getFirst()) != null
                    ? RulesProgram.SUBSTRING_TEST
                    : null;
        } else if (fn instanceof StringEquals eq) {
            Expression left = eq.getArguments().get(0);
            Expression right = eq.getArguments().get(1);
            LazySubstring lazy = lazy(left);
            String literal = literalString(right);
            if (lazy == null || literal == null) {
                lazy = lazy(right);
                literal = literalString(left);
            }
            if (lazy != null && literal != null) {
                // An empty literal never equals an extracted range, which compiles to a constant.
                return !literal.isEmpty() && SubstringTest.inlinable(literal, lazy.start(), lazy.end())
                        ? RulesProgram.SUBSTRING_TEST
                        : NOT_INLINE;
            }
            String rightLiteral = literalString(right);
            if (rightLiteral != null && left instanceof Coalesce coalesce) {
                var args = coalesce.getArguments();
                if (args.size() == 2
                        && "".equals(literalString(args.get(1)))
                        && args.get(0) instanceof Substring substring
                        && substring.getArguments().get(0) instanceof Reference ref
                        && lazy(ref) == null) {
                    var substringArgs = substring.getArguments();
                    return SubstringTest.inlinable(rightLiteral,
                            intArgument(substringArgs.get(1)),
                            intArgument(substringArgs.get(2)))
                                    ? RulesProgram.SUBSTRING_TEST
                                    : NOT_INLINE;
                }
            }
        }
        return null;
    }

    /** {@code isSet(lazy)}, or null if the value is not a lazy substring. */
    private Expr lazyIsSet(Expression value) {
        LazySubstring lazy = lazy(value);
        return lazy != null ? present(lazy) : null;
    }

    /** {@code not(isSet(lazy))}, or null if the value is not that. */
    private Expr lazyNotSet(Expression value) {
        if (value instanceof IsSet isSet) {
            LazySubstring lazy = lazy(isSet.getArguments().getFirst());
            return lazy != null ? absent(lazy) : null;
        }
        return null;
    }

    /**
     * {@code stringEquals} of a lazy substring and a literal, or of
     * {@code coalesce(substring(ref, start, end, reverse), "")} and a literal (a prefix or suffix test); null
     * for anything else.
     */
    private Expr substringEquals(Expression left, Expression right) {
        LazySubstring lazy = lazy(left);
        if (lazy != null && literalString(right) != null) {
            return lazyEquals(lazy, literalString(right));
        }
        lazy = lazy(right);
        if (lazy != null && literalString(left) != null) {
            return lazyEquals(lazy, literalString(left));
        }
        String rightLiteral = literalString(right);
        if (rightLiteral != null && left instanceof Coalesce coalesce) {
            var args = coalesce.getArguments();
            if (args.size() == 2
                    && "".equals(literalString(args.get(1)))
                    && args.get(0) instanceof Substring substring
                    && substring.getArguments().get(0) instanceof Reference ref
                    && lazy(ref) == null) {
                var substringArgs = substring.getArguments();
                return new Expr.SubstringEquals(register(ref),
                        intArgument(substringArgs.get(1)),
                        intArgument(substringArgs.get(2)),
                        substringArgs.get(3).toNode().expectBooleanNode().getValue(),
                        rightLiteral);
            }
        }
        return null;
    }

    /**
     * The single-register test a condition compiles to, or null if it compiles to anything else. These
     * are the shortcuts the compiler takes for a presence, boolean, or string test of a reference, and the
     * conditions a program can test inline. A test reads only a register and a literal, so it calls no
     * function.
     */
    private Expr registerTest(Expression fn) {
        if (fn instanceof IsSet isSet) {
            return isSetTest(isSet.getArguments().getFirst());
        } else if (fn instanceof Not not) {
            return notSetTest(not.getArguments().getFirst());
        } else if (fn instanceof BooleanEquals eq) {
            return booleanTest(eq.getArguments().get(0), eq.getArguments().get(1));
        } else if (fn instanceof StringEquals eq) {
            return stringTest(eq.getArguments().get(0), eq.getArguments().get(1));
        }
        return null;
    }

    /** {@code isSet(ref)}. */
    private Expr isSetTest(Expression value) {
        return value instanceof Reference ref && lazy(ref) == null ? new Expr.RegIsSet(register(ref)) : null;
    }

    /** {@code not(isSet(ref))}. */
    private Expr notSetTest(Expression value) {
        return value instanceof IsSet isSet
                && isSet.getArguments().getFirst() instanceof Reference ref
                && lazy(ref) == null
                        ? new Expr.RegNotSet(register(ref))
                        : null;
    }

    /** {@code booleanEquals} of a reference and a literal, or {@code coalesce(ref, false) == true}. */
    private Expr booleanTest(Expression left, Expression right) {
        // booleanEquals(coalesce(ref, false), true) is how rules test an optional flag.
        if (right instanceof BooleanLiteral b && b.value().getValue() && left instanceof Coalesce coalesce) {
            var args = coalesce.getArguments();
            if (args.size() == 2
                    && args.get(0) instanceof Reference ref
                    && lazy(ref) == null
                    && args.get(1) instanceof BooleanLiteral fallback
                    && !fallback.value().getValue()) {
                return new Expr.RegIsTrue(register(ref));
            }
        }
        if (left instanceof BooleanLiteral b && right instanceof Reference ref && lazy(ref) == null) {
            return b.value().getValue() ? new Expr.RegIsTrue(register(ref)) : new Expr.RegIsFalse(register(ref));
        } else if (right instanceof BooleanLiteral b && left instanceof Reference ref && lazy(ref) == null) {
            return b.value().getValue() ? new Expr.RegIsTrue(register(ref)) : new Expr.RegIsFalse(register(ref));
        }
        return null;
    }

    /** {@code stringEquals} of a reference and a string literal, in either order. */
    private Expr stringTest(Expression left, Expression right) {
        if (left instanceof Reference ref && lazy(ref) == null) {
            String expected = literalString(right);
            return expected == null ? null : new Expr.StringEqualsRegConst(register(ref), expected);
        } else if (right instanceof Reference ref && lazy(ref) == null) {
            String expected = literalString(left);
            return expected == null ? null : new Expr.StringEqualsRegConst(register(ref), expected);
        }
        return null;
    }

    /**
     * Compiles a result: a constant null for no match, otherwise a {@link Expr.ReturnEndpoint} or
     * {@link Expr.ReturnError}.
     *
     * @param index the result index.
     * @return the expression.
     */
    Expr result(int index) {
        Rule rule = bdd.getResults().get(index);
        return switch (rule) {
            case null -> new Expr.Const(null);
            case NoMatchRule ignored -> new Expr.Const(null);
            case EndpointRule e -> endpoint(e);
            case ErrorRule e -> new Expr.ReturnError(compile(e.getError()), -1);
            default -> throw new UnsupportedOperationException("Unexpected result type: " + rule);
        };
    }

    private Expr endpoint(EndpointRule rule) {
        var e = rule.getEndpoint();

        Expr headers = null;
        if (!e.getHeaders().isEmpty()) {
            var keys = new String[e.getHeaders().size()];
            var values = new Expr[keys.length];
            int i = 0;
            for (var entry : e.getHeaders().entrySet()) {
                keys[i] = entry.getKey();
                values[i++] = new Expr.ListOf(compileAll(entry.getValue()));
            }
            headers = new Expr.MapOf(keys, values);
        }

        Expr properties = null;
        if (!e.getProperties().isEmpty()) {
            var keys = new String[e.getProperties().size()];
            var values = new Expr[keys.length];
            int i = 0;
            for (var entry : e.getProperties().entrySet()) {
                keys[i] = entry.getKey().toString();
                values[i++] = compile(entry.getValue());
            }
            properties = new Expr.MapOf(keys, values);
        }

        return new Expr.ReturnEndpoint(url(e.getUrl()), properties, headers);
    }

    /**
     * Splits a URL template into a constant scheme, a host, and a path, so the URI can be built without
     * parsing a string. A URL that is not a template starting with {@code scheme://}, or whose literals
     * contain {@code ?} or {@code @} (which need full URI parsing), is compiled as a plain string.
     */
    private Expr url(Expression url) {
        if (!(url instanceof StringLiteral sl)) {
            return compile(url);
        }
        var parts = sl.value().getParts();
        if (parts.size() <= 1 || !(parts.getFirst() instanceof Template.Literal first) || hasUriSpecialChars(parts)) {
            return compile(url);
        }
        String firstStr = first.toString();
        int schemeEnd = firstStr.indexOf("://");
        if (schemeEnd <= 0) {
            return compile(url);
        }
        // The host runs from "://" to the first '/' in any literal, which may be in the middle of a literal
        // like ".example.com/path"; the path is everything from there on.
        List<Expr> host = new ArrayList<>();
        List<Expr> path = new ArrayList<>();
        splitLiteral(firstStr.substring(schemeEnd + 3), host, path);
        for (int i = 1; i < parts.size(); i++) {
            var part = parts.get(i);
            if (!path.isEmpty()) {
                path.add(part(part));
            } else if (part instanceof Template.Literal lit) {
                splitLiteral(lit.toString(), host, path);
            } else {
                host.add(part(part));
            }
        }

        return new Expr.BuildUri(firstStr.substring(0, schemeEnd), concat(host), concat(path));
    }

    // Appends a literal to the host, or the part of it before its first '/' to the host and the rest to
    // the path. Empty pieces are dropped.
    private static void splitLiteral(String literal, List<Expr> host, List<Expr> path) {
        int slash = literal.indexOf('/');
        String hostPart = slash < 0 ? literal : literal.substring(0, slash);
        if (!hostPart.isEmpty()) {
            host.add(new Expr.Const(hostPart));
        }
        if (slash >= 0) {
            path.add(new Expr.Const(literal.substring(slash)));
        }
    }

    private static boolean hasUriSpecialChars(List<Template.Part> parts) {
        for (var part : parts) {
            if (part instanceof Template.Literal lit) {
                String s = lit.toString();
                if (s.indexOf('?') >= 0 || s.indexOf('@') >= 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Expr concat(List<Expr> parts) {
        return switch (parts.size()) {
            case 0 -> new Expr.Const("");
            case 1 -> parts.getFirst();
            default -> new Expr.Template(parts.toArray(new Expr[0]));
        };
    }

    private Expr part(Template.Part part) {
        return part instanceof Template.Dynamic d ? compile(d.toExpression()) : new Expr.Const(part.toString());
    }

    private Expr compile(Expression expression) {
        return expression.accept(visitor);
    }

    private Expr[] compileAll(List<? extends Expression> expressions) {
        var result = new Expr[expressions.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = compile(expressions.get(i));
        }
        return result;
    }

    private final class Visitor implements ExpressionVisitor<Expr> {
        @Override
        public Expr visitLiteral(Literal literal) {
            return ExprCompiler.this.literal(literal);
        }

        @Override
        public Expr visitRef(Reference reference) {
            LazySubstring lazy = lazy(reference);
            if (lazy != null) {
                // A substring variable is never stored, so a read that needs its value extracts it here.
                return new Expr.Substring(new Expr.Reg(register(lazy.source())),
                        lazy.start(),
                        lazy.end(),
                        lazy.reverse());
            }
            return new Expr.Reg(register(reference));
        }

        @Override
        public Expr visitGetAttr(GetAttr getAttr) {
            return ExprCompiler.this.getAttr(getAttr);
        }

        @Override
        public Expr visitIsSet(Expression value) {
            var test = lazyIsSet(value);
            if (test == null) {
                test = isSetTest(value);
            }
            return test != null ? test : new Expr.IsSet(compile(value));
        }

        @Override
        public Expr visitNot(Expression value) {
            var test = lazyNotSet(value);
            if (test == null) {
                test = notSetTest(value);
            }
            return test != null ? test : new Expr.Not(compile(value));
        }

        @Override
        public Expr visitBoolEquals(Expression left, Expression right) {
            var test = booleanTest(left, right);
            if (test != null) {
                return test;
            } else if (left instanceof BooleanLiteral b) {
                return truthTest(b.value().getValue(), right);
            } else if (right instanceof BooleanLiteral b) {
                return truthTest(b.value().getValue(), left);
            }
            return new Expr.BooleanEquals(compile(left), compile(right));
        }

        private Expr truthTest(boolean expected, Expression value) {
            Expr isTrue = new Expr.IsTrue(compile(value));
            return expected ? isTrue : new Expr.Not(isTrue);
        }

        @Override
        public Expr visitStringEquals(Expression left, Expression right) {
            var test = substringEquals(left, right);
            if (test == null) {
                test = stringTest(left, right);
            }
            return test != null ? test : new Expr.StringEquals(compile(left), compile(right));
        }

        @Override
        public Expr visitLibraryFunction(FunctionDefinition fn, List<Expression> args) {
            return switch (fn.getId()) {
                case "coalesce" -> {
                    if (args.size() < 2) {
                        throw new RulesEvaluationError("Coalesce requires at least 2 arguments, got " + args.size());
                    }
                    yield new Expr.Coalesce(compileAll(args));
                }
                case "ite" -> ite(args);
                case "substring" -> new Expr.Substring(compile(args.get(0)),
                        intArgument(args.get(1)),
                        intArgument(args.get(2)),
                        args.get(3).toNode().expectBooleanNode().getValue());
                case "isValidHostLabel" -> new Expr.IsValidHostLabel(compile(args.get(0)), compile(args.get(1)));
                case "parseURL" -> new Expr.ParseUrl(compile(args.get(0)));
                case "uriEncode" -> new Expr.UriEncode(compile(args.get(0)));
                case "split" -> new Expr.Split(compile(args.get(0)), compile(args.get(1)), compile(args.get(2)));
                default -> new Expr.Call(function(fn.getId()), compileAll(args));
            };
        }
    }

    private Expr ite(List<Expression> args) {
        if (args.size() != 3) {
            throw new RulesEvaluationError("ite requires exactly 3 arguments, got " + args.size());
        }
        if (args.get(0) instanceof Reference ref
                && lazy(ref) == null
                && args.get(1) instanceof Literal whenTrue
                && args.get(2) instanceof Literal whenFalse) {
            return new Expr.SelectBoolReg(register(ref),
                    EndpointUtils.convertNode(whenTrue.toNode().toNode(), true),
                    EndpointUtils.convertNode(whenFalse.toNode().toNode(), true));
        }
        return new Expr.Ite(compile(args.get(0)), compile(args.get(1)), compile(args.get(2)));
    }

    private Expr getAttr(GetAttr getAttr) {
        var path = getAttr.getPath();
        if (path.isEmpty()) {
            throw new UnsupportedOperationException("Invalid getAttr expression: requires at least one part");
        }

        if (path.size() == 1) {
            // split(ref, "delimiter", 0)#[index] reads one element without building the list.
            if (path.getFirst() instanceof GetAttr.Part.Index idx && getAttr.getTarget() instanceof Split split) {
                var splitArgs = split.getArguments();
                String delimiter = splitArgs.size() == 3 ? literalString(splitArgs.get(1)) : null;
                if (delimiter != null
                        && splitArgs.get(0) instanceof Reference ref
                        && lazy(ref) == null
                        && splitArgs.get(2) instanceof IntegerLiteral limit
                        && intArgument(limit) == 0) {
                    return new Expr.SplitGet(register(ref), delimiter, idx.index());
                }
            }
            if (getAttr.getTarget() instanceof Reference ref && lazy(ref) == null) {
                int reg = register(ref);
                return switch (path.getFirst()) {
                    case GetAttr.Part.Key key -> new Expr.GetPropertyReg(reg, key.key().toString());
                    case GetAttr.Part.Index idx -> new Expr.GetIndexReg(reg, idx.index());
                    default -> throw new UnsupportedOperationException("Unknown getAttr part: " + path.getFirst());
                };
            }
        }

        Expr result = compile(getAttr.getTarget());
        for (var part : path) {
            result = switch (part) {
                case GetAttr.Part.Key key -> new Expr.GetProperty(result, key.key().toString());
                case GetAttr.Part.Index idx -> new Expr.GetIndex(result, idx.index());
                default -> throw new UnsupportedOperationException("Unknown getAttr part: " + part);
            };
        }
        return result;
    }

    private Expr literal(Literal literal) {
        return switch (literal) {
            case StringLiteral s -> {
                var parts = s.value().getParts();
                if (parts.isEmpty()) {
                    yield new Expr.Const("");
                } else if (parts.size() == 1) {
                    yield part(parts.getFirst());
                }
                var compiled = new Expr[parts.size()];
                for (int i = 0; i < compiled.length; i++) {
                    compiled[i] = part(parts.get(i));
                }
                yield new Expr.Template(compiled);
            }
            case TupleLiteral t -> {
                var elements = new Expr[t.members().size()];
                for (int i = 0; i < elements.length; i++) {
                    elements[i] = literal(t.members().get(i));
                }
                yield new Expr.ListOf(elements);
            }
            case RecordLiteral r -> {
                var keys = new String[r.members().size()];
                var values = new Expr[keys.length];
                int i = 0;
                for (var e : r.members().entrySet()) {
                    keys[i] = e.getKey().toString();
                    values[i++] = literal(e.getValue());
                }
                // Small records are read by linear scan, which beats hashing.
                yield keys.length <= 8 ? new Expr.StructOf(keys, values) : new Expr.MapOf(keys, values);
            }
            case BooleanLiteral b -> new Expr.Const(b.value().getValue());
            case IntegerLiteral i -> new Expr.Const(i.toNode().expectNumberNode().getValue());
            case null, default ->
                throw new UnsupportedOperationException("Unexpected rules engine Literal type: " + literal);
        };
    }

    private RulesFunction function(String name) {
        var fn = functions.get(name);
        if (fn == null) {
            throw new RulesEvaluationError("Rules engine referenced unknown function: " + name);
        }
        return fn;
    }

    private int register(Reference ref) {
        return register(ref.getName().toString());
    }

    private int register(String name) {
        return registers.getRegister(name) & 0xFF;
    }

    private static int intArgument(Expression expression) {
        return expression.toNode().expectNumberNode().getValue().intValue();
    }

    /** The value of a string literal with no interpolation, or null for any other expression. */
    private static String literalString(Expression expression) {
        if (expression instanceof StringLiteral sl) {
            var parts = sl.value().getParts();
            if (parts.isEmpty()) {
                return "";
            } else if (parts.size() == 1 && parts.getFirst() instanceof Template.Literal lit) {
                return lit.toString();
            }
        }
        return null;
    }
}
