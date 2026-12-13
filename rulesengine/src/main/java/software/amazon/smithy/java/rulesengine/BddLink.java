/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

/**
 * One BDD reference as an object: the node's packed test, its compiled condition when the test is not
 * inline, and links to the nodes its high and low edges lead to. Links are made the first time an edge is
 * followed. A complemented reference gets its own link with high and low swapped, so the walk never flips
 * a result.
 */
final class BddLink {
    static final int TERMINAL = -1;

    final int packed;
    final CompiledNode condition;
    final SubstringTest substring;
    final int highRef;
    final int lowRef;
    final int result;

    // Written once on first traversal. Racing threads may each make a link; either is correct.
    BddLink high;
    BddLink low;

    private BddLink(
            int packed,
            CompiledNode condition,
            SubstringTest substring,
            int highRef,
            int lowRef,
            int result
    ) {
        this.packed = packed;
        this.condition = condition;
        this.substring = substring;
        this.highRef = highRef;
        this.lowRef = lowRef;
        this.result = result;
    }

    static BddLink node(int packed, CompiledNode condition, SubstringTest substring, int highRef, int lowRef) {
        return new BddLink(packed, condition, substring, highRef, lowRef, 0);
    }

    static BddLink terminal(int result) {
        return new BddLink(TERMINAL, null, null, 0, 0, result);
    }
}
