/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import java.util.Arrays;

/**
 * Decodes the stack bytecode of one condition or result back into {@link Expr}, the inverse of
 * {@link BytecodeEncoder}.
 *
 * <p>An instruction stream is a post-order walk of an expression tree whose only control flow is the
 * structured {@code coalesce} ({@code JNN_OR_POP}) and {@code ite} ({@code JMP_IF_FALSE} plus {@code JUMP})
 * idioms, so the tree is recovered by simulating the operand stack symbolically, pushing nodes instead of
 * values, and recursing into the two structured branch forms.
 *
 * <p>Every opcode {@link BytecodeWriter} can emit is supported. A stream this cannot decode is malformed or
 * came from a newer writer, and decoding fails rather than degrading silently.
 */
final class BytecodeDecoder {

    private final byte[] code;
    private final Object[] constantPool;
    private final RulesFunction[] functions;

    /**
     * Target of the {@code JUMP} that ended the most recent {@link #decode(int, int)} call, or -1 if that
     * call ended some other way. The {@code JMP_IF_FALSE} handler reads it straight after recursing into the
     * true arm, to learn where the two arms rejoin. It has to cross a recursive call, from the callee that
     * consumed the {@code JUMP} back to the caller, so it cannot be a local. Decoding is strictly nested,
     * and each decode uses a fresh decoder, so a field is safe.
     */
    private int pendingJumpTarget = -1;

    /** Set when decoding reaches an instruction that ends a condition or result. */
    private boolean terminated;

    BytecodeDecoder(byte[] code, Object[] constantPool, RulesFunction[] functions) {
        this.code = code;
        this.constantPool = constantPool;
        this.functions = functions;
    }

    /**
     * Decodes the condition or result starting at the given offset.
     *
     * @param start offset of the first instruction.
     * @return the expression, never null.
     * @throws IllegalArgumentException if the instruction stream cannot be decoded.
     */
    Expr decode(int start) {
        Expr expr = decode(start, code.length);
        if (expr == null) {
            throw new IllegalArgumentException("program did not reduce to a single value");
        }
        return expr;
    }

    /**
     * Decodes the condition or result starting at the given offset if it ends within {@code maxBytes},
     * which bounds the work to a few instructions.
     *
     * @param start offset of the first instruction.
     * @param maxBytes most bytes the instructions may span, including the terminating instruction.
     * @return the expression, or null if it is longer or cannot be decoded.
     */
    Expr decodeWithin(int start, int maxBytes) {
        terminated = false;
        try {
            Expr expr = decode(start, Math.min(code.length, start + maxBytes));
            return terminated ? expr : null;
        } catch (RuntimeException e) {
            // Left for compileCondition to report when the condition is first evaluated.
            return null;
        }
    }

