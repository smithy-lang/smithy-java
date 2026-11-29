/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import software.amazon.smithy.model.node.ArrayNode;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.node.ObjectNode;

/**
 * The open loop's rates: for each case, the requests per second it is offered. The rates are absolute and frozen
 * in a file that is checked in. They are never recomputed from the server being measured, which would ask less
 * of a slower server.
 */
final class RateTable {

    static final String RESOURCE = "rate-table.json";
    /** The closed-loop level a proposed table is derived from, and the shares of its throughput. */
    static final int REFERENCE_CONCURRENCY = 256;
    static final List<Double> REFERENCE_SHARES = List.of(0.5, 0.8);

    private final String id;
    private final String sha256;
    private final Map<String, List<Long>> rates;

    private RateTable(String id, String sha256, Map<String, List<Long>> rates) {
        this.id = id;
        this.sha256 = sha256;
        this.rates = rates;
    }

    /** The table checked in next to the cases. */
    static RateTable load() {
        try (InputStream in = RateTable.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("The rate table " + RESOURCE + " is missing from the class path");
            }
            return parse(in.readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static RateTable parse(byte[] json) {
        ObjectNode node = Node.parse(new String(json, StandardCharsets.UTF_8)).expectObjectNode();
        Map<String, List<Long>> rates = new LinkedHashMap<>();
        node.expectObjectMember("rates").getStringMap().forEach((caseId, values) -> {
            List<Long> list = new ArrayList<>();
            for (Node value : values.expectArrayNode().getElements()) {
                long rate = value.expectNumberNode().getValue().longValue();
                if (rate <= 0) {
                    throw new IllegalArgumentException("Rate table: " + caseId + " has the rate " + rate);
                }
                list.add(rate);
            }
            rates.put(caseId, List.copyOf(list));
        });
        try {
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
            return new RateTable(node.expectStringMember("id").getValue(), digest, rates);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    String id() {
        return id;
    }

    /** The digest of the table's file: two results are comparable only if it is the same. */
    String sha256() {
        return sha256;
    }

    /** The rates of a case, or an empty list if the table has none for it. */
    List<Long> rates(String caseId) {
        return rates.getOrDefault(caseId, List.of());
    }

    /**
     * A table proposed from a closed-loop result: for every case measured at {@link #REFERENCE_CONCURRENCY}
     * connections, {@link #REFERENCE_SHARES} of its requests per second, to two significant figures. A person
     * checks it in; nothing reads a proposed table by itself.
     */
    static ObjectNode propose(ObjectNode closedLoopReport, String source) {
        ObjectNode metadata = closedLoopReport.expectObjectMember("metadata");
        Map<String, Node> rates = new TreeMap<>();
        for (Node node : closedLoopReport.expectArrayMember("benchmarks").getElements()) {
            ObjectNode benchmark = node.expectObjectNode();
            if (!benchmark.getStringMemberOrDefault("load_model", ServerRunReport.CLOSED_LOOP)
                    .equals(ServerRunReport.CLOSED_LOOP)
                    || benchmark.expectNumberMember("concurrency").getValue().intValue() != REFERENCE_CONCURRENCY) {
                continue;
            }
            double reference = benchmark.expectNumberMember("requests_per_sec").getValue().doubleValue();
            List<Node> values = new ArrayList<>();
            for (double share : REFERENCE_SHARES) {
                values.add(Node.from(twoSignificantFigures(reference * share)));
            }
            rates.put(benchmark.expectStringMember("case_id").getValue(), ArrayNode.fromNodes(values));
        }
        if (rates.isEmpty()) {
            throw new IllegalArgumentException("The result has no closed-loop benchmark at " + REFERENCE_CONCURRENCY
                    + " connections");
        }
        String instance = metadata.getStringMemberOrDefault("instance", "unknown");
        String commit = metadata.getStringMemberOrDefault("commit", "unknown");
        var ratesNode = Node.objectNodeBuilder();
        rates.forEach(ratesNode::withMember);
        return Node.objectNodeBuilder()
                .withMember("id", "proposed-" + instance + "-" + commit)
                .withMember("derived_from",
                        Node.objectNodeBuilder()
                                .withMember("result", source)
                                .withMember("schema", closedLoopReport.expectStringMember("schema").getValue())
                                .withMember("instance", instance)
                                .withMember("commit", commit)
                                .withMember("target", metadata.getStringMemberOrDefault("target", "unknown"))
                                .withMember("pinned", metadata.getBooleanMemberOrDefault("pinned", false))
                                .withMember("quick", metadata.getBooleanMemberOrDefault("quick", false))
                                .build())
                .withMember("method",
                        "per case, 50% and 80% of closed-loop requests per second at " + REFERENCE_CONCURRENCY
                                + " connections, rounded to two significant figures; requests per second")
                .withMember("rates", ratesNode.build())
                .build();
    }

    static long twoSignificantFigures(double value) {
        return new BigDecimal(value).round(new MathContext(2, RoundingMode.HALF_UP)).longValue();
    }
}
