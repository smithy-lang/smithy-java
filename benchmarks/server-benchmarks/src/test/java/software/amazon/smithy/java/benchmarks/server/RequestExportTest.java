/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.node.ObjectNode;

class RequestExportTest {

    @Test
    void exportsEveryCaseOfTheCarriedProtocolsAndIsRepeatable(@TempDir Path first, @TempDir Path second)
            throws IOException {
        assertThat(RequestExport.export(first)).isEqualTo(61);
        assertThat(RequestExport.export(second)).isEqualTo(61);

        ObjectNode manifest = Node.parse(Files.readString(first.resolve(RequestExport.MANIFEST))).expectObjectNode();
        assertThat(Files.readString(second.resolve(RequestExport.MANIFEST)))
                .isEqualTo(Files.readString(first.resolve(RequestExport.MANIFEST)));
        assertThat(manifest.expectStringMember("format").getValue()).isEqualTo(RequestExport.FORMAT);
        assertThat(manifest.expectObjectMember("excluded_protocols").getStringMap()).containsOnlyKeys("restXml");
        assertThat(manifest.expectNumberMember("excluded_case_count").getValue().intValue()).isEqualTo(10);
        var cases = manifest.expectArrayMember("cases").getElements();
        assertThat(cases).hasSize(61);
        for (Node node : cases) {
            ObjectNode entry = node.expectObjectNode();
            String id = entry.expectStringMember("id").getValue();
            assertThat(id).doesNotStartWith("restXml_");
            byte[] wire = Files.readAllBytes(first.resolve(entry.expectStringMember("file").getValue()));
            assertThat(Files.readAllBytes(second.resolve(id + ".http"))).as(id).isEqualTo(wire);

            String text = new String(wire, StandardCharsets.ISO_8859_1);
            int headEnd = text.indexOf("\r\n\r\n") + 4;
            assertThat(text).as(id)
                    .startsWith(entry.expectStringMember("method").getValue() + " "
                            + entry.expectStringMember("target").getValue() + " HTTP/1.1\r\nHost: benchmark.test\r\n");
            assertThat(wire.length).as(id).isEqualTo(entry.expectNumberMember("request_bytes").getValue().intValue());
            assertThat(wire.length - headEnd).as(id)
                    .isEqualTo(entry.expectNumberMember("body_bytes").getValue().intValue());
            assertThat(text.substring(0, headEnd)).as(id)
                    .contains("20250101T000000Z")
                    .contains("user-agent: smithy-java/")
                    .contains(" os/other#0 lang/java#0");
            assertThat(entry.getObjectMember("minimal_input").isPresent()).as(id)
                    .isEqualTo(entry.expectStringMember("source").getValue().equals("response"));
        }
    }
}
