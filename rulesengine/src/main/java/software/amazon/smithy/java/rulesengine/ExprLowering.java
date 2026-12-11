/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import java.util.Collections;
import java.util.Map;

/**
 * Lowers {@link Expr} into the {@link CompiledNode} trees the evaluator runs.
 *
 * <p>This is the single place where evaluation-time specialization happens, whether a program came from a
 * trait or from bytecode: each node becomes the fastest {@link CompiledNode} for it, through the node
 * factories that fold idioms such as a register load followed by a property read.
 *
 * <p>Strings that are compared against at evaluation time, such as property names, are interned so that
 * {@link String#equals} takes its identity fast path against the interned literals that property getters
 * switch on.
 */
final class ExprLowering {

    private ExprLowering() {}

    /**
     * Lowers an expression.
     *
     * @param expr the expression.
     * @param propertyPlans interner for endpoint property plans, shared by every result of one program.
     * @return the compiled node.
     */
    static CompiledNode lower(Expr expr, PropertyPlan.Interner propertyPlans) {
        return switch (expr) {
            case Expr.Const c -> new CompiledNode.Const(c.value() instanceof String s ? s.intern() : c.value());
            case Expr.Reg r -> new CompiledNode.Reg(r.register());
            case Expr.SetReg s -> new CompiledNode.SetReg(s.register(), lower(s.value(), propertyPlans));
            case Expr.Not n -> new CompiledNode.Not(lower(n.value(), propertyPlans));
            case Expr.IsSet i -> new CompiledNode.IsSet(lower(i.value(), propertyPlans));
            case Expr.IsTrue i -> new CompiledNode.IsTrue(lower(i.value(), propertyPlans));
            case Expr.RegIsSet r -> new CompiledNode.RegIsSet(r.register());
            case Expr.RegNotSet r -> new CompiledNode.RegNotSet(r.register());
            case Expr.RegIsTrue r -> new CompiledNode.RegIsTrue(r.register());
            case Expr.RegIsFalse r -> new CompiledNode.RegIsFalse(r.register());
            case Expr.ListOf l -> list(lowerAll(l.elements(), propertyPlans));
            case Expr.MapOf m -> map(intern(m.keys()), lowerAll(m.values(), propertyPlans));
            case Expr.StructOf s -> new CompiledNode.StructNode(intern(s.keys()), lowerAll(s.values(), propertyPlans));
            case Expr.Template t -> CompiledNode.template(lowerAll(t.parts(), propertyPlans));
            case Expr.Call c -> call(c.function(), lowerAll(c.arguments(), propertyPlans));
            case Expr.GetProperty p -> CompiledNode.property(lower(p.target(), propertyPlans), p.name().intern());
            case Expr.GetPropertyReg p -> new CompiledNode.PropReg(p.register(), p.name().intern());
            case Expr.GetIndex i -> index(lower(i.target(), propertyPlans), i.index());
            case Expr.GetIndexReg i -> index(new CompiledNode.Reg(i.register()), i.index());
            case Expr.Equals e -> new CompiledNode.EqualsNode(lower(e.left(), propertyPlans),
                    lower(e.right(), propertyPlans));
            case Expr.BooleanEquals e -> new CompiledNode.BooleanEq(lower(e.left(), propertyPlans),
                    lower(e.right(), propertyPlans));
            case Expr.StringEquals e -> CompiledNode.stringEquals(lower(e.left(), propertyPlans),
                    lower(e.right(), propertyPlans));
            case Expr.StringEqualsRegConst s -> new CompiledNode.StringEqRegConst(s.register(), s.expected());
            case Expr.Substring s -> new CompiledNode.Substring(lower(s.value(), propertyPlans),
                    s.start(),
                    s.end(),
                    s.reverse());
            case Expr.SubstringEquals s ->
                CompiledNode.substringEqualsReg(s.register(), s.start(), s.end(), s.reverse(), s.expected());
            case Expr.IsValidHostLabel h -> CompiledNode.isValidHostLabel(lower(h.value(), propertyPlans),
                    lower(h.allowDots(), propertyPlans));
            case Expr.ParseUrl p -> new CompiledNode.ParseUrlNode(lower(p.value(), propertyPlans));
            case Expr.UriEncode u -> new CompiledNode.UriEncode(lower(u.value(), propertyPlans));
            case Expr.Split s -> new CompiledNode.SplitNode(lower(s.value(), propertyPlans),
                    lower(s.delimiter(), propertyPlans),
                    lower(s.limit(), propertyPlans));
            case Expr.SplitGet s -> new CompiledNode.SplitGetReg(s.register(), s.delimiter(), s.index());
            case Expr.SelectBoolReg s -> new CompiledNode.SelectBoolReg(s.register(), s.whenTrue(), s.whenFalse());
            case Expr.Coalesce c -> coalesce(c.options(), 0, propertyPlans);
            case Expr.Ite i -> new CompiledNode.Ite(lower(i.condition(), propertyPlans),
                    lower(i.whenTrue(), propertyPlans),
                    lower(i.whenFalse(), propertyPlans));
            case Expr.BuildUri b -> CompiledNode.buildUri(b.scheme(),
                    lower(b.host(), propertyPlans),
                    lower(b.path(), propertyPlans));
            case Expr.ReturnEndpoint r -> CompiledNode.returnEndpoint(lower(r.url(), propertyPlans),
                    r.properties() == null ? null : lower(r.properties(), propertyPlans),
                    r.headers() == null ? null : lower(r.headers(), propertyPlans),
                    propertyPlans);
            case Expr.ReturnError r -> new CompiledNode.ReturnError(lower(r.message(), propertyPlans), r.position());
        };
    }

