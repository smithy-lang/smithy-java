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
        return switch (expr.kind()) {
            case CONST -> {
                Expr.Const c = (Expr.Const) expr;
                yield new CompiledNode.Const(c.value() instanceof String s ? s.intern() : c.value());
            }
            case REG -> {
                Expr.Reg r = (Expr.Reg) expr;
                yield new CompiledNode.Reg(r.register());
            }
            case SET_REG -> {
                Expr.SetReg s = (Expr.SetReg) expr;
                yield new CompiledNode.SetReg(s.register(), lower(s.value(), propertyPlans));
            }
            case NOT -> {
                Expr.Not n = (Expr.Not) expr;
                yield new CompiledNode.Not(lower(n.value(), propertyPlans));
            }
            case IS_SET -> {
                Expr.IsSet i = (Expr.IsSet) expr;
                yield new CompiledNode.IsSet(lower(i.value(), propertyPlans));
            }
            case IS_TRUE -> {
                Expr.IsTrue i = (Expr.IsTrue) expr;
                yield new CompiledNode.IsTrue(lower(i.value(), propertyPlans));
            }
            case REG_IS_SET -> {
                Expr.RegIsSet r = (Expr.RegIsSet) expr;
                yield new CompiledNode.RegIsSet(r.register());
            }
            case REG_NOT_SET -> {
                Expr.RegNotSet r = (Expr.RegNotSet) expr;
                yield new CompiledNode.RegNotSet(r.register());
            }
            case REG_IS_TRUE -> {
                Expr.RegIsTrue r = (Expr.RegIsTrue) expr;
                yield new CompiledNode.RegIsTrue(r.register());
            }
            case REG_IS_FALSE -> {
                Expr.RegIsFalse r = (Expr.RegIsFalse) expr;
                yield new CompiledNode.RegIsFalse(r.register());
            }
            case LIST_OF -> {
                Expr.ListOf l = (Expr.ListOf) expr;
                yield list(lowerAll(l.elements(), propertyPlans));
            }
            case MAP_OF -> {
                Expr.MapOf m = (Expr.MapOf) expr;
                yield map(intern(m.keys()), lowerAll(m.values(), propertyPlans));
            }
            case STRUCT_OF -> {
                Expr.StructOf s = (Expr.StructOf) expr;
                yield new CompiledNode.StructNode(intern(s.keys()), lowerAll(s.values(), propertyPlans));
            }
            case TEMPLATE -> {
                Expr.Template t = (Expr.Template) expr;
                yield CompiledNode.template(lowerAll(t.parts(), propertyPlans));
            }
            case CALL -> {
                Expr.Call c = (Expr.Call) expr;
                yield call(c.function(), lowerAll(c.arguments(), propertyPlans));
            }
            case GET_PROPERTY -> {
                Expr.GetProperty p = (Expr.GetProperty) expr;
                yield CompiledNode.property(lower(p.target(), propertyPlans), p.name().intern());
            }
            case GET_PROPERTY_REG -> {
                Expr.GetPropertyReg p = (Expr.GetPropertyReg) expr;
                yield new CompiledNode.PropReg(p.register(), p.name().intern());
            }
            case GET_INDEX -> {
                Expr.GetIndex i = (Expr.GetIndex) expr;
                yield index(lower(i.target(), propertyPlans), i.index());
            }
            case GET_INDEX_REG -> {
                Expr.GetIndexReg i = (Expr.GetIndexReg) expr;
                yield index(new CompiledNode.Reg(i.register()), i.index());
            }
            case EQUALS -> {
                Expr.Equals e = (Expr.Equals) expr;
                yield new CompiledNode.EqualsNode(lower(e.left(), propertyPlans),
                        lower(e.right(), propertyPlans));
            }
            case BOOLEAN_EQUALS -> {
                Expr.BooleanEquals e = (Expr.BooleanEquals) expr;
                yield new CompiledNode.BooleanEq(lower(e.left(), propertyPlans),
                        lower(e.right(), propertyPlans));
            }
            case STRING_EQUALS -> {
                Expr.StringEquals e = (Expr.StringEquals) expr;
                yield CompiledNode.stringEquals(lower(e.left(), propertyPlans),
                        lower(e.right(), propertyPlans));
            }
            case STRING_EQUALS_REG_CONST -> {
                Expr.StringEqualsRegConst s = (Expr.StringEqualsRegConst) expr;
                yield new CompiledNode.StringEqRegConst(s.register(), s.expected());
            }
            case SUBSTRING -> {
                Expr.Substring s = (Expr.Substring) expr;
                yield new CompiledNode.Substring(lower(s.value(), propertyPlans),
                        s.start(),
                        s.end(),
                        s.reverse());
            }
            case SUBSTRING_EQUALS -> {
                Expr.SubstringEquals s = (Expr.SubstringEquals) expr;
                yield CompiledNode.substringEqualsReg(s.register(), s.start(), s.end(), s.reverse(), s.expected());
            }
            case IS_VALID_HOST_LABEL -> {
                Expr.IsValidHostLabel h = (Expr.IsValidHostLabel) expr;
                yield CompiledNode.isValidHostLabel(lower(h.value(), propertyPlans),
                        lower(h.allowDots(), propertyPlans));
            }
            case PARSE_URL -> {
                Expr.ParseUrl p = (Expr.ParseUrl) expr;
                yield new CompiledNode.ParseUrlNode(lower(p.value(), propertyPlans));
            }
            case URI_ENCODE -> {
                Expr.UriEncode u = (Expr.UriEncode) expr;
                yield new CompiledNode.UriEncode(lower(u.value(), propertyPlans));
            }
            case SPLIT -> {
                Expr.Split s = (Expr.Split) expr;
                yield new CompiledNode.SplitNode(lower(s.value(), propertyPlans),
                        lower(s.delimiter(), propertyPlans),
                        lower(s.limit(), propertyPlans));
            }
            case SPLIT_GET -> {
                Expr.SplitGet s = (Expr.SplitGet) expr;
                yield new CompiledNode.SplitGetReg(s.register(), s.delimiter(), s.index());
            }
            case SELECT_BOOL_REG -> {
                Expr.SelectBoolReg s = (Expr.SelectBoolReg) expr;
                yield new CompiledNode.SelectBoolReg(s.register(), s.whenTrue(), s.whenFalse());
            }
            case COALESCE -> {
                Expr.Coalesce c = (Expr.Coalesce) expr;
                yield coalesce(c.options(), 0, propertyPlans);
            }
            case ITE -> {
                Expr.Ite i = (Expr.Ite) expr;
                yield new CompiledNode.Ite(lower(i.condition(), propertyPlans),
                        lower(i.whenTrue(), propertyPlans),
                        lower(i.whenFalse(), propertyPlans));
            }
            case BUILD_URI -> {
                Expr.BuildUri b = (Expr.BuildUri) expr;
                yield CompiledNode.buildUri(b.scheme(),
                        lower(b.host(), propertyPlans),
                        lower(b.path(), propertyPlans));
            }
            case RETURN_ENDPOINT -> {
                Expr.ReturnEndpoint r = (Expr.ReturnEndpoint) expr;
                yield CompiledNode.returnEndpoint(lower(r.url(), propertyPlans),
                        r.properties() == null ? null : lower(r.properties(), propertyPlans),
                        r.headers() == null ? null : lower(r.headers(), propertyPlans),
                        propertyPlans);
            }
            case RETURN_ERROR -> {
                Expr.ReturnError r = (Expr.ReturnError) expr;
                yield new CompiledNode.ReturnError(lower(r.message(), propertyPlans), r.position());
            }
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
