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

    /** A constant value: a string, boolean, number, list, map, or null. */
    record Const(Object value) implements Expr {}

    /** Reads a register. */
    record Reg(int register) implements Expr {}

    /** Writes a value to a register and yields it. */
    record SetReg(int register, Expr value) implements Expr {}

    record Not(Expr value) implements Expr {}

    /** True if the value is not null. */
    record IsSet(Expr value) implements Expr {}

    /** True if the value is {@link Boolean#TRUE}. */
    record IsTrue(Expr value) implements Expr {}

    record RegIsSet(int register) implements Expr {}

    record RegNotSet(int register) implements Expr {}

    record RegIsTrue(int register) implements Expr {}

    record RegIsFalse(int register) implements Expr {}

    record ListOf(Expr[] elements) implements Expr {}

    /** A map built with hashing; used for large records, headers, and properties. */
    record MapOf(String[] keys, Expr[] values) implements Expr {}

    /** A small record, read by linear scan. */
    record StructOf(String[] keys, Expr[] values) implements Expr {}

    /** String concatenation of the parts. */
    record Template(Expr[] parts) implements Expr {}

    record Call(RulesFunction function, Expr[] arguments) implements Expr {}

    record GetProperty(Expr target, String name) implements Expr {}

    record GetPropertyReg(int register, String name) implements Expr {}

    /** Reads a list element; a negative index counts from the end. */
    record GetIndex(Expr target, int index) implements Expr {}

    /** Reads an element of a list held in a register; a negative index counts from the end. */
    record GetIndexReg(int register, int index) implements Expr {}

    record Equals(Expr left, Expr right) implements Expr {}

    record BooleanEquals(Expr left, Expr right) implements Expr {}

    record StringEquals(Expr left, Expr right) implements Expr {}

    record StringEqualsRegConst(int register, String expected) implements Expr {}

    record Substring(Expr value, int start, int end, boolean reverse) implements Expr {}

    /** {@code stringEquals(coalesce(substring(register, start, end, reverse), ""), expected)}. */
    record SubstringEquals(int register, int start, int end, boolean reverse, String expected) implements Expr {}

    record IsValidHostLabel(Expr value, Expr allowDots) implements Expr {}

    record ParseUrl(Expr value) implements Expr {}

    record UriEncode(Expr value) implements Expr {}

    record Split(Expr value, Expr delimiter, Expr limit) implements Expr {}

    /** {@code split(register, delimiter, 0)#[index]}; a negative index counts from the end. */
    record SplitGet(int register, String delimiter, int index) implements Expr {}

    /** {@code ite(register, whenTrue, whenFalse)} with constant arms. */
    record SelectBoolReg(int register, Object whenTrue, Object whenFalse) implements Expr {}

    /** The first non-null option; the last one is the fallback. Always has at least two options. */
    record Coalesce(Expr[] options) implements Expr {}

    record Ite(Expr condition, Expr whenTrue, Expr whenFalse) implements Expr {}

    /** Builds a URI from a constant scheme and string-valued host and path. */
    record BuildUri(String scheme, Expr host, Expr path) implements Expr {}

    /**
     * Returns an endpoint. {@code properties} and {@code headers} are null when the endpoint has none;
     * headers map each name to a {@link ListOf} of values.
     */
    record ReturnEndpoint(Expr url, Expr properties, Expr headers) implements Expr {}

    /**
     * Fails resolution with a message.
     *
     * @param message the error message.
     * @param position bytecode offset reported in the error, or -1 when the program has no bytecode.
     */
    record ReturnError(Expr message, int position) implements Expr {}
}
