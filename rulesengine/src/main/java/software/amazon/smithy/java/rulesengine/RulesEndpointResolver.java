/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Function;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.endpoints.Endpoint;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.java.endpoints.EndpointResolverParams;
import software.amazon.smithy.java.logging.InternalLogger;

/**
 * Endpoint resolver that evaluates an endpoint rules {@link RulesProgram}.
 *
 * <p>Works the same for every kind of program: {@link Bytecode}, or a program created directly from a BDD
 * trait with {@link RulesEngineBuilder#createResolver}. {@link BytecodeEndpointResolver} is the public
 * variant for bytecode; this base stays package-private so the public API is only {@link EndpointResolver}.
 */
sealed class RulesEndpointResolver implements EndpointResolver permits BytecodeEndpointResolver {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(RulesEndpointResolver.class);

    private static final int MAX_PROBE = 3;

    private final RulesProgram program;
    private final RegisterFiller registerFiller;
    private final EndpointFactory endpointFactory;
    private final ContextProvider ctxProvider = new ContextProvider.OrchestratingProvider();
    private final AtomicReferenceArray<RulesEvaluator> pool;
    private final int poolMask;

    /**
     * Creates a resolver for a program.
     *
     * @param program the program to evaluate.
     * @param extensions extensions that extract endpoint properties.
     * @param builtinProviders providers of builtin parameter values, by builtin name.
     */
    RulesEndpointResolver(
            RulesProgram program,
            List<RulesExtension> extensions,
            Map<String, Function<Context, Object>> builtinProviders
    ) {
        this.program = program;
        this.endpointFactory = new EndpointFactory(program, extensions.toArray(new RulesExtension[0]));

        // Create and reuse this register filler across pooled evaluators.
        this.registerFiller = RegisterFiller.of(program, builtinProviders);

        // Slots = next power of two >= cores*4, matching the JSON serializer pool sizing so a
        // burst of concurrent resolves rarely overflows to allocation.
        int raw = Runtime.getRuntime().availableProcessors() * 4;
        int slots = Integer.highestOneBit(Math.max(raw - 1, 1)) << 1;
        this.pool = new AtomicReferenceArray<>(slots);
        this.poolMask = slots - 1;
    }

    /**
     * Gets the program this resolver evaluates.
     *
     * @return the program.
     */
    RulesProgram getProgram() {
        return program;
    }

    @Override
    public Endpoint resolveEndpoint(EndpointResolverParams params) {
        var operation = params.operation();
        var ctx = params.context();

        // Per-thread, contention-free probe base (final-field read), shared by acquire and release.
        int base = (int) Thread.currentThread().threadId();

        RulesEvaluator evaluator = acquire(base);
        try {
            // Reset registers before writing parameters so the binding can write directly into the
            // evaluator rather than staging values in a second array and copying them back.
            evaluator.prepareRegisters(ctx);
            var sink = evaluator.registerSink;
            ContextProvider.createEndpointParams(sink, ctxProvider, ctx, operation, params.inputValue());

            // Fill any builtins not supplied by the operation binding and validate required inputs.
            evaluator.finishRegisters(ctx);

            LOGGER.debug("Resolving endpoint of {} using rules program", operation);

            var traceSink = ctx.get(RulesEngineSettings.BDD_TRACE_SINK);
            return traceSink != null
                    ? evaluator.evaluateBddTraced(traceSink)
                    : evaluator.evaluateBdd();
        } finally {
            // Recycle for the next resolve. prepareRegisters fully reinitializes per-resolve state, so a
            // stale evaluator carries nothing across uses; the Endpoint just returned holds no
            // reference into it.
            release(evaluator, base);
        }
    }

    private RulesEvaluator acquire(int base) {
        for (int i = 0; i < MAX_PROBE; i++) {
            int idx = (base + i) & poolMask;
            RulesEvaluator e = pool.getPlain(idx);
            // Acquire semantics: ensure we see the evaluator's fully-written state from its releaser.
            if (e != null && pool.compareAndExchangeAcquire(idx, e, null) == e) {
                return e;
            }
        }
        return new RulesEvaluator(program, registerFiller, endpointFactory);
    }

    private void release(RulesEvaluator evaluator, int base) {
        for (int i = 0; i < MAX_PROBE; i++) {
            int idx = (base + i) & poolMask;
            // Release semantics: publish all evaluator state to a thread that later acquires it.
            if (pool.getPlain(idx) == null && pool.compareAndExchangeRelease(idx, null, evaluator) == null) {
                return;
            }
        }
        // Pool full — let GC collect this evaluator.
    }
}
