/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Serializes {@link Expr} into stack bytecode, one instruction per node.
 *
 * <p>This makes no compilation decisions; {@link ExprCompiler} already made them, and each node maps to
 * exactly one instruction form, which {@link BytecodeDecoder} maps back. Operands are emitted in evaluation
 * order before their instruction, constants are pooled in first-use order, and functions are numbered in
 * first-use order.
 */
final class BytecodeEncoder {

    private final BytecodeWriter writer;
    private final List<RulesFunction> functions = new ArrayList<>();
    private final Map<String, Integer> functionIndices = new HashMap<>();

    BytecodeEncoder(BytecodeWriter writer) {
        this.writer = writer;
    }

    /** Functions referenced so far, indexed by their function-table position. */
    RulesFunction[] functions() {
        return functions.toArray(new RulesFunction[0]);
    }

    /**
     * Encodes a condition, which ends by returning its value, or by storing it in a register first when the
     * condition assigns a variable.
     */
    void condition(Expr condition) {
        writer.markConditionStart();
        if (condition instanceof Expr.SetReg set) {
            expr(set.value());
            writer.writeByte(Opcodes.SET_REG_RETURN);
            writer.writeByte(set.register());
        } else {
            expr(condition);
            writer.writeByte(Opcodes.RETURN_VALUE);
        }
    }

    /** Encodes a result; endpoints and errors carry their own terminating instruction. */
    void result(Expr result) {
        writer.markResultStart();
        expr(result);
        if (!(result instanceof Expr.ReturnEndpoint) && !(result instanceof Expr.ReturnError)) {
            writer.writeByte(Opcodes.RETURN_VALUE);
        }
    }

