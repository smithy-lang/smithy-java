/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.endpoints.Endpoint;

/** A BDD walk and register filler generated as bytecode by {@link ClassEmitter} (prototype). */
interface GeneratedRules {
    /** Walks the whole BDD and returns the endpoint it resolves to, or null for no match. */
    Endpoint evaluate(RulesEvaluator ev);

    /**
     * Fills builtins the parameters did not supply and rejects a missing required parameter, as
     * {@link RegisterFiller} does, for programs with fewer than 64 registers.
     *
     * @param registers registers already holding the parameters.
     * @param context context builtins are read from.
     * @param filled bit per register that already has a value.
     */
    void fill(Object[] registers, Context context, long filled);
}