    /**
     * Decodes {@code [start, limit)} with a fresh symbolic stack, returning the single value it leaves
     * behind. Stops early at a terminator instruction or at a {@code JUMP}. Operands are read through
     * {@link Opcodes#operandWidths}, and an instruction that runs past the range ends decoding.
     */
    private Expr decode(int start, int limit) {
        var stack = new ExprStack(Math.max(4, Math.min(16, (limit - start) >>> 2)));
        int pc = start;
        pendingJumpTarget = -1;

        while (pc < limit) {
            int at = pc;
            int opcode = code[at] & 0xFF;
            int length = Opcodes.instructionLength(opcode);
            if (length < 0 || at + length > limit) {
                return null;
            }
            pc = at + length;
            switch (opcode) {
                case Opcodes.LOAD_CONST, Opcodes.LOAD_CONST_W -> stack.push(new Expr.Const(constant(at, 0)));
                case Opcodes.SET_REGISTER -> stack.push(new Expr.SetReg(op(at, 0), stack.pop()));
                case Opcodes.LOAD_REGISTER -> stack.push(new Expr.Reg(op(at, 0)));
                case Opcodes.NOT -> stack.push(new Expr.Not(stack.pop()));
                case Opcodes.ISSET -> stack.push(new Expr.IsSet(stack.pop()));
                case Opcodes.IS_TRUE -> stack.push(new Expr.IsTrue(stack.pop()));
                case Opcodes.TEST_REGISTER_ISSET -> stack.push(new Expr.RegIsSet(op(at, 0)));
                case Opcodes.TEST_REGISTER_NOT_SET -> stack.push(new Expr.RegNotSet(op(at, 0)));
                case Opcodes.TEST_REGISTER_IS_TRUE -> stack.push(new Expr.RegIsTrue(op(at, 0)));
                case Opcodes.TEST_REGISTER_IS_FALSE -> stack.push(new Expr.RegIsFalse(op(at, 0)));

                case Opcodes.LIST0 -> stack.push(new Expr.ListOf(new Expr[0]));
                case Opcodes.LIST1 -> stack.push(new Expr.ListOf(stack.drain(1)));
                case Opcodes.LIST2 -> stack.push(new Expr.ListOf(stack.drain(2)));
                case Opcodes.LISTN -> stack.push(new Expr.ListOf(stack.drain(op(at, 0))));

                case Opcodes.MAP0 -> stack.push(map(stack, 0));
                case Opcodes.MAP1 -> stack.push(map(stack, 1));
                case Opcodes.MAP2 -> stack.push(map(stack, 2));
                case Opcodes.MAP3 -> stack.push(map(stack, 3));
                case Opcodes.MAP4 -> stack.push(map(stack, 4));
                case Opcodes.MAPN -> stack.push(map(stack, op(at, 0)));
                case Opcodes.STRUCTN -> {
                    int size = op(at, 0);
                    var keys = new String[size];
                    var values = new Expr[size];
                    entries(stack, keys, values);
                    stack.push(new Expr.StructOf(keys, values));
                }

                case Opcodes.RESOLVE_TEMPLATE -> stack.push(new Expr.Template(stack.drain(op(at, 0))));

                case Opcodes.FN0 -> stack.push(new Expr.Call(fn(op(at, 0)), new Expr[0]));
                case Opcodes.FN1 -> stack.push(new Expr.Call(fn(op(at, 0)), stack.drain(1)));
                case Opcodes.FN2 -> stack.push(new Expr.Call(fn(op(at, 0)), stack.drain(2)));
                case Opcodes.FN3 -> stack.push(new Expr.Call(fn(op(at, 0)), stack.drain(3)));
                case Opcodes.FN -> {
                    var fn = fn(op(at, 0));
                    stack.push(new Expr.Call(fn, stack.drain(fn.getArgumentCount())));
                }

                case Opcodes.GET_PROPERTY -> stack.push(new Expr.GetProperty(stack.pop(), string(at, 0)));
                case Opcodes.GET_PROPERTY_REG -> stack.push(new Expr.GetPropertyReg(op(at, 0), string(at, 1)));
                case Opcodes.GET_INDEX -> stack.push(new Expr.GetIndex(stack.pop(), op(at, 0)));
                case Opcodes.GET_NEGATIVE_INDEX -> stack.push(new Expr.GetIndex(stack.pop(), -op(at, 0)));
                case Opcodes.GET_INDEX_REG -> stack.push(new Expr.GetIndexReg(op(at, 0), op(at, 1)));
                case Opcodes.GET_NEGATIVE_INDEX_REG -> stack.push(new Expr.GetIndexReg(op(at, 0), -op(at, 1)));

                case Opcodes.EQUALS -> {
                    var right = stack.pop();
                    stack.push(new Expr.Equals(stack.pop(), right));
                }
                case Opcodes.BOOLEAN_EQUALS -> {
                    var right = stack.pop();
                    stack.push(new Expr.BooleanEquals(stack.pop(), right));
                }
                case Opcodes.STRING_EQUALS -> {
                    var right = stack.pop();
                    stack.push(new Expr.StringEquals(stack.pop(), right));
                }
                case Opcodes.STRING_EQUALS_REG_CONST ->
                    stack.push(new Expr.StringEqualsRegConst(op(at, 0), string(at, 1)));
                case Opcodes.SUBSTRING ->
                    stack.push(new Expr.Substring(stack.pop(), op(at, 0), op(at, 1), op(at, 2) != 0));
                case Opcodes.SUBSTRING_EQ -> stack.push(new Expr.SubstringEquals(op(at, 0),
                        op(at, 1),
                        op(at, 2),
                        (op(at, 3) & 0x01) != 0,
                        string(at, 4)));
                case Opcodes.IS_VALID_HOST_LABEL -> {
                    var allowDots = stack.pop();
                    stack.push(new Expr.IsValidHostLabel(stack.pop(), allowDots));
                }
                case Opcodes.PARSE_URL -> stack.push(new Expr.ParseUrl(stack.pop()));
                case Opcodes.URI_ENCODE -> stack.push(new Expr.UriEncode(stack.pop()));
                case Opcodes.SPLIT -> {
                    var limitArg = stack.pop();
                    var delimiter = stack.pop();
                    stack.push(new Expr.Split(stack.pop(), delimiter, limitArg));
                }
                // The element index is signed, so negative indexes count from the end.
                case Opcodes.SPLIT_GET ->
                    stack.push(new Expr.SplitGet(op(at, 0), string(at, 1), (byte) op(at, 2)));
                case Opcodes.SELECT_BOOL_REG ->
                    stack.push(new Expr.SelectBoolReg(op(at, 0), constant(at, 1), constant(at, 2)));
                case Opcodes.BUILD_URI -> {
                    var path = stack.pop();
                    stack.push(new Expr.BuildUri(string(at, 0), stack.pop(), path));
                }

                // coalesce(a, b, ...): the options after this one are the self-contained range up to the
                // shared join label, so decoding that range yields the fallback expression.
                case Opcodes.JNN_OR_POP -> {
                    int target = pc + op(at, 0);
                    if (target > limit) {
                        return null;
                    }
                    var preferred = stack.pop();
                    var fallback = decode(pc, target);
                    if (fallback == null) {
                        return null;
                    }
                    pendingJumpTarget = -1;
                    stack.push(new Expr.Coalesce(new Expr[] {preferred, fallback}));
                    pc = target;
                }

                // ite(c, t, f): the true arm runs to an unconditional JUMP over the false arm, and that jump's
                // target marks where both arms rejoin.
                case Opcodes.JMP_IF_FALSE -> {
                    int falseTarget = pc + op(at, 0);
                    if (falseTarget > limit) {
                        return null;
                    }
                    var condition = stack.pop();
                    var whenTrue = decode(pc, falseTarget);
                    int endTarget = pendingJumpTarget;
                    if (whenTrue == null || endTarget < falseTarget || endTarget > limit) {
                        return null;
                    }
                    var whenFalse = decode(falseTarget, endTarget);
                    if (whenFalse == null) {
                        return null;
                    }
                    stack.push(new Expr.Ite(condition, whenTrue, whenFalse));
                    pc = endTarget;
                    pendingJumpTarget = -1;
                }

                case Opcodes.JUMP -> {
                    // Ends the true arm of an ite; report where it lands and hand back the arm's value.
                    pendingJumpTarget = pc + op(at, 0);
                    return stack.single();
                }

                case Opcodes.RETURN_VALUE -> {
                    terminated = true;
                    return stack.single();
                }
                case Opcodes.SET_REG_RETURN -> {
                    terminated = true;
                    var value = stack.single();
                    return value == null ? null : new Expr.SetReg(op(at, 0), value);
                }
                case Opcodes.RETURN_ERROR -> {
                    terminated = true;
                    // The position reported is the offset just past the opcode.
                    var message = stack.single();
                    return message == null ? null : new Expr.ReturnError(message, at + 1);
                }
                case Opcodes.RETURN_ENDPOINT -> {
                    terminated = true;
                    int packed = op(at, 0);
                    var url = stack.pop();
                    var properties = (packed & 2) != 0 ? stack.pop() : null;
                    var headers = (packed & 1) != 0 ? stack.pop() : null;
                    return stack.isEmpty() ? new Expr.ReturnEndpoint(url, properties, headers) : null;
                }

                default -> {
                    return null;
                }
            }
        }

        // Ran off the end of the range without a terminator: valid only for a coalesce or ite arm, which
        // leaves exactly its value behind.
        return stack.single();
    }

