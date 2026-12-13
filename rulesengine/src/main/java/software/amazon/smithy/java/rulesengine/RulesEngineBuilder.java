/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.function.Function;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.rulesengine.language.EndpointRuleSet;
import software.amazon.smithy.rulesengine.logic.bdd.NodeReversal;
import software.amazon.smithy.rulesengine.logic.bdd.SiftingOptimization;
import software.amazon.smithy.rulesengine.logic.cfg.Cfg;
import software.amazon.smithy.rulesengine.traits.EndpointBddTrait;

/**
 * Compiles and loads a rules engine used to resolve endpoints based on Smithy's rules engine traits.
 */
public final class RulesEngineBuilder {

    static final List<RulesExtension> EXTENSIONS = new ArrayList<>();
    static {
        // Always include the standard builtins.
        EXTENSIONS.add(new StdExtension());

        for (var ext : ServiceLoader.load(RulesExtension.class, RulesExtension.class.getClassLoader())) {
            EXTENSIONS.add(ext);
        }
    }

    private static final int BYTECODE_HEADER_SIZE = Integer.BYTES // magic number
            + Short.BYTES // version
            + (5 * Short.BYTES) // counts
            + (2 * Integer.BYTES) // bddNodeCount, bddRootRef
            + (5 * Integer.BYTES); // offsets

    private final List<RulesExtension> extensions = new ArrayList<>();
    private final Map<String, RulesFunction> functions = new LinkedHashMap<>();
    private final Map<String, Function<Context, Object>> builtinProviders = new HashMap<>();
    private final Map<String, Context.Key<?>> builtinKeys = new HashMap<>();

    public RulesEngineBuilder() {
        for (var ext : EXTENSIONS) {
            addExtension(ext);
        }
    }

    /**
     * Get the registered extensions.
     *
     * @return the extensions on the builder.
     */
    public List<RulesExtension> getExtensions() {
        return extensions;
    }

    /**
     * Get the collected builtin providers.
     *
     * @return builtin-providers.
     */
    public Map<String, Function<Context, Object>> getBuiltinProviders() {
        return builtinProviders;
    }

    /**
     * Register a function with the rules engine.
     *
     * @param fn Function to register.
     * @return the RulesEngine.
     */
    public RulesEngineBuilder addFunction(RulesFunction fn) {
        functions.put(fn.getFunctionName(), fn);
        return this;
    }

    /**
     * Manually add a RulesEngineExtension to the engine that injects functions and builtins.
     *
     * @param extension Extension to register.
     * @return the RulesEngine.
     */
    public RulesEngineBuilder addExtension(RulesExtension extension) {
        if (extensions.contains(extension)) {
            return this;
        }

        extensions.add(extension);
        extension.putBuiltinProviders(builtinProviders);
        extension.putBuiltinKeys(builtinKeys);
        for (var f : extension.getFunctions()) {
            addFunction(f);
        }
        return this;
    }

    /**
     * Compile BDD rules into a {@link Bytecode}.
     *
     * @param bdd BDD Rules to compile.
     * @return the compiled program.
     */
    public Bytecode compile(EndpointBddTrait bdd) {
        return new BytecodeCompiler(bdd, functions, builtinKeys).compile();
    }

    /**
     * Creates an endpoint resolver that evaluates BDD rules directly, without compiling them to bytecode.
     *
     * <p>This is the cheapest way to run rules that are only available as a trait, such as in a dynamic
     * client: creating the resolver is linear in the size of the BDD and compiles no expressions, since each
     * condition and result is compiled the first time a resolution reaches it. It resolves exactly like a
     * {@link BytecodeEndpointResolver} over {@link #compile(EndpointBddTrait) compiled bytecode}; use
     * bytecode when the program needs to be serialized or inspected.
     *
     * <p>The resolver uses this builder's extensions and builtin providers. Because nothing is compiled up
     * front, a condition or result that calls a function that is not registered fails with a
     * {@link RulesEvaluationError} on the first resolution that reaches it.
     *
     * @param bdd BDD rules to evaluate.
     * @return the resolver.
     */
    public EndpointResolver createResolver(EndpointBddTrait bdd) {
        return new RulesEndpointResolver(createProgram(bdd), getExtensions(), getBuiltinProviders());
    }

