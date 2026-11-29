/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.node.ObjectNode;

class RateTableTest {

    @Test
    void theCheckedInTableHasAbsoluteRatesForCanonicalCases() {
        RateTable table = RateTable.load();

        assertThat(table.id()).isNotBlank();
        assertThat(table.sha256()).hasSize(64);
        assertThat(table.rates("rpcv2Cbor_GetItemOutput_S")).containsExactly(630_000L, 1_000_000L);
        assertThat(table.rates("not a case")).isEmpty();
        var canonical = ServerCases.canonicalIds();
        int withRates = 0;
        for (String caseId : canonical) {
            withRates += table.rates(caseId).isEmpty() ? 0 : 1;
        }
        assertThat(withRates).as("every entry of the table is a canonical case").isEqualTo(6);
    }

    @Test
    void theTablesIdentityIsItsContent() {
        byte[] one = "{\"id\": \"t\", \"rates\": {\"a\": [100, 200]}}".getBytes(StandardCharsets.UTF_8);
        byte[] other = "{\"id\": \"t\", \"rates\": {\"a\": [100, 300]}}".getBytes(StandardCharsets.UTF_8);

        assertThat(RateTable.parse(one).sha256()).isEqualTo(RateTable.parse(one).sha256());
        assertThat(RateTable.parse(one).sha256()).isNotEqualTo(RateTable.parse(other).sha256());
        assertThat(RateTable.parse(one).rates("a")).containsExactly(100L, 200L);
    }

    @Test
    void rejectsARateThatIsNotPositive() {
        byte[] bad = "{\"id\": \"t\", \"rates\": {\"a\": [0]}}".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> RateTable.parse(bad)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void roundsToTwoSignificantFigures() {
        assertThat(RateTable.twoSignificantFigures(628_785.37)).isEqualTo(630_000);
        assertThat(RateTable.twoSignificantFigures(1_006_056.6)).isEqualTo(1_000_000);
        assertThat(RateTable.twoSignificantFigures(443_444.2)).isEqualTo(440_000);
        assertThat(RateTable.twoSignificantFigures(95.5)).isEqualTo(96);
        assertThat(RateTable.twoSignificantFigures(7)).isEqualTo(7);
    }

    @Test
    void proposesHalfAndFourFifthsOfClosedLoopThroughputAtTheOperatingPoint() {
        ObjectNode report = Node.parse("""
                {"schema": "smithy-java/server-benchmark/2",
                 "metadata": {"instance": "m7i.metal-24xl", "commit": "abc", "target": "current-netty",
                              "pinned": true, "quick": false},
                 "benchmarks": [
                   {"case_id": "a", "load_model": "closed_loop", "concurrency": 1, "requests_per_sec": 23787.0},
                   {"case_id": "a", "load_model": "closed_loop", "concurrency": 256, "requests_per_sec": 1257570.74},
                   {"case_id": "b", "concurrency": 256, "requests_per_sec": 554305.27},
                   {"case_id": "c", "load_model": "open_loop", "concurrency": 256, "requests_per_sec": 1.0}
                 ]}""").expectObjectNode();

        ObjectNode proposed = RateTable.propose(report, "run.json");
        RateTable table = RateTable.parse(Node.printJson(proposed).getBytes(StandardCharsets.UTF_8));

        assertThat(table.rates("a")).containsExactly(630_000L, 1_000_000L);
        assertThat(table.rates("b")).as("results from before load_model was recorded are closed loop")
                .containsExactly(280_000L, 440_000L);
        assertThat(table.rates("c")).as("open-loop entries are not a reference").isEmpty();
        assertThat(table.id()).isEqualTo("proposed-m7i.metal-24xl-abc");
        assertThat(proposed.expectObjectMember("derived_from").expectStringMember("result").getValue())
                .isEqualTo("run.json");
    }

    @Test
    void refusesAResultWithoutTheOperatingPoint() {
        ObjectNode report = Node.parse("""
                {"schema": "s", "metadata": {},
                 "benchmarks": [{"case_id": "a", "concurrency": 64, "requests_per_sec": 5.0}]}""").expectObjectNode();

        assertThatThrownBy(() -> RateTable.propose(report, "run.json")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("256 connections");
    }
}