    private static CompiledNode[] lowerAll(Expr[] exprs, PropertyPlan.Interner propertyPlans) {
        var nodes = new CompiledNode[exprs.length];
        for (int i = 0; i < nodes.length; i++) {
            nodes[i] = lower(exprs[i], propertyPlans);
        }
        return nodes;
    }

    /** Nested two-way coalesces, the shape the substring-equality fusion in {@link CompiledNode} matches. */
    private static CompiledNode coalesce(Expr[] options, int from, PropertyPlan.Interner propertyPlans) {
        CompiledNode first = lower(options[from], propertyPlans);
        if (from == options.length - 1) {
            return first;
        }
        return new CompiledNode.Coalesce(new CompiledNode[] {first, coalesce(options, from + 1, propertyPlans)});
    }

    private static CompiledNode call(RulesFunction fn, CompiledNode[] args) {
        return switch (args.length) {
            case 0 -> new CompiledNode.Fn0(fn);
            case 1 -> new CompiledNode.Fn1(fn, args[0]);
            case 2 -> new CompiledNode.Fn2(fn, args[0], args[1]);
            case 3 -> new CompiledNode.Fn3(fn, args[0], args[1], args[2]);
            default -> new CompiledNode.FnN(fn, args);
        };
    }

    private static CompiledNode index(CompiledNode target, int index) {
        return index < 0 ? new CompiledNode.NegIndex(target, -index) : new CompiledNode.Index(target, index);
    }

    private static CompiledNode list(CompiledNode[] elements) {
        return switch (elements.length) {
            case 0 -> new CompiledNode.Const(Collections.emptyList());
            case 1 -> new CompiledNode.List1(elements[0]);
            case 2 -> new CompiledNode.List2(elements[0], elements[1]);
            default -> new CompiledNode.ListN(elements);
        };
    }

    private static CompiledNode map(String[] keys, CompiledNode[] values) {
        return switch (keys.length) {
            case 0 -> new CompiledNode.Const(Map.of());
            case 1 -> new CompiledNode.Map1(keys[0], values[0]);
            case 2 -> new CompiledNode.Map2(keys[0], values[0], keys[1], values[1]);
            default -> new CompiledNode.MapN(keys, values);
        };
    }

    private static String[] intern(String[] keys) {
        var result = new String[keys.length];
        for (int i = 0; i < keys.length; i++) {
            result[i] = keys[i].intern();
        }
        return result;
    }
}
