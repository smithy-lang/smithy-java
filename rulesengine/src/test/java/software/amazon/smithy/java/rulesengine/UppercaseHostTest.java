/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.rulesengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.ApiService;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.ShapeBuilder;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.java.endpoints.EndpointResolverParams;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.rulesengine.language.EndpointRuleSet;
import software.amazon.smithy.rulesengine.logic.cfg.Cfg;
import software.amazon.smithy.rulesengine.traits.EndpointBddTrait;

/**
 * Rules often put caller input, like the resource ID of an ARN, into an endpoint host. Hosts are
 * case-insensitive, so uppercase letters in them are folded rather than rejected.
 */
class UppercaseHostTest {

    private static final String RULESET = """
            {
              "version": "1.1",
              "parameters": {
                "Label": {"type": "string", "required": true, "documentation": "A host label"},
                "Url": {"type": "string", "required": false, "documentation": "A whole URL"},
                "Path": {"type": "string", "required": false, "documentation": "A path segment"},
                "Fixed": {"type": "string", "required": false, "documentation": "A path segment"}
              },
              "rules": [
                {
                  "conditions": [{"fn": "isSet", "argv": [{"ref": "Url"}]}],
                  "endpoint": {"url": "{Url}"},
                  "type": "endpoint"
                },
                {
                  "conditions": [{"fn": "isSet", "argv": [{"ref": "Path"}]}],
                  "endpoint": {"url": "https://{Label}.example.com/{Path}/x"},
                  "type": "endpoint"
                },
                {
                  "conditions": [{"fn": "isSet", "argv": [{"ref": "Fixed"}]}],
                  "endpoint": {"url": "https://fixed.example.com/{Fixed}"},
                  "type": "endpoint"
                },
                {
                  "conditions": [],
                  "endpoint": {"url": "https://{Label}.control-{Label}.example.com"},
                  "type": "endpoint"
                }
              ]
            }
            """;

    private static final BytecodeEndpointResolver RESOLVER;

    static {
        var trait = EndpointBddTrait.from(Cfg.from(EndpointRuleSet.fromNode(Node.parse(RULESET))));
        var builder = new RulesEngineBuilder();
        RESOLVER = new BytecodeEndpointResolver(builder.compile(trait),
                builder.getExtensions(),
                builder.getBuiltinProviders());
    }

    @ParameterizedTest
    @CsvSource({
            "myQueueId, https://myqueueid.control-myqueueid.example.com",
            "ABC, https://abc.control-abc.example.com",
            "lower, https://lower.control-lower.example.com"})
    void lowercasesInterpolatedHostValues(String label, String expected) {
        assertEquals(expected, resolve(Map.of("Label", label)));
    }

    @Test
    void lowercasesWholeUrlHosts() {
        assertEquals("https://custom.example.com/Path",
                resolve(Map.of("Label", "x", "Url", "https://Custom.Example.com/Path")));
    }

    @Test
    void splitsThePathFromALiteralThatAlsoEndsTheHost() {
        assertEquals("https://mylabel.example.com/Seg/x", resolve(Map.of("Label", "MyLabel", "Path", "Seg")));
    }

    @Test
    void splitsThePathFromTheSchemeLiteral() {
        assertEquals("https://fixed.example.com/Seg", resolve(Map.of("Label", "x", "Fixed", "Seg")));
    }

    @Test
    void stillRejectsOtherInvalidHostCharacters() {
        assertThrows(IllegalArgumentException.class, () -> resolve(Map.of("Label", "bad label")));
    }

    @Test
    void lowercaseHostOnlyFoldsAsciiUppercase() {
        String lower = "already-lower.example.com";
        assertSame(lower, EndpointUtils.lowercaseHost(lower));
        assertEquals("abc-xyz.example", EndpointUtils.lowercaseHost("AbC-XyZ.example"));
        assertEquals("Äb", EndpointUtils.lowercaseHost("ÄB"));
        assertNull(EndpointUtils.lowercaseHost(null));
    }

    private static String resolve(Map<String, Object> params) {
        var endpoint = RESOLVER.resolveEndpoint(EndpointResolverParams.builder()
                .operation(new StubOperation())
                .inputValue(new StubInput())
                .context(Context.create().put(RulesEngineSettings.ADDITIONAL_ENDPOINT_PARAMS, params))
                .build());
        return endpoint.uri().toString();
    }

    private static final Schema INPUT_SCHEMA = Schema.structureBuilder(ShapeId.from("smithy.example#Input")).build();

    private static final class StubOperation implements ApiOperation<StubInput, StubInput> {
        @Override
        public ShapeBuilder<StubInput> inputBuilder() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ShapeBuilder<StubInput> outputBuilder() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Schema schema() {
            return Schema.createOperation(ShapeId.from("smithy.example#Operation"));
        }

        @Override
        public Schema inputSchema() {
            return INPUT_SCHEMA;
        }

        @Override
        public Schema outputSchema() {
            return INPUT_SCHEMA;
        }

        @Override
        public TypeRegistry errorRegistry() {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<ShapeId> effectiveAuthSchemes() {
            return List.of();
        }

        @Override
        public List<Schema> errorSchemas() {
            return List.of();
        }

        @Override
        public ApiService service() {
            throw new UnsupportedOperationException();
        }
    }

    private static final class StubInput implements SerializableStruct {
        @Override
        public Schema schema() {
            return INPUT_SCHEMA;
        }

        @Override
        public void serializeMembers(ShapeSerializer serializer) {}

        @Override
        public <T> T getMemberValue(Schema member) {
            return null;
        }
    }
}
