/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.AALOAD;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.AASTORE;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.ACC_FINAL;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.ACC_PRIVATE;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.ACC_PUBLIC;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.ACC_STATIC;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.ACC_SUPER;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.ACONST_NULL;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.ALOAD;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.ARETURN;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.ASTORE;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.ATHROW;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.CHECKCAST;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.DUP;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.GETFIELD;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.GETSTATIC;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.GOTO;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.IADD;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.ICONST_0;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.ICONST_1;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.ICONST_M1;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.IFEQ;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.IFNE;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.IFNONNULL;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.IFNULL;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.ILOAD;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.INVOKEINTERFACE;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.INVOKESPECIAL;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.INVOKESTATIC;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.INVOKEVIRTUAL;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.ISTORE;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.IXOR;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.LAND;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.LCMP;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.LCONST_0;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.LLOAD;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.LOR;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.LSTORE;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.NEW;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.PUTFIELD;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.PUTSTATIC;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.RETURN;
import static software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Opcodes.V17;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import software.amazon.smithy.java.codecs.commons.CompactStringAccess;
import software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.ClassWriter;
import software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.Label;
import software.amazon.smithy.java.codecs.commons.internal.codegen.classfile.MethodVisitor;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.rulesengine.logic.bdd.Bdd;

/**
 * Prototype: emits a class implementing {@link GeneratedRules} as bytecode, walking the whole BDD as code.
 *
 * <p>Each BDD node tests its condition inline and branches straight to the next node or result. The common
 * expressions (register tests, string and substring comparisons, function calls, property and index reads,
 * host label checks, URL templates) are emitted directly. Rarer ones evaluate the {@link CompiledNode} the
 * tree runtime would build for them, held in a static field, so they behave exactly as the tree does.
 *
 * <p>Runtime objects (functions, constants, context keys, nodes) reach the class as hidden-class data and
 * live in {@code static final} fields, which HotSpot treats as constants.
 */
final class ClassEmitter {

    private static final String PKG = "software/amazon/smithy/java/rulesengine/";
    private static final String EV = PKG + "RulesEvaluator";
    private static final String SUPPORT = PKG + "GeneratedSupport";
    private static final String UTILS = PKG + "EndpointUtils";
    private static final String NODE = PKG + "CompiledNode";
    private static final String OBJECT = "java/lang/Object";
    private static final String STRING = "java/lang/String";
    private static final String BOOLEAN = "java/lang/Boolean";
    private static final String ENDPOINT = "software/amazon/smithy/java/endpoints/Endpoint";
    private static final String URI = "software/amazon/smithy/java/io/uri/SmithyUri";
    private static final String D_EV = "L" + EV + ";";
    private static final String D_OBJ = "Ljava/lang/Object;";
    private static final String D_STR = "Ljava/lang/String;";
    private static final String D_URI = "L" + URI + ";";
    private static final String WALK_DESC = "(" + D_EV + "[Ljava/lang/Object;)L" + ENDPOINT + ";";

    /** Instruction budget for one generated method, keeping it well under HotSpot's 8000-byte JIT limit. */
    private static final int METHOD_BUDGET = 1200;

    /** The static type of a value left on the operand stack. */
    private enum Kind {
        /** An int, 0 or 1. */
        BOOL,
        /** A String, possibly null. */
        STRING,
        /** A SmithyUri. */
        URI,
        /** Any reference, possibly null. */
        OBJECT
    }

    private record Local(int slot, Kind kind) {}