    private void expr(Expr expr) {
        switch (expr) {
            case Expr.Const c -> loadConst(c.value());
            case Expr.Reg r -> op(Opcodes.LOAD_REGISTER, r.register());
            case Expr.SetReg s -> {
                expr(s.value());
                op(Opcodes.SET_REGISTER, s.register());
            }
            case Expr.Not n -> unary(n.value(), Opcodes.NOT);
            case Expr.IsSet i -> unary(i.value(), Opcodes.ISSET);
            case Expr.IsTrue i -> unary(i.value(), Opcodes.IS_TRUE);
            case Expr.RegIsSet r -> op(Opcodes.TEST_REGISTER_ISSET, r.register());
            case Expr.RegNotSet r -> op(Opcodes.TEST_REGISTER_NOT_SET, r.register());
            case Expr.RegIsTrue r -> op(Opcodes.TEST_REGISTER_IS_TRUE, r.register());
            case Expr.RegIsFalse r -> op(Opcodes.TEST_REGISTER_IS_FALSE, r.register());
            case Expr.ListOf l -> {
                exprs(l.elements());
                switch (l.elements().length) {
                    case 0 -> writer.writeByte(Opcodes.LIST0);
                    case 1 -> writer.writeByte(Opcodes.LIST1);
                    case 2 -> writer.writeByte(Opcodes.LIST2);
                    default -> op(Opcodes.LISTN, l.elements().length);
                }
            }
            case Expr.MapOf m -> {
                entries(m.keys(), m.values());
                switch (m.keys().length) {
                    case 0 -> writer.writeByte(Opcodes.MAP0);
                    case 1 -> writer.writeByte(Opcodes.MAP1);
                    case 2 -> writer.writeByte(Opcodes.MAP2);
                    case 3 -> writer.writeByte(Opcodes.MAP3);
                    case 4 -> writer.writeByte(Opcodes.MAP4);
                    default -> op(Opcodes.MAPN, m.keys().length);
                }
            }
            case Expr.StructOf s -> {
                entries(s.keys(), s.values());
                op(Opcodes.STRUCTN, s.keys().length);
            }
            case Expr.Template t -> {
                exprs(t.parts());
                op(Opcodes.RESOLVE_TEMPLATE, t.parts().length);
            }
            case Expr.Call c -> {
                // The function is numbered before its arguments are encoded, so table order is first use.
                int index = functionIndex(c.function());
                exprs(c.arguments());
                writer.writeByte(switch (c.arguments().length) {
                    case 0 -> Opcodes.FN0;
                    case 1 -> Opcodes.FN1;
                    case 2 -> Opcodes.FN2;
                    case 3 -> Opcodes.FN3;
                    default -> Opcodes.FN;
                });
                writer.writeByte(index);
            }
            case Expr.GetProperty p -> {
                expr(p.target());
                writer.writeByte(Opcodes.GET_PROPERTY);
                writer.writeShort(writer.getConstantIndex(p.name()));
            }
            case Expr.GetPropertyReg p -> {
                op(Opcodes.GET_PROPERTY_REG, p.register());
                writer.writeShort(writer.getConstantIndex(p.name()));
            }
            case Expr.GetIndex i -> {
                expr(i.target());
                if (i.index() < 0) {
                    op(Opcodes.GET_NEGATIVE_INDEX, -i.index());
                } else {
                    op(Opcodes.GET_INDEX, i.index());
                }
            }
            case Expr.GetIndexReg i -> {
                if (i.index() < 0) {
                    op(Opcodes.GET_NEGATIVE_INDEX_REG, i.register());
                    writer.writeByte(-i.index());
                } else {
                    op(Opcodes.GET_INDEX_REG, i.register());
                    writer.writeByte(i.index());
                }
            }
            case Expr.Equals e -> binary(e.left(), e.right(), Opcodes.EQUALS);
            case Expr.BooleanEquals e -> binary(e.left(), e.right(), Opcodes.BOOLEAN_EQUALS);
            case Expr.StringEquals e -> binary(e.left(), e.right(), Opcodes.STRING_EQUALS);
            case Expr.StringEqualsRegConst s -> {
                op(Opcodes.STRING_EQUALS_REG_CONST, s.register());
                writer.writeShort(writer.getConstantIndex(s.expected()));
            }
            case Expr.Substring s -> {
                expr(s.value());
                writer.writeByte(Opcodes.SUBSTRING);
                writer.writeByte(s.start());
                writer.writeByte(s.end());
                writer.writeByte(s.reverse() ? 1 : 0);
            }
            case Expr.SubstringEquals s -> {
                op(Opcodes.SUBSTRING_EQ, s.register());
                writer.writeByte(s.start());
                writer.writeByte(s.end());
                writer.writeByte(s.reverse() ? 1 : 0);
                writer.writeShort(writer.getConstantIndex(s.expected()));
            }
            case Expr.IsValidHostLabel h -> binary(h.value(), h.allowDots(), Opcodes.IS_VALID_HOST_LABEL);
            case Expr.ParseUrl p -> unary(p.value(), Opcodes.PARSE_URL);
            case Expr.UriEncode u -> unary(u.value(), Opcodes.URI_ENCODE);
            case Expr.Split s -> {
                expr(s.value());
                expr(s.delimiter());
                expr(s.limit());
                writer.writeByte(Opcodes.SPLIT);
            }
            case Expr.SplitGet s -> {
                op(Opcodes.SPLIT_GET, s.register());
                writer.writeShort(writer.getConstantIndex(s.delimiter()));
                writer.writeByte(s.index());
            }
            case Expr.SelectBoolReg s -> {
                op(Opcodes.SELECT_BOOL_REG, s.register());
                writer.writeShort(writer.getConstantIndex(s.whenTrue()));
                writer.writeShort(writer.getConstantIndex(s.whenFalse()));
            }
            case Expr.Coalesce c -> {
                // Every option but the last jumps to the shared end when it is not null.
                String end = writer.createLabel();
                for (int i = 0; i < c.options().length - 1; i++) {
                    expr(c.options()[i]);
                    writer.writeByte(Opcodes.JNN_OR_POP);
                    writer.writeJumpPlaceholder(end);
                }
                expr(c.options()[c.options().length - 1]);
                writer.markLabel(end);
            }
            case Expr.Ite i -> {
                expr(i.condition());
                writer.writeByte(Opcodes.JMP_IF_FALSE);
                String whenFalse = writer.createLabel();
                writer.writeJumpPlaceholder(whenFalse);
                expr(i.whenTrue());
                writer.writeByte(Opcodes.JUMP);
                String end = writer.createLabel();
                writer.writeJumpPlaceholder(end);
                writer.markLabel(whenFalse);
                expr(i.whenFalse());
                writer.markLabel(end);
            }
            case Expr.BuildUri b -> {
                expr(b.host());
                expr(b.path());
                writer.writeByte(Opcodes.BUILD_URI);
                writer.writeShort(writer.getConstantIndex(b.scheme()));
            }
            case Expr.ReturnEndpoint r -> {
                if (r.headers() != null) {
                    expr(r.headers());
                }
                if (r.properties() != null) {
                    expr(r.properties());
                }
                expr(r.url());
                writer.writeByte(Opcodes.RETURN_ENDPOINT);
                writer.writeByte((r.headers() != null ? 1 : 0) | (r.properties() != null ? 2 : 0));
            }
            case Expr.ReturnError r -> unary(r.message(), Opcodes.RETURN_ERROR);
        }
    }

    private void exprs(Expr[] exprs) {
        for (Expr e : exprs) {
            expr(e);
        }
    }

    /** Map and struct entries are pushed value first, then key. */
    private void entries(String[] keys, Expr[] values) {
        for (int i = 0; i < keys.length; i++) {
            expr(values[i]);
            loadConst(keys[i]);
        }
    }

    private void unary(Expr value, byte opcode) {
        expr(value);
        writer.writeByte(opcode);
    }

    private void binary(Expr left, Expr right, byte opcode) {
        expr(left);
        expr(right);
        writer.writeByte(opcode);
    }

    private void op(byte opcode, int operand) {
        writer.writeByte(opcode);
        writer.writeByte(operand);
    }

    private void loadConst(Object value) {
        int index = writer.getConstantIndex(value);
        if (index < 256) {
            op(Opcodes.LOAD_CONST, index);
        } else {
            writer.writeByte(Opcodes.LOAD_CONST_W);
            writer.writeShort(index);
        }
    }

    private int functionIndex(RulesFunction fn) {
        String name = fn.getFunctionName();
        Integer index = functionIndices.get(name);
        if (index == null) {
            index = functions.size();
            functionIndices.put(name, index);
            functions.add(fn);
            writer.registerFunction(name);
        }
        return index;
    }
}
