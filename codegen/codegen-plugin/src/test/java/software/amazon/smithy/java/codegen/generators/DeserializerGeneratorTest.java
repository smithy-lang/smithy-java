/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.codegen.generators;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.smithy.codegen.core.Symbol;
import software.amazon.smithy.codegen.core.SymbolProvider;
import software.amazon.smithy.java.codegen.JavaCodegenSettings;
import software.amazon.smithy.java.codegen.SymbolProperties;
import software.amazon.smithy.java.codegen.writer.JavaWriter;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.shapes.ShapeId;

class DeserializerGeneratorTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void externalEnumsUseBuilderDeserialization(boolean external) {
        var model = Model.assembler()
                .addUnparsedModel("enums.smithy", """
                        $version: "2"
                        namespace example.enums

                        enum Reason {
                            INVALID
                        }

                        intEnum Code {
                            INVALID = 1
                        }
                        """)
                .addUnparsedModel("errors.smithy", """
                        $version: "2"
                        namespace example.errors

                        use example.enums#Reason
                        use example.enums#Code

                        @error("client")
                        structure InvalidRequest {
                            reason: Reason
                            code: Code
                        }
                        """)
                .assemble()
                .unwrap();
        SymbolProvider symbols = shape -> Symbol.builder()
                .name(shape.getId().getName())
                .namespace("example.types", ".")
                .putProperty(SymbolProperties.IS_PRIMITIVE, false)
                .putProperty(SymbolProperties.EXTERNAL_TYPE, external)
                .build();
        var settings = JavaCodegenSettings.builder().name("Errors").packageNamespace("example.errors").build();
        var writer = new JavaWriter(settings, settings.packageNamespace(), "InvalidRequest.java");

        for (var member : model.expectShape(ShapeId.from("example.errors#InvalidRequest")).members()) {
            new DeserializerGenerator(writer, member, symbols, model, Map.of(), null, "de", "member").run();
        }

        var source = writer.toString();
        if (external) {
            assertThat(source)
                    .contains("Reason.builder().deserializeMember(de, member).build()")
                    .contains("Code.builder().deserializeMember(de, member).build()")
                    .doesNotContain(".fromValue(");
        } else {
            assertThat(source)
                    .contains("Reason.fromValue(de.readString(member))")
                    .contains("Code.fromValue(de.readInteger(member))");
        }
    }
}