    private final ExprCompiler compiler;
    private final int[] bddNodes;
    private final int rootRef;
    private final Map<String, Function<Context, Object>> providers;
    private final PropertyPlan.Interner interner = new PropertyPlan.Interner();
    private final String className;
    private final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);

    private final List<Object> data = new ArrayList<>();
    private final List<String> dataTypes = new ArrayList<>();
    private final Map<Object, Integer> dataIndex = new IdentityHashMap<>();

    private final Map<Integer, String> nodeMethods = new HashMap<>();
    private final ArrayDeque<Integer> pendingNodes = new ArrayDeque<>();
    private int[] inDegree;

    // State for the method being emitted.
    private MethodVisitor mv;
    private int nextLocal;
    private int size;
    private Map<Integer, Local> known = new HashMap<>();

    ClassEmitter(
            String className,
            ExprCompiler compiler,
            int[] bddNodes,
            int rootRef,
            Map<String, Function<Context, Object>> providers
    ) {
        this.className = className;
        this.compiler = compiler;
        this.bddNodes = bddNodes;
        this.rootRef = rootRef;
        this.providers = providers;
    }

    /** The class data, in the order the static fields read it. */
    List<Object> data() {
        return data;
    }

    byte[] emit() {
        writer.visit(V17,
                ACC_PUBLIC | ACC_FINAL | ACC_SUPER,
                className,
                null,
                OBJECT,
                new String[] {PKG + "GeneratedRules"});
        constructor();
        walk();
        fill(compiler.registerDefinitions());
        // Last, once every method has named the data it needs.
        staticInit();
        writer.visitEnd();
        return writer.toByteArray();
    }

    // ---------------------------------------------------------------------------------------------
    // Class structure
    // ---------------------------------------------------------------------------------------------

    private void constructor() {
        begin(ACC_PUBLIC, "<init>", "()V", 1);
        op(ALOAD, 0);
        mv.visitMethodInsn(INVOKESPECIAL, OBJECT, "<init>", "()V", false);
        mv.visitInsn(RETURN);
        end();
    }

    /** Reads each data field from the hidden-class data. */
    private void staticInit() {
        for (int i = 0; i < data.size(); i++) {
            writer.visitField(ACC_PRIVATE | ACC_STATIC | ACC_FINAL, "D" + i, "L" + dataTypes.get(i) + ";", null, null);
        }
        begin(ACC_STATIC, "<clinit>", "()V", 0);
        for (int i = 0; i < data.size(); i++) {
            mv.visitMethodInsn(INVOKESTATIC,
                    "java/lang/invoke/MethodHandles",
                    "lookup",
                    "()Ljava/lang/invoke/MethodHandles$Lookup;",
                    false);
            mv.visitLdcInsn("_");
            mv.visitLdcInsn(Object.class);
            mv.visitLdcInsn(i);
            mv.visitMethodInsn(INVOKESTATIC,
                    "java/lang/invoke/MethodHandles",
                    "classDataAt",
                    "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;I)Ljava/lang/Object;",
                    false);
            if (!dataTypes.get(i).equals(OBJECT)) {
                mv.visitTypeInsn(CHECKCAST, dataTypes.get(i));
            }
            mv.visitFieldInsn(PUTSTATIC, className, "D" + i, "L" + dataTypes.get(i) + ";");
        }
        mv.visitInsn(RETURN);
        end();
    }

    /** Pushes a runtime object, read from the static field holding it. */
    private void data(Object value, String type) {
        Integer index = dataIndex.get(value);
        if (index == null) {
            index = data.size();
            data.add(value);
            dataTypes.add(type);
            dataIndex.put(value, index);
        }
        mv.visitFieldInsn(GETSTATIC, className, "D" + index, "L" + dataTypes.get(index) + ";");
        size++;
    }

    private void begin(int access, String name, String descriptor, int firstLocal) {
        mv = writer.visitMethod(access, name, descriptor, null, null);
        mv.visitCode();
        nextLocal = firstLocal;
        size = 0;
        known = new HashMap<>();
    }

    private void end() {
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        mv = null;
    }

    // ---------------------------------------------------------------------------------------------
    // BDD walk
    // ---------------------------------------------------------------------------------------------

    private void walk() {
        int nodeCount = bddNodes.length / 3;
        inDegree = new int[nodeCount];
        countReferences(rootRef, new boolean[nodeCount]);

        begin(ACC_PUBLIC, "evaluate", "(" + D_EV + ")L" + ENDPOINT + ";", 2);
        op(ALOAD, 1);
        op(ALOAD, 1);
        mv.visitFieldInsn(GETFIELD, EV, "registers", "[Ljava/lang/Object;");
        mv.visitMethodInsn(INVOKESTATIC, className, "root", WALK_DESC, false);
        mv.visitInsn(ARETURN);
        end();

        begin(ACC_PRIVATE | ACC_STATIC, "root", WALK_DESC, 2);
        branch(rootRef);
        end();

        for (int i = 0; i < compiler.resultCount(); i++) {
            begin(ACC_PRIVATE | ACC_STATIC, "result" + i, WALK_DESC, 2);
            op(ALOAD, 0);
            ldc(i);
            mv.visitFieldInsn(PUTFIELD, EV, "resultIndex", "I");
            result(compiler.result(i));
            end();
        }
        while (!pendingNodes.isEmpty()) {
            int ref = pendingNodes.poll();
            begin(ACC_PRIVATE | ACC_STATIC, nodeMethods.get(ref), WALK_DESC, 2);
            emitNode(ref);
            end();
        }
    }

    private void countReferences(int ref, boolean[] visited) {
        if (!Bdd.isNodeReference(ref)) {
            return;
        }
        int node = Math.abs(ref) - 1;
        inDegree[node]++;
        if (!visited[node]) {
            visited[node] = true;
            countReferences(bddNodes[node * 3 + 1], visited);
            countReferences(bddNodes[node * 3 + 2], visited);
        }
    }

    /** The method for a node reference, queueing it if it is new. */
    private String nodeMethod(int ref) {
        String name = nodeMethods.get(ref);
        if (name == null) {
            name = (ref < 0 ? "m" : "n") + (Math.abs(ref) - 1);
            nodeMethods.put(ref, name);
            pendingNodes.add(ref);
        }
        return name;
    }

    /** Returns the result a reference leads to. */
    private void branch(int ref) {
        if (!Bdd.isNodeReference(ref)) {
            int resultId = ref - Bdd.RESULT_OFFSET;
            if (resultId < 0) {
                mv.visitInsn(ACONST_NULL);
            } else {
                op(ALOAD, 0);
                op(ALOAD, 1);
                mv.visitMethodInsn(INVOKESTATIC, className, "result" + resultId, WALK_DESC, false);
            }
            mv.visitInsn(ARETURN);
            size += 2;
        } else if (inDegree[Math.abs(ref) - 1] == 1 && size < METHOD_BUDGET) {
            emitNode(ref);
        } else {
            op(ALOAD, 0);
            op(ALOAD, 1);
            mv.visitMethodInsn(INVOKESTATIC, className, nodeMethod(ref), WALK_DESC, false);
            mv.visitInsn(ARETURN);
            size += 2;
        }
    }

    /** Tests a node's condition and branches to its high or low reference; a complemented reference swaps them. */
    private void emitNode(int ref) {
        int node = Math.abs(ref) - 1;
        int condition = bddNodes[node * 3];
        int high = bddNodes[node * 3 + 1];
        int low = bddNodes[node * 3 + 2];
        if (ref < 0) {
            int swap = high;
            high = low;
            low = swap;
        }
        toBool(emit(compiler.condition(condition)));
        Label lowLabel = new Label();
        jump(IFEQ, lowLabel);
        var saved = known;
        known = new HashMap<>(known);
        branch(high);
        known = saved;
        mv.visitLabel(lowLabel);
        branch(low);
    }

    // ---------------------------------------------------------------------------------------------
    // Register filler
    // ---------------------------------------------------------------------------------------------

    /**
     * The register filler as straight-line code, matching {@link RegisterFiller}: each builtin the parameters
     * did not supply is read from the context by a constant key (or its provider), falling back to its
     * default, and then one mask test rejects a missing required parameter. Locals: this, r, c, filled (2).
     */
    private void fill(RegisterDefinition[] definitions) {
        begin(ACC_PUBLIC, "fill", "([Ljava/lang/Object;Lsoftware/amazon/smithy/java/context/Context;J)V", 5);
        if (definitions.length >= 64) {
            throwNew("java/lang/UnsupportedOperationException");
            end();
            return;
        }
        Object[] template = RulesProgram.createRegisterTemplate(definitions);
        int[] builtins = RulesProgram.findBuiltinIndices(definitions);
        // Key builtins first, then provider builtins, as RegisterFiller orders them.
        for (boolean keys : new boolean[] {true, false}) {
            for (int index : builtins) {
                RegisterDefinition def = definitions[index];
                if (template[index] != null || (def.builtinKey() != null) != keys) {
                    continue;
                }
                long bit = 1L << index;
                Label skip = new Label();
                op(LLOAD, 3);
                ldc(bit);
                mv.visitInsn(LAND);
                mv.visitInsn(LCONST_0);
                mv.visitInsn(LCMP);
                jump(IFNE, skip);
                if (keys) {
                    op(ALOAD, 2);
                    data(def.builtinKey(), "software/amazon/smithy/java/context/Context$Key");
                    mv.visitMethodInsn(INVOKEINTERFACE,
                            "software/amazon/smithy/java/context/Context",
                            "get",
                            "(Lsoftware/amazon/smithy/java/context/Context$Key;)Ljava/lang/Object;",
                            true);
                } else {
                    var provider = providers.get(def.builtin());
                    if (provider == null) {
                        throw new IllegalStateException("Missing builtin provider: " + def.builtin());
                    }
                    data(provider, "java/util/function/Function");
                    op(ALOAD, 2);
                    mv.visitMethodInsn(INVOKEINTERFACE,
                            "java/util/function/Function",
                            "apply",
                            "(Ljava/lang/Object;)Ljava/lang/Object;",
                            true);
                }
                int value = nextLocal++;
                op(ASTORE, value);
                Label absent = new Label();
                op(ALOAD, value);
                jump(IFNULL, absent);
                storeRegisterAndMark(index, bit, () -> op(ALOAD, value));
                jump(GOTO, skip);
                mv.visitLabel(absent);
                if (def.defaultValue() != null) {
                    storeRegisterAndMark(index, bit, () -> constant(def.defaultValue()));
                }
                mv.visitLabel(skip);
            }
        }
        long required = 0;
        for (int index : RulesProgram.findRequiredIndicesWithoutDefaultsOrBuiltins(definitions)) {
            required |= 1L << index;
        }
        if (required != 0) {
            op(LLOAD, 3);
            ldc(required);
            data(definitions, OBJECT);
            mv.visitMethodInsn(INVOKESTATIC, SUPPORT, "checkRequired", "(JJLjava/lang/Object;)V", false);
        }
        mv.visitInsn(RETURN);
        end();
    }

    private void storeRegisterAndMark(int index, long bit, Runnable pushValue) {
        op(ALOAD, 1);
        ldc(index);
        pushValue.run();
        mv.visitInsn(AASTORE);
        op(LLOAD, 3);
        ldc(bit);
        mv.visitInsn(LOR);
        op(LSTORE, 3);
    }

    // ---------------------------------------------------------------------------------------------
    // Results
    // ---------------------------------------------------------------------------------------------

    private void result(Expr expr) {
        switch (expr) {
            case Expr.Const c when c.value() == null -> {
                mv.visitInsn(ACONST_NULL);
                mv.visitInsn(ARETURN);
            }
            case Expr.ReturnError e -> {
                toStr(emit(e.message()));
                int message = nextLocal++;
                op(ASTORE, message);
                mv.visitTypeInsn(NEW, PKG + "RulesEvaluationError");
                mv.visitInsn(DUP);
                op(ALOAD, message);
                mv.visitInsn(ICONST_M1);
                mv.visitMethodInsn(INVOKESPECIAL,
                        PKG + "RulesEvaluationError",
                        "<init>",
                        "(Ljava/lang/String;I)V",
                        false);
                mv.visitInsn(ATHROW);
            }
            case Expr.ReturnEndpoint e -> {
                Kind url = emit(e.url());
                if (url == Kind.STRING) {
                    int s = nextLocal++;
                    op(ASTORE, s);
                    op(ALOAD, 0);
                    mv.visitFieldInsn(GETFIELD, EV, "uriFactory", "L" + PKG + "UriFactory;");
                    op(ALOAD, s);
                    mv.visitMethodInsn(INVOKEVIRTUAL,
                            PKG + "UriFactory",
                            "createUri",
                            "(" + D_STR + ")" + D_URI,
                            false);
                } else if (url != Kind.URI) {
                    toObj(url);
                    int o = nextLocal++;
                    op(ASTORE, o);
                    op(ALOAD, 0);
                    op(ALOAD, o);
                    mv.visitMethodInsn(INVOKESTATIC, SUPPORT, "toUri", "(" + D_EV + D_OBJ + ")" + D_URI, false);
                }
                int uri = nextLocal++;
                op(ASTORE, uri);
                op(ALOAD, 0);
                mv.visitFieldInsn(GETFIELD, EV, "endpointFactory", "L" + PKG + "EndpointFactory;");
                op(ALOAD, 0);
                mv.visitFieldInsn(GETFIELD, EV, "resultIndex", "I");
                op(ALOAD, uri);
                op(ALOAD, 0);
                mv.visitMethodInsn(INVOKEVIRTUAL,
                        PKG + "EndpointFactory",
                        "create",
                        "(I" + D_URI + D_EV + ")L" + ENDPOINT + ";",
                        false);
                mv.visitInsn(ARETURN);
            }
            default -> {
                toObj(emit(expr));
                mv.visitTypeInsn(CHECKCAST, ENDPOINT);
                mv.visitInsn(ARETURN);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Expressions: each pushes one value and returns its kind. Locals: ev = 0, r = 1.
    // ---------------------------------------------------------------------------------------------

    private Kind emit(Expr expr) {
        size++;
        return switch (expr) {
            case Expr.Const c -> constant(c.value());
            case Expr.Reg r -> register(r.register());
            case Expr.SetReg s -> setRegister(s);
            case Expr.Not n -> {
                Kind v = emit(n.value());
                if (v == Kind.BOOL) {
                    mv.visitInsn(ICONST_1);
                    mv.visitInsn(IXOR);
                } else {
                    toObj(v);
                    support("isFalse");
                }
                yield Kind.BOOL;
            }
            case Expr.IsSet i -> {
                toObj(emit(i.value()));
                support("notNull");
                yield Kind.BOOL;
            }
            case Expr.IsTrue i -> {
                Kind v = emit(i.value());
                if (v != Kind.BOOL) {
                    toObj(v);
                    support("isTrue");
                }
                yield Kind.BOOL;
            }
            case Expr.RegIsSet r -> registerTest(r.register(), "notNull");
            case Expr.RegNotSet r -> registerTest(r.register(), "isNull");
            case Expr.RegIsTrue r -> registerTest(r.register(), "isTrue");
            case Expr.RegIsFalse r -> registerTest(r.register(), "isFalse");
            case Expr.Call c when c.arguments().length <= 3 -> call(c);
            case Expr.GetProperty p -> {
                toObj(emit(p.target()));
                getProperty(p.name());
                yield Kind.OBJECT;
            }
            case Expr.GetPropertyReg p -> {
                toObj(register(p.register()));
                getProperty(p.name());
                yield Kind.OBJECT;
            }
            case Expr.GetIndex i -> {
                toObj(emit(i.target()));
                getIndex(i.index());
                yield Kind.OBJECT;
            }
            case Expr.GetIndexReg i -> {
                toObj(register(i.register()));
                getIndex(i.index());
                yield Kind.OBJECT;
            }
            case Expr.Equals e -> {
                toObj(emit(e.left()));
                int a = store(Kind.OBJECT);
                toObj(emit(e.right()));
                int b = store(Kind.OBJECT);
                op(ALOAD, a);
                op(ALOAD, b);
                mv.visitMethodInsn(INVOKESTATIC,
                        "java/util/Objects",
                        "equals",
                        "(" + D_OBJ + D_OBJ + ")Z",
                        false);
                yield Kind.BOOL;
            }
            case Expr.BooleanEquals e -> {
                toObj(emit(e.left()));
                mv.visitTypeInsn(CHECKCAST, BOOLEAN);
                yield guarded(store(Kind.OBJECT), BOOLEAN, e.right());
            }
            case Expr.StringEquals e -> stringEquals(e);
            case Expr.StringEqualsRegConst s -> {
                toStr(register(s.register()));
                yield equalsLiteral(s.expected());
            }
            case Expr.Substring s -> {
                toStr(emit(s.value()));
                ldc(s.start());
                ldc(s.end());
                mv.visitInsn(s.reverse() ? ICONST_1 : ICONST_0);
                mv.visitMethodInsn(INVOKESTATIC, UTILS, "getSubstring", "(" + D_STR + "IIZ)" + D_STR, false);
                yield Kind.STRING;
            }
            case Expr.SubstringEquals s -> substringEquals(s);
            case Expr.IsValidHostLabel h -> {
                toStr(emit(h.value()));
                int label = store(Kind.STRING);
                if (h.allowDots() instanceof Expr.Const(Boolean flag)) {
                    op(ALOAD, label);
                    mv.visitInsn(flag ? ICONST_1 : ICONST_0);
                } else {
                    toObj(emit(h.allowDots()));
                    mv.visitTypeInsn(CHECKCAST, BOOLEAN);
                    mv.visitMethodInsn(INVOKEVIRTUAL, BOOLEAN, "booleanValue", "()Z", false);
                    int dots = nextLocal++;
                    op(ISTORE, dots);
                    op(ALOAD, label);
                    op(ILOAD, dots);
                }
                mv.visitMethodInsn(INVOKESTATIC, UTILS, "isValidHostLabel", "(" + D_STR + "Z)Z", false);
                yield Kind.BOOL;
            }
            case Expr.Coalesce c -> coalesce(c.options());
            case Expr.Ite i -> {
                Kind condition = emit(i.condition());
                if (condition != Kind.BOOL) {
                    toObj(condition);
                    support("isTrue");
                }
                yield ite(i.whenTrue(), i.whenFalse());
            }
            case Expr.BuildUri b -> buildUri(b);
            case Expr.Template t when t.parts().length <= 6 -> template(t);
            case Expr.SelectBoolReg s -> {
                registerTest(s.register(), "truthy");
                int t = nextLocal++;
                Label otherwise = new Label();
                Label done = new Label();
                jump(IFEQ, otherwise);
                toMergeable(constant(s.whenTrue()));
                op(ASTORE, t);
                jump(GOTO, done);
                mv.visitLabel(otherwise);
                toMergeable(constant(s.whenFalse()));
                op(ASTORE, t);
                mv.visitLabel(done);
                op(ALOAD, t);
                yield Kind.OBJECT;
            }
            case Expr.ReturnEndpoint e -> throw new IllegalArgumentException("endpoint outside a result");
            case Expr.ReturnError e -> throw new IllegalArgumentException("error outside a result");
            // Everything else evaluates the node the tree runtime builds for it.
            default -> delegate(expr);
        };
    }

    private Kind delegate(Expr expr) {
        data(ExprLowering.lower(expr, interner), NODE);
        op(ALOAD, 0);
        mv.visitMethodInsn(INVOKEVIRTUAL, NODE, "eval", "(" + D_EV + ")" + D_OBJ, false);
        // The node may assign registers this method has cached in locals.
        if (assignsRegisters(expr)) {
            known = new HashMap<>();
        }
        return Kind.OBJECT;
    }

    private static boolean assignsRegisters(Expr expr) {
        return switch (expr) {
            case Expr.SetReg s -> true;
            case Expr.ListOf l -> anyAssigns(l.elements());
            case Expr.MapOf m -> anyAssigns(m.values());
            case Expr.StructOf s -> anyAssigns(s.values());
            case Expr.Template t -> anyAssigns(t.parts());
            case Expr.Call c -> anyAssigns(c.arguments());
            case Expr.ParseUrl p -> assignsRegisters(p.value());
            case Expr.UriEncode u -> assignsRegisters(u.value());
            case Expr.Split s -> anyAssigns(new Expr[] {s.value(), s.delimiter(), s.limit()});
            default -> false;
        };
    }

    private static boolean anyAssigns(Expr[] exprs) {
        for (Expr e : exprs) {
            if (assignsRegisters(e)) {
                return true;
            }
        }
        return false;
    }

    private Kind constant(Object value) {
        if (value == null) {
            mv.visitInsn(ACONST_NULL);
            return Kind.OBJECT;
        } else if (value instanceof String s) {
            mv.visitLdcInsn(s);
            return Kind.STRING;
        } else if (value == Boolean.TRUE || value == Boolean.FALSE) {
            mv.visitFieldInsn(GETSTATIC, BOOLEAN, value == Boolean.TRUE ? "TRUE" : "FALSE", "Ljava/lang/Boolean;");
            return Kind.OBJECT;
        }
        data(value, OBJECT);
        return Kind.OBJECT;
    }

    /** A register read, through the local it was assigned from earlier on this path when there is one. */
    private Kind register(int index) {
        Local local = known.get(index);
        if (local != null) {
            op(ALOAD, local.slot());
            return local.kind();
        }
        op(ALOAD, 1);
        ldc(index);
        mv.visitInsn(AALOAD);
        return Kind.OBJECT;
    }

    private Kind registerTest(int index, String test) {
        toObj(register(index));
        support(test);
        return Kind.BOOL;
    }

    private Kind setRegister(Expr.SetReg s) {
        Kind value = emit(s.value());
        Kind kind = value == Kind.STRING ? Kind.STRING : Kind.OBJECT;
        toObj(value);
        int local = nextLocal++;
        op(ASTORE, local);
        op(ALOAD, 1);
        ldc(s.register());
        op(ALOAD, local);
        mv.visitInsn(AASTORE);
        known.put(s.register(), new Local(local, kind));
        op(ALOAD, local);
        return kind;
    }

    private Kind call(Expr.Call c) {
        Expr[] arguments = c.arguments();
        // Evaluate into locals in order, so later arguments cannot run before earlier ones.
        int[] values = new int[arguments.length];
        for (int i = 0; i < arguments.length; i++) {
            toObj(emit(arguments[i]));
            values[i] = store(Kind.OBJECT);
        }
        data(c.function(), PKG + "RulesFunction");
        for (int value : values) {
            op(ALOAD, value);
        }
        String fn = PKG + "RulesFunction";
        switch (arguments.length) {
            case 0 -> mv.visitMethodInsn(INVOKEINTERFACE, fn, "apply0", "()" + D_OBJ, true);
            case 1 -> mv.visitMethodInsn(INVOKEINTERFACE, fn, "apply1", "(" + D_OBJ + ")" + D_OBJ, true);
            case 2 -> mv.visitMethodInsn(INVOKEINTERFACE, fn, "apply2", "(" + D_OBJ + D_OBJ + ")" + D_OBJ, true);
            default -> mv.visitMethodInsn(INVOKESTATIC,
                    SUPPORT,
                    "apply3",
                    "(L" + fn + ";" + D_OBJ + D_OBJ + D_OBJ + ")" + D_OBJ,
                    false);
        }
        return Kind.OBJECT;
    }

    private void getProperty(String name) {
        mv.visitLdcInsn(name);
        mv.visitMethodInsn(INVOKESTATIC, UTILS, "getProperty", "(" + D_OBJ + D_STR + ")" + D_OBJ, false);
    }

    private void getIndex(int index) {
        if (index < 0) {
            ldc(-index);
            mv.visitMethodInsn(INVOKESTATIC, UTILS, "getNegativeIndex", "(" + D_OBJ + "I)" + D_OBJ, false);
        } else {
            ldc(index);
            mv.visitMethodInsn(INVOKESTATIC, UTILS, "getIndex", "(" + D_OBJ + "I)" + D_OBJ, false);
        }
    }

    /** {@code a != null && a.equals(right)}, evaluating the right side only when a is set. */
    private Kind guarded(int a, String owner, Expr right) {
        int t = nextLocal++;
        mv.visitInsn(ICONST_0);
        op(ISTORE, t);
        Label skip = new Label();
        op(ALOAD, a);
        jump(IFNULL, skip);
        var saved = known;
        known = new HashMap<>(known);
        op(ALOAD, a);
        toObj(emit(right));
        mv.visitMethodInsn(INVOKEVIRTUAL, owner, "equals", "(" + D_OBJ + ")Z", false);
        op(ISTORE, t);
        known = saved;
        mv.visitLabel(skip);
        op(ILOAD, t);
        return Kind.BOOL;
    }

    /** With a String on the stack, tests it against a literal. */
    private Kind equalsLiteral(String expected) {
        mv.visitLdcInsn(expected);
        mv.visitMethodInsn(INVOKESTATIC, SUPPORT, "equalsLiteral", "(" + D_STR + D_STR + ")Z", false);
        return Kind.BOOL;
    }

    private Kind stringEquals(Expr.StringEquals e) {
        // Mirrors CompiledNode.stringEquals: a constant side is the expected value and the other is cast.
        if (e.right() instanceof Expr.Const(String expected)) {
            toStr(emit(e.left()));
            return equalsLiteral(expected);
        } else if (e.left() instanceof Expr.Const(String expected)) {
            toStr(emit(e.right()));
            return equalsLiteral(expected);
        }
        toStr(emit(e.left()));
        return guarded(store(Kind.STRING), STRING, e.right());
    }

    private Kind substringEquals(Expr.SubstringEquals s) {
        // Mirrors CompiledNode.substringEqualsReg.
        if (!s.expected().isEmpty()
                && (s.expected().length() != s.end() - s.start() || !CompactStringAccess.isAscii(s.expected()))) {
            mv.visitInsn(ICONST_0);
            return Kind.BOOL;
        }
        toStr(register(s.register()));
        ldc(s.start());
        ldc(s.end());
        mv.visitInsn(s.reverse() ? ICONST_1 : ICONST_0);
        if (s.expected().isEmpty()) {
            mv.visitMethodInsn(INVOKESTATIC, UTILS, "substringIsEmpty", "(" + D_STR + "IIZ)Z", false);
        } else {
            mv.visitLdcInsn(s.expected());
            mv.visitMethodInsn(INVOKESTATIC, UTILS, "substringEquals", "(" + D_STR + "IIZ" + D_STR + ")Z", false);
        }
        return Kind.BOOL;
    }

    private Kind coalesce(Expr[] options) {
        int t = nextLocal++;
        toMergeable(emit(options[0]));
        op(ASTORE, t);
        Label done = new Label();
        var saved = known;
        known = new HashMap<>(known);
        for (int i = 1; i < options.length; i++) {
            op(ALOAD, t);
            jump(IFNONNULL, done);
            toMergeable(emit(options[i]));
            op(ASTORE, t);
        }
        known = saved;
        mv.visitLabel(done);
        op(ALOAD, t);
        return Kind.OBJECT;
    }

    /** With the condition's int on the stack, picks one of two values. */
    private Kind ite(Expr whenTrue, Expr whenFalse) {
        int t = nextLocal++;
        Label otherwise = new Label();
        Label done = new Label();
        jump(IFEQ, otherwise);
        var saved = known;
        known = new HashMap<>(saved);
        toMergeable(emit(whenTrue));
        op(ASTORE, t);
        jump(GOTO, done);
        mv.visitLabel(otherwise);
        known = new HashMap<>(saved);
        toMergeable(emit(whenFalse));
        op(ASTORE, t);
        known = saved;
        mv.visitLabel(done);
        op(ALOAD, t);
        return Kind.OBJECT;
    }

    /** Mirrors CompiledNode.template: constant parts must be strings, and a null dynamic part fails. */
    private Kind template(Expr.Template t) {
        Expr[] parts = t.parts();
        boolean dynamic = false;
        for (Expr part : parts) {
            if (part instanceof Expr.Const c && !(c.value() instanceof String)) {
                throw new IllegalArgumentException("template constant part must be a string: " + c.value());
            }
            dynamic |= !(part instanceof Expr.Const);
        }
        if (!dynamic) {
            var joined = new StringBuilder();
            for (Expr part : parts) {
                joined.append(((Expr.Const) part).value());
            }
            mv.visitLdcInsn(joined.toString());
            return Kind.STRING;
        }
        // Evaluate the dynamic parts in order into locals, then join everything at once.
        int[] locals = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            if (!(parts[i] instanceof Expr.Const)) {
                toStr(emit(parts[i]));
                mv.visitMethodInsn(INVOKESTATIC,
                        "java/util/Objects",
                        "requireNonNull",
                        "(" + D_OBJ + ")" + D_OBJ,
                        false);
                mv.visitTypeInsn(CHECKCAST, STRING);
                locals[i] = store(Kind.STRING);
            }
        }
        for (int i = 0; i < parts.length; i++) {
            if (parts[i] instanceof Expr.Const(String literal)) {
                mv.visitLdcInsn(literal);
            } else {
                op(ALOAD, locals[i]);
            }
        }
        if (parts.length > 1) {
            mv.visitMethodInsn(INVOKESTATIC,
                    SUPPORT,
                    "join" + parts.length,
                    "(" + D_STR.repeat(parts.length) + ")" + D_STR,
                    false);
        }
        return Kind.STRING;
    }

    private Kind buildUri(Expr.BuildUri b) {
        // Reuse the runtime's template construction, so the URI is validated and cached exactly as the
        // node does it.
        CompiledNode node = CompiledNode.buildUri(b.scheme(),
                ExprLowering.lower(b.host(), interner),
                ExprLowering.lower(b.path(), interner));
        if (node instanceof CompiledNode.BuildUriTemplate template) {
            var dynamics = new ArrayList<Expr>();
            collectDynamics(b.host(), dynamics);
            collectDynamics(b.path(), dynamics);
            if (dynamics.size() == template.valueCount()) {
                int[] values = new int[dynamics.size()];
                for (int i = 0; i < values.length; i++) {
                    toObj(emit(dynamics.get(i)));
                    values[i] = store(Kind.OBJECT);
                }
                op(ALOAD, 0);
                mv.visitFieldInsn(GETFIELD, EV, "stackPosition", "I");
                int base = nextLocal++;
                op(ISTORE, base);
                for (int i = 0; i < values.length; i++) {
                    op(ALOAD, 0);
                    mv.visitFieldInsn(GETFIELD, EV, "stack", "[Ljava/lang/Object;");
                    op(ILOAD, base);
                    ldc(i);
                    mv.visitInsn(IADD);
                    op(ALOAD, values[i]);
                    mv.visitInsn(AASTORE);
                }
                op(ALOAD, 0);
                data(template.template(), "software/amazon/smithy/java/io/uri/SmithyUriTemplate");
                mv.visitInsn(DUP);
                op(ILOAD, base);
                ldc(values.length);
                mv.visitMethodInsn(INVOKESTATIC,
                        NODE + "$BuildUriTemplate",
                        "expand",
                        "(" + D_EV + D_OBJ + "Lsoftware/amazon/smithy/java/io/uri/SmithyUriTemplate;II)" + D_URI,
                        false);
                return Kind.URI;
            }
        }
        toStr(emit(b.host()));
        int host = store(Kind.STRING);
        toStr(emit(b.path()));
        int path = store(Kind.STRING);
        op(ALOAD, 0);
        mv.visitLdcInsn(b.scheme());
        op(ALOAD, host);
        op(ALOAD, path);
        mv.visitMethodInsn(INVOKESTATIC,
                NODE + "$BuildUri",
                "buildUri",
                "(" + D_EV + D_STR + D_STR + D_STR + ")" + D_URI,
                false);
        return Kind.URI;
    }

    private static void collectDynamics(Expr expr, List<Expr> dynamics) {
        if (expr instanceof Expr.Template t) {
            for (Expr part : t.parts()) {
                if (!(part instanceof Expr.Const)) {
                    dynamics.add(part);
                }
            }
        } else if (!(expr instanceof Expr.Const)) {
            dynamics.add(expr);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Conversions and low-level emission
    // ---------------------------------------------------------------------------------------------

    /** Converts the value on the stack to a reference; a boolean becomes Boolean.TRUE or FALSE. */
    private void toObj(Kind kind) {
        if (kind == Kind.BOOL) {
            mv.visitMethodInsn(INVOKESTATIC, BOOLEAN, "valueOf", "(Z)Ljava/lang/Boolean;", false);
        }
    }

    /** Converts to a reference typed exactly Object, for a local assigned on more than one path. */
    private void toMergeable(Kind kind) {
        toObj(kind);
        mv.visitTypeInsn(CHECKCAST, OBJECT);
    }

    /** Casts the value on the stack to String, as the tree runtime does. */
    private void toStr(Kind kind) {
        switch (kind) {
            case STRING -> {
            }
            case OBJECT, URI -> mv.visitTypeInsn(CHECKCAST, STRING);
            case BOOL -> throw new IllegalArgumentException("boolean used as a string");
        }
    }

    /** Converts the value on the stack to an int truth value, as the tree runtime tests it. */
    private void toBool(Kind kind) {
        switch (kind) {
            case BOOL -> {
            }
            case STRING, URI -> support("notNull");
            case OBJECT -> support("truthy");
        }
    }

    private void support(String test) {
        mv.visitMethodInsn(INVOKESTATIC, SUPPORT, test, "(" + D_OBJ + ")Z", false);
        size++;
    }

    private int store(Kind kind) {
        int slot = nextLocal++;
        op(kind == Kind.BOOL ? ISTORE : ASTORE, slot);
        return slot;
    }

    private void op(int opcode, int variable) {
        mv.visitVarInsn(opcode, variable);
        size++;
        if (opcode == LLOAD || opcode == LSTORE) {
            nextLocal = Math.max(nextLocal, variable + 2);
        } else {
            nextLocal = Math.max(nextLocal, variable + 1);
        }
    }

    private void ldc(Object value) {
        mv.visitLdcInsn(value);
        size++;
    }

    private void jump(int opcode, Label target) {
        mv.visitJumpInsn(opcode, target);
        size++;
    }

    private void throwNew(String type) {
        mv.visitTypeInsn(NEW, type);
        mv.visitInsn(DUP);
        mv.visitMethodInsn(INVOKESPECIAL, type, "<init>", "()V", false);
        mv.visitInsn(ATHROW);
    }
}
