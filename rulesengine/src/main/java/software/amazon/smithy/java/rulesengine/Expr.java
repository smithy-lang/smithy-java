/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

/**
 * The rules engine's intermediate representation of one condition or result.
 *
 * <p>Every program passes through this form, whatever its source, which is what keeps the rest of the
 * engine single-sourced:
 *
 * <pre>
 *   endpointBdd trait --ExprCompiler--+                  +--ExprLowering--> CompiledNode (evaluated)
 *                                     +--> Expr ---------+
 *   bytecode --------BytecodeDecoder--+                  +--BytecodeEncoder--> bytecode (serialized)
 * </pre>
 *
 * <ul>
 *     <li>{@link ExprCompiler} owns every compilation decision: register layout, and which shortcut form
 *     an expression takes (for example {@link RegIsSet} for {@code isSet(ref)}).</li>
 *     <li>{@link ExprLowering} owns evaluation-time specialization: it turns each node into the fastest
 *     {@link CompiledNode} for it.</li>
 *     <li>{@link BytecodeEncoder} and {@link BytecodeDecoder} are a lossless serialization of this form,
 *     with one node per instruction.</li>
 * </ul>
 *
 * <p>Register operands are register indices; nodes never refer to registers by name.
 */
sealed interface Expr {

    /**
     * One constant per expression type. {@link ExprLowering} switches on this instead of on the type: a
     * switch on an enum is plain bytecode, while a type-pattern switch bootstraps an {@code invokedynamic}
     * call site and generates a class the first time it runs. An enum switch with no {@code default} is
     * still checked for exhaustiveness.
     */
    enum Kind {
        CONST,
        REG,
        SET_REG,
        NOT,
        IS_SET,
        IS_TRUE,
        REG_IS_SET,
        REG_NOT_SET,
        REG_IS_TRUE,
        REG_IS_FALSE,
        LIST_OF,
        MAP_OF,
        STRUCT_OF,
        TEMPLATE,
        CALL,
        GET_PROPERTY,
        GET_PROPERTY_REG,
        GET_INDEX,
        GET_INDEX_REG,
        EQUALS,
        BOOLEAN_EQUALS,
        STRING_EQUALS,
        STRING_EQUALS_REG_CONST,
        SUBSTRING,
        SUBSTRING_EQUALS,
        IS_VALID_HOST_LABEL,
        PARSE_URL,
        URI_ENCODE,
        SPLIT,
        SPLIT_GET,
        SELECT_BOOL_REG,
        COALESCE,
        ITE,
        BUILD_URI,
        RETURN_ENDPOINT,
        RETURN_ERROR
    }

    /** @return this expression's kind, which must match its type. */
    Kind kind();

    /** A constant value: a string, boolean, number, list, map, or null. */
    record Const(Object value) implements Expr {
        @Override
        public Kind kind() {
            return Kind.CONST;
        }
    }

    /** Reads a register. */
    record Reg(int register) implements Expr {
        @Override
        public Kind kind() {
            return Kind.REG;
        }
    }

    /** Writes a value to a register and yields it. */
    record SetReg(int register, Expr value) implements Expr {
        @Override
        public Kind kind() {
            return Kind.SET_REG;
        }
    }

    record Not(Expr value) implements Expr {
        @Override
        public Kind kind() {
            return Kind.NOT;
        }
    }

    /** True if the value is not null. */
    record IsSet(Expr value) implements Expr {
        @Override
        public Kind kind() {
            return Kind.IS_SET;
        }
    }

    /** True if the value is {@link Boolean#TRUE}. */
    record IsTrue(Expr value) implements Expr {
        @Override
        public Kind kind() {
            return Kind.IS_TRUE;
        }
    }

    record RegIsSet(int register) implements Expr {
        @Override
        public Kind kind() {
            return Kind.REG_IS_SET;
        }
    }

    record RegNotSet(int register) implements Expr {
        @Override
        public Kind kind() {
            return Kind.REG_NOT_SET;
        }
    }

    record RegIsTrue(int register) implements Expr {
        @Override
        public Kind kind() {
            return Kind.REG_IS_TRUE;
        }
    }

    record RegIsFalse(int register) implements Expr {
        @Override
        public Kind kind() {
            return Kind.REG_IS_FALSE;
        }
    }

    record ListOf(Expr[] elements) implements Expr {
        @Override
        public Kind kind() {
            return Kind.LIST_OF;
        }
    }

    /** A map built with hashing; used for large records, headers, and properties. */
    record MapOf(String[] keys, Expr[] values) implements Expr {
        @Override
        public Kind kind() {
            return Kind.MAP_OF;
        }
    }

    /** A small record, read by linear scan. */
    record StructOf(String[] keys, Expr[] values) implements Expr {
        @Override
        public Kind kind() {
            return Kind.STRUCT_OF;
        }
    }

