/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.codecs.commons.internal.codegen.RuntimeCodegenFeature;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.rulesengine.language.EndpointRuleSet;
import software.amazon.smithy.rulesengine.logic.cfg.Cfg;
import software.amazon.smithy.rulesengine.traits.EndpointBddTrait;
import software.amazon.smithy.utils.IoUtils;

class GeneratedProgramTest {

    @Test
    void generatesInTheBackgroundOnceHot() throws InterruptedException {
        assumeTrue(RuntimeCodegenFeature.available(), "needs the JDK class-file API");
        var program = (GeneratedProgram) new RulesEngineBuilder()
                .createGeneratedProgram(trait("example-complex-ruleset.json"), false);

        for (int i = 0; i < GeneratedProgram.THRESHOLD - 1; i++) {
            program.resolvedOnTree();
        }
        Thread.sleep(50);
        assertNull(program.rules, "generated before the program was hot");

        program.resolvedOnTree();
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (program.rules == null && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertNotNull(program.rules, "not generated in the background");
    }

    @Test
    void generatesEagerly() {
        assumeTrue(RuntimeCodegenFeature.available(), "needs the JDK class-file API");
        // minimal-ruleset.json is left out: it reads an AWS builtin no extension here provides.
        for (String resource : new String[] {"example-complex-ruleset.json", "substring.json", "lazy-substring.json"}) {
            var program = (GeneratedProgram) new RulesEngineBuilder().createGeneratedProgram(trait(resource), true);
            assertNotNull(program.rules, resource);
        }
    }

    private static EndpointBddTrait trait(String resource) {
        var json = IoUtils.readUtf8Resource(GeneratedProgramTest.class, resource);
        return EndpointBddTrait.from(Cfg.from(EndpointRuleSet.fromNode(Node.parse(json))));
    }
}