    /**
     * Creates a program that evaluates BDD rules directly, for {@link #createResolver} and tests.
     *
     * @param bdd BDD rules to evaluate.
     * @return the program.
     */
    RulesProgram createProgram(EndpointBddTrait bdd) {
        return BddTraitProgram.of(bdd, functions, builtinKeys);
    }

    /**
     * Prototype: creates a program that evaluates its BDD as generated bytecode.
     *
     * @param bdd BDD rules to evaluate.
     * @param eager generate the bytecode now, failing if it cannot be, instead of in the background once the
     *              program is hot.
     * @return the program.
     */
    RulesProgram createGeneratedProgram(EndpointBddTrait bdd, boolean eager) {
        return GeneratedProgram.of(bdd, functions, builtinKeys, builtinProviders, eager);
    }

    /**
     * Prototype: creates a resolver that evaluates its BDD as bytecode generated now, on this thread.
     *
     * @param bdd BDD rules to evaluate.
     * @return the resolver.
     */
    public EndpointResolver createGeneratedResolver(EndpointBddTrait bdd) {
        return createGeneratedResolver(bdd, true);
    }

    /**
     * Prototype: creates a resolver that evaluates its BDD as generated bytecode.
     *
     * @param bdd BDD rules to evaluate.
     * @param eager generate the bytecode now, on this thread; otherwise the resolver evaluates as a tree and
     *              generates the bytecode on a background thread once it has resolved enough endpoints.
     * @return the resolver.
     */
    public EndpointResolver createGeneratedResolver(EndpointBddTrait bdd, boolean eager) {
        return new RulesEndpointResolver(createGeneratedProgram(bdd, eager), getExtensions(), getBuiltinProviders());
    }

    /**
     * Compile BDD rules into a {@link Bytecode}.
     *
     * @param rules Endpoint Rules to compile.
     * @return the compiled program.
     */
    public Bytecode compile(EndpointRuleSet rules) {
        var cfg = Cfg.from(rules);
        var originalTrait = EndpointBddTrait.from(cfg);
        var optimizedTrait = SiftingOptimization.builder().cfg(cfg).build().apply(originalTrait);
        var reversedTrait = new NodeReversal().apply(optimizedTrait);
        return compile(reversedTrait);
    }

    /**
     * Load bytecode from a file path.
     *
     * @param path Path to the bytecode file.
     * @return the loaded bytecode program.
     * @throws UncheckedIOException if there's an error reading the file.
     */
    public Bytecode load(Path path) {
        try {
            return load(Files.readAllBytes(path));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load bytecode from " + path, e);
        }
    }

