/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.endpoints.EndpointResolver;
import software.amazon.smithy.java.endpoints.EndpointResolverParams;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.rulesengine.language.EndpointRuleSet;
import software.amazon.smithy.rulesengine.language.evaluation.RuleEvaluator;
import software.amazon.smithy.rulesengine.language.evaluation.value.EndpointValue;
import software.amazon.smithy.rulesengine.language.evaluation.value.Value;
import software.amazon.smithy.rulesengine.language.syntax.Identifier;
import software.amazon.smithy.rulesengine.logic.cfg.Cfg;
import software.amazon.smithy.rulesengine.traits.EndpointBddTrait;
import software.amazon.smithy.utils.IoUtils;

/**
 * Rules that assign, test and compare substring variables resolve like the reference evaluator.
 */
class SubstringVariableTest {

    private static final EndpointRuleSet RULESET = EndpointRuleSet.fromNode(Node.parse(
            IoUtils.readUtf8Resource(SubstringVariableTest.class, "substring-variables.json")));
    private static final EndpointBddTrait TRAIT = EndpointBddTrait.from(Cfg.from(RULESET));

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:s3",
            "arn",
            "arm:aws",
            "bucket--x",
            "--x",
            "-x",
            "present-check",
            "ab",
            "a",
            "",
            "ärn:x",
            "aws:x",
            "toolong",
            "--y",
            "hello"})
    void resolvesLikeTheReferenceEvaluator(String input) {
        // Inputs with non-ASCII characters only inside a range: this engine checks just the range, where
        // the reference evaluator checks the whole input (see EndpointUtils.getSubstring).
        assertResolvesLikeReference(TRAIT, input);
    }

    private static final EndpointBddTrait NESTED = EndpointBddTrait.from(Cfg.from(EndpointRuleSet.fromNode(
            Node.parse(IoUtils.readUtf8Resource(SubstringVariableTest.class, "substring-variables-nested.json")))));

    @ParameterizedTest
    @ValueSource(strings = {"ab", "abc", "abd", "a", "", "xbc", "äb"})
    void substringsOfSubstringVariablesResolveLikeTheReferenceEvaluator(String input) {
        assertResolvesLikeReference(NESTED, input);
    }

    private static void assertResolvesLikeReference(EndpointBddTrait bdd, String input) {
        Value expected = RuleEvaluator.evaluate(bdd, Map.of(Identifier.of("Input"), Value.stringValue(input)));
        String expectedUrl = expected instanceof EndpointValue e ? e.getUrl() : null;
        var builder = new RulesEngineBuilder();
        EndpointResolver trait = builder.createResolver(bdd);
        EndpointResolver bytecode = new BytecodeEndpointResolver(builder.compile(bdd),
                builder.getExtensions(),
                builder.getBuiltinProviders());
        assertEquals(expectedUrl, resolve(trait, input), "trait");
        assertEquals(expectedUrl, resolve(bytecode, input), "bytecode");
    }

    private static String resolve(EndpointResolver resolver, String input) {
        var params = EndpointResolverParams.builder()
                .operation(new BytecodeEndpointResolverTest.TestOperation())
                .inputValue(new BytecodeEndpointResolverTest.TestInput())
                .context(Context.create().put(RulesEngineSettings.ADDITIONAL_ENDPOINT_PARAMS, Map.of("Input", input)))
                .build();
        try {
            var endpoint = resolver.resolveEndpoint(params);
            return endpoint == null ? null : endpoint.uri().toString();
        } catch (RulesEvaluationError e) {
            return null;
        }
    }

    @Test
    void uriEncodeReturnsUnreservedInputAsIs() {
        String unreserved = "abcXYZ019-._~";
        assertSame(unreserved, EndpointUtils.uriEncode(unreserved));
        assertEquals("a%20b%2Fc%C3%A4", EndpointUtils.uriEncode("a b/cä"));
        assertEquals("", EndpointUtils.uriEncode(""));
    }
}