    /** String concatenation of the parts. */
    record Template(Expr[] parts) implements Expr {
        @Override
        public Kind kind() {
            return Kind.TEMPLATE;
        }
    }

    record Call(RulesFunction function, Expr[] arguments) implements Expr {
        @Override
        public Kind kind() {
            return Kind.CALL;
        }
    }

    record GetProperty(Expr target, String name) implements Expr {
        @Override
        public Kind kind() {
            return Kind.GET_PROPERTY;
        }
    }

    record GetPropertyReg(int register, String name) implements Expr {
        @Override
        public Kind kind() {
            return Kind.GET_PROPERTY_REG;
        }
    }

    /** Reads a list element; a negative index counts from the end. */
    record GetIndex(Expr target, int index) implements Expr {
        @Override
        public Kind kind() {
            return Kind.GET_INDEX;
        }
    }

    /** Reads an element of a list held in a register; a negative index counts from the end. */
    record GetIndexReg(int register, int index) implements Expr {
        @Override
        public Kind kind() {
            return Kind.GET_INDEX_REG;
        }
    }

    record Equals(Expr left, Expr right) implements Expr {
        @Override
        public Kind kind() {
            return Kind.EQUALS;
        }
    }

    record BooleanEquals(Expr left, Expr right) implements Expr {
        @Override
        public Kind kind() {
            return Kind.BOOLEAN_EQUALS;
        }
    }

    record StringEquals(Expr left, Expr right) implements Expr {
        @Override
        public Kind kind() {
            return Kind.STRING_EQUALS;
        }
    }

    record StringEqualsRegConst(int register, String expected) implements Expr {
        @Override
        public Kind kind() {
            return Kind.STRING_EQUALS_REG_CONST;
        }
    }

    record Substring(Expr value, int start, int end, boolean reverse) implements Expr {
        @Override
        public Kind kind() {
            return Kind.SUBSTRING;
        }
    }

    /** {@code stringEquals(coalesce(substring(register, start, end, reverse), ""), expected)}. */
    record SubstringEquals(int register, int start, int end, boolean reverse, String expected) implements Expr {
        @Override
        public Kind kind() {
            return Kind.SUBSTRING_EQUALS;
        }
    }

    record IsValidHostLabel(Expr value, Expr allowDots) implements Expr {
        @Override
        public Kind kind() {
            return Kind.IS_VALID_HOST_LABEL;
        }
    }

    record ParseUrl(Expr value) implements Expr {
        @Override
        public Kind kind() {
            return Kind.PARSE_URL;
        }
    }

    record UriEncode(Expr value) implements Expr {
        @Override
        public Kind kind() {
            return Kind.URI_ENCODE;
        }
    }

    record Split(Expr value, Expr delimiter, Expr limit) implements Expr {
        @Override
        public Kind kind() {
            return Kind.SPLIT;
        }
    }

    /** {@code split(register, delimiter, 0)#[index]}; a negative index counts from the end. */
    record SplitGet(int register, String delimiter, int index) implements Expr {
        @Override
        public Kind kind() {
            return Kind.SPLIT_GET;
        }
    }

    /** {@code ite(register, whenTrue, whenFalse)} with constant arms. */
    record SelectBoolReg(int register, Object whenTrue, Object whenFalse) implements Expr {
        @Override
        public Kind kind() {
            return Kind.SELECT_BOOL_REG;
        }
    }

    /** The first non-null option; the last one is the fallback. Always has at least two options. */
    record Coalesce(Expr[] options) implements Expr {
        @Override
        public Kind kind() {
            return Kind.COALESCE;
        }
    }

    record Ite(Expr condition, Expr whenTrue, Expr whenFalse) implements Expr {
        @Override
        public Kind kind() {
            return Kind.ITE;
        }
    }

    /** Builds a URI from a constant scheme and string-valued host and path. */
    record BuildUri(String scheme, Expr host, Expr path) implements Expr {
        @Override
        public Kind kind() {
            return Kind.BUILD_URI;
        }
    }

    /**
     * Returns an endpoint. {@code properties} and {@code headers} are null when the endpoint has none;
     * headers map each name to a {@link ListOf} of values.
     */
    record ReturnEndpoint(Expr url, Expr properties, Expr headers) implements Expr {
        @Override
        public Kind kind() {
            return Kind.RETURN_ENDPOINT;
        }
    }

    /**
     * Fails resolution with a message.
     *
     * @param message the error message.
     * @param position bytecode offset reported in the error, or -1 when the program has no bytecode.
     */
    record ReturnError(Expr message, int position) implements Expr {
        @Override
        public Kind kind() {
            return Kind.RETURN_ERROR;
        }
    }
}