    /**
     * Load bytecode from a byte array.
     *
     * @param data Data to load.
     * @return the loaded bytecode program.
     */
    public Bytecode load(byte[] data) {
        if (data.length < 44) {
            throw new IllegalArgumentException("Invalid bytecode: too short");
        }

        BytecodeReader reader = new BytecodeReader(data, 0);

        // Read and validate header
        int magic = reader.readInt();
        if (magic != Bytecode.MAGIC) {
            throw new IllegalArgumentException("Invalid magic number: 0x" + Integer.toHexString(magic) +
                    " (expected 0x" + Integer.toHexString(Bytecode.MAGIC) + ")");
        }

        short version = reader.readShort();
        if (version > Bytecode.VERSION) {
            throw new IllegalArgumentException(String.format(
                    "Unsupported bytecode version: %d (maximum supported: %d)",
                    version,
                    Bytecode.VERSION));
        }

        // Read counts
        int conditionCount = reader.readUnsignedShort();
        int resultCount = reader.readUnsignedShort();
        int registerCount = reader.readUnsignedShort();
        int constantCount = reader.readUnsignedShort();
        int functionCount = reader.readUnsignedShort();
        int bddNodeCount = reader.readInt();
        int bddRootRef = reader.readInt();

        if (bddNodeCount < 0) {
            throw new IllegalArgumentException("Invalid counts in bytecode header");
        }

        // Validate counts don't exceed what the data can possibly hold.
        // Each condition/result offset is 4 bytes, each BDD node is 12 bytes.
        long minRequiredSize = BYTECODE_HEADER_SIZE
                + (long) conditionCount * 4
                + (long) resultCount * 4
                + (long) bddNodeCount * 12;
        if (minRequiredSize > data.length) {
            throw new IllegalArgumentException("Bytecode header counts exceed data length");
        }

        // Read offset tables
        int conditionTableOffset = reader.readInt();
        int resultTableOffset = reader.readInt();
        int functionTableOffset = reader.readInt();
        int constantPoolOffset = reader.readInt();
        int bddTableOffset = reader.readInt();

        // Validate offsets are within bounds and in expected order
        if (conditionTableOffset < BYTECODE_HEADER_SIZE
                || conditionTableOffset > data.length
                || resultTableOffset < conditionTableOffset
                || resultTableOffset > data.length
                || functionTableOffset < resultTableOffset
                || functionTableOffset > data.length
                || bddTableOffset < functionTableOffset
                || bddTableOffset > data.length
                || constantPoolOffset < bddTableOffset
                || constantPoolOffset > data.length) {
            throw new IllegalArgumentException("Invalid offsets in bytecode header");
        }

        // Validate that declared counts fit within their respective sections
        if (conditionTableOffset + (long) conditionCount * 4 > resultTableOffset) {
            throw new IllegalArgumentException("Condition table overflows into result table");
        } else if (resultTableOffset + (long) resultCount * 4 > functionTableOffset) {
            throw new IllegalArgumentException("Result table overflows into function table");
        } else if (bddTableOffset + (long) bddNodeCount * 12 > constantPoolOffset) {
            throw new IllegalArgumentException("BDD table overflows into constant pool");
        }

        // Load condition offsets
        reader.offset = conditionTableOffset;
        int[] conditionOffsets = new int[conditionCount];
        for (int i = 0; i < conditionCount; i++) {
            int offset = reader.readInt();
            if (offset < 0 || offset >= data.length) {
                throw new IllegalArgumentException("Condition offset out of bounds: " + offset);
            }
            conditionOffsets[i] = offset;
        }

        // Load result offsets
        reader.offset = resultTableOffset;
        int[] resultOffsets = new int[resultCount];
        for (int i = 0; i < resultCount; i++) {
            int offset = reader.readInt();
            if (offset < 0 || offset >= data.length) {
                throw new IllegalArgumentException("Result offset out of bounds: " + offset);
            }
            resultOffsets[i] = offset;
        }

        // Load function names and resolve them using this builder's functions
        // This advances reader.offset to the end of the function table
        reader.offset = functionTableOffset;
        RulesFunction[] resolvedFunctions = loadFunctions(reader, functionCount);

        // Load register definitions
        RegisterDefinition[] registers = reader.readRegisterDefinitions(registerCount);

        // Load BDD nodes as flat array
        reader.offset = bddTableOffset;
        int[] bddNodes = new int[bddNodeCount * 3];
        for (int i = 0; i < bddNodeCount; i++) {
            int baseIdx = i * 3;
            bddNodes[baseIdx] = reader.readInt(); // varIdx
            bddNodes[baseIdx + 1] = reader.readInt(); // high
            bddNodes[baseIdx + 2] = reader.readInt(); // low
        }

        Object[] constantPool = loadConstantPool(data, constantPoolOffset, constantCount);

        return new Bytecode(
                data,
                conditionOffsets,
                resultOffsets,
                registers,
                constantPool,
                resolvedFunctions,
                bddNodes,
                bddRootRef,
                version);
    }

    private RulesFunction[] loadFunctions(BytecodeReader reader, int count) {
        // First, read all function names
        String[] functionNames = new String[count];
        for (int i = 0; i < count; i++) {
            functionNames[i] = reader.readUTF();
        }

        // Now resolve the functions in the correct order using this builder's registered functions
        RulesFunction[] resolvedFunctions = new RulesFunction[count];
        List<String> missingFunctions = new ArrayList<>();

        for (int i = 0; i < count; i++) {
            String name = functionNames[i];
            RulesFunction fn = functions.get(name);
            if (fn == null) {
                missingFunctions.add(name);
            }
            resolvedFunctions[i] = fn;
        }

        // Report all missing functions
        if (!missingFunctions.isEmpty()) {
            throw new RulesEvaluationError("Missing bytecode functions: " + missingFunctions
                    + ". Available functions: " + functions.keySet());
        }

        return resolvedFunctions;
    }

    private static Object[] loadConstantPool(byte[] data, int offset, int count) {
        Object[] pool = new Object[count];
        BytecodeReader reader = new BytecodeReader(data, offset);
        for (int i = 0; i < count; i++) {
            pool[i] = reader.readConstant();
        }
        return pool;
    }
}