    private int op(int at, int index) {
        return Opcodes.operand(code, at, index);
    }

    private Object constant(int at, int index) {
        return constantPool[op(at, index)];
    }

    private String string(int at, int index) {
        int constantIndex = op(at, index);
        if (constantPool[constantIndex] instanceof String s) {
            return s;
        }
        throw new IllegalArgumentException("Expected a string constant at " + constantIndex);
    }

    private RulesFunction fn(int index) {
        if (functions == null || index >= functions.length) {
            throw new IllegalArgumentException("Unknown function index " + index);
        }
        return functions[index];
    }

    private Expr.MapOf map(ExprStack stack, int size) {
        var keys = new String[size];
        var values = new Expr[size];
        entries(stack, keys, values);
        return new Expr.MapOf(keys, values);
    }

    /** Pops {@code keys.length} value-then-key entries, filling both arrays in push order. */
    private static void entries(ExprStack stack, String[] keys, Expr[] values) {
        for (int i = keys.length - 1; i >= 0; i--) {
            if (!(stack.pop() instanceof Expr.Const(String key))) {
                throw new IllegalArgumentException("Map key is not a string constant");
            }
            keys[i] = key;
            values[i] = stack.pop();
        }
    }

    /** Minimal symbolic operand stack. */
    private static final class ExprStack {
        private Expr[] values;
        private int size;

        ExprStack(int capacity) {
            values = new Expr[capacity];
        }

        void push(Expr expr) {
            if (size == values.length) {
                values = Arrays.copyOf(values, values.length * 2);
            }
            values[size++] = expr;
        }

        Expr pop() {
            if (size == 0) {
                throw new IllegalArgumentException("Symbolic stack underflow");
            }
            return values[--size];
        }

        /** Removes the top {@code count} entries and returns them in push order. */
        Expr[] drain(int count) {
            if (count > size) {
                throw new IllegalArgumentException("Symbolic stack underflow");
            }
            size -= count;
            return Arrays.copyOfRange(values, size, size + count);
        }

        /** The only value on the stack, or null if there is not exactly one. */
        Expr single() {
            return size == 1 ? values[0] : null;
        }

        boolean isEmpty() {
            return size == 0;
        }
    }
}
