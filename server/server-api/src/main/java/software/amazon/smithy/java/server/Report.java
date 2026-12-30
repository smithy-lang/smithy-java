/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.metrics.LevelKey;
import software.amazon.smithy.java.server.Assembler.Contribution;
import software.amazon.smithy.java.server.Assembler.Edge;
import software.amazon.smithy.java.server.Assembler.RuleState;
import software.amazon.smithy.java.server.Assembler.TieKey;
import software.amazon.smithy.java.server.PolicySelection.Policy;
import software.amazon.smithy.java.server.plugins.AssemblyReport;
import software.amazon.smithy.java.server.plugins.Band;
import software.amazon.smithy.java.server.plugins.HostedOperations;
import software.amazon.smithy.java.server.plugins.Participation;
import software.amazon.smithy.java.server.plugins.Point;

/**
 * The account of one resolution. Immutable once made.
 *
 * <p>A configuration carries its report, and a running server holds the configuration, so this keeps what it
 * needs to answer and nothing of the resolver's working state: no binding, no scope and no plugin object. Each
 * contribution is a few strings and its tie key; each point is an array of positions. The text is made when it is
 * asked for; only its digest is kept.
 */
final class Report implements AssemblyReport {

    /**
     * A contribution as the report knows it.
     *
     * @param origin the builder call or the requirement that brought its instance
     * @param instance the instance as it is written, such as {@code example.audit[admin]}
     * @param type the class of its interceptor
     * @param requests the requests it takes part in, in a few words
     */
    private record Node(
            String id,
            TieKey key,
            String origin,
            String instance,
            String type,
            String requests,
            Participation participation) {

        boolean sameInstance(Node other) {
            return key.group() == other.key.group() && key.position() == other.key.position()
                    && key.plugin().equals(other.key.plugin())
                    && key.instance().equals(other.key.instance());
        }
    }

    private static final Point[] POINTS = Point.values();
    private static final int[] NONE = new int[0];

    private final List<PluginReport> plugins;
    private final List<Node> nodes;
    private final Map<String, Integer> nodeIndexes = new HashMap<>();
    /** For each point by ordinal, the nodes in the order they run, and the partition of each. */
    private final int[][] orderAt = new int[POINTS.length][];
    private final byte[][] partitionAt = new byte[POINTS.length][];
    /**
     * For each point by ordinal, the rule edges inside a partition, as pairs of nodes (from, to), in the order
     * they are followed, with the rule of each.
     */
    private final int[][] edgesAt = new int[POINTS.length][];
    private final String[][] edgeRulesAt = new String[POINTS.length][];
    private final List<RuleReport> rules;
    private final List<String> ineffective;
    /** How many plugins an explicit environment made available, or -1 if plugins were discovered. */
    private final int explicitEnvironment;
    private final List<String> lifecycleOrder;
    private final PolicyReport policy;
    private final List<FeatureReport> features;
    private final List<ModelFeatureReport> modelFeatures;
    private final List<SettingReport> settings;
    private final EngineReport engine;
    private final List<SlotReport> slots;
    private final List<String> metricsSinks;
    private final List<String> metricKeys;
    private final List<String> additionalProtocols;
    private final List<String> healthChecks;
    private final String digest;

    Report(
            Instances active,
            List<Contribution> contributions,
            Map<Point, List<Contribution>> ordered,
            Map<Point, Map<Contribution, List<Edge>>> held,
            Map<String, RuleState> rules,
            Names names,
            Settings settings,
            Settings.Engine engine,
            Slots slots,
            Policy policy,
            List<String> lifecycleOrder
    ) {
        this.lifecycleOrder = List.copyOf(lifecycleOrder);
        this.policy = policy.report();
        var instances = active.all;
        this.explicitEnvironment = active.explicit ? active.catalog.size() : -1;
        this.features = List.copyOf(active.reports);
        this.modelFeatures = List.copyOf(active.modelReports);
        this.settings = List.copyOf(settings.reports);
        this.engine = engine.report();
        this.slots = List.copyOf(slots.reports);
        this.metricsSinks = List.copyOf(slots.sinkLines);
        var keyNames = new ArrayList<String>();
        for (var key : slots.metricKeys) {
            // A key is its kind, its name and its unit: a count and a property of one name are two keys.
            String kind = key.getClass().getSimpleName().replace("Key", "").toLowerCase(java.util.Locale.ROOT);
            String unit = key instanceof CountKey count ? " in " + count.unit()
                    : key instanceof LevelKey level ? " in " + level.unit() : "";
            keyNames.add(kind + " " + key.name() + unit);
        }
        this.metricKeys = List.copyOf(keyNames);
        var protocolIds = new ArrayList<String>();
        for (var protocol : slots.protocols) {
            protocolIds.add(protocol.toString());
        }
        protocolIds.sort(null);
        this.additionalProtocols = List.copyOf(protocolIds);
        this.healthChecks = List.copyOf(slots.healthChecks.keySet());
        var pluginReports = new ArrayList<PluginReport>();
        for (var instance : instances) {
            var ids = new ArrayList<String>();
            for (var contribution : instance.contributions) {
                ids.add(contribution.id);
            }
            var others = new ArrayList<String>();
            for (var offer : instance.offers) {
                others.add(offer.id + "   offer for " + offer.slot + (offer.optional ? ", optional" : ""));
            }
            for (var sink : instance.sinks) {
                others.add(sink.id() + "   metrics sink");
            }
            for (var lifecycle : instance.lifecycles) {
                others.add(lifecycle.id + "   lifecycle");
            }
            pluginReports.add(new PluginReport(instance.pluginId,
                    instance.name,
                    instance.originTexts(),
                    instance.implementation,
                    ids,
                    others));
        }
        this.plugins = List.copyOf(pluginReports);
        var all = new ArrayList<Node>(contributions.size());
        Map<Contribution, Integer> indexes = new IdentityHashMap<>();
        for (var contribution : contributions) {
            indexes.put(contribution, all.size());
            nodeIndexes.put(contribution.id, all.size());
            all.add(new Node(contribution.id,
                    contribution.key,
                    contribution.instance.origin,
                    contribution.instance.label(),
                    Assembler.typeName(contribution.interceptor),
                    names.requests(contribution.participation),
                    contribution.participation));
        }
        this.nodes = List.copyOf(all);
        for (var point : POINTS) {
            var order = ordered.getOrDefault(point, List.of());
            int[] positions = new int[order.size()];
            byte[] partitions = new byte[order.size()];
            var edges = new ArrayList<Edge>();
            for (int i = 0; i < positions.length; i++) {
                var contribution = order.get(i);
                positions[i] = indexes.get(contribution);
                partitions[i] = (byte) contribution.partition(point);
                edges.addAll(held.get(point).get(contribution));
            }
            orderAt[point.ordinal()] = positions.length == 0 ? NONE : positions;
            partitionAt[point.ordinal()] = partitions;
            if (!edges.isEmpty()) {
                // Kept in the order a node's edges are followed in: by the key of the target, then by rule id.
                edges.sort(Assembler.EDGE_ORDER);
                int[] pairs = new int[edges.size() * 2];
                String[] ruleIds = new String[edges.size()];
                for (int i = 0; i < ruleIds.length; i++) {
                    pairs[2 * i] = indexes.get(edges.get(i).from());
                    pairs[2 * i + 1] = indexes.get(edges.get(i).to());
                    ruleIds[i] = edges.get(i).ruleId();
                }
                edgesAt[point.ordinal()] = pairs;
                edgeRulesAt[point.ordinal()] = ruleIds;
            }
        }
        var ruleReports = new ArrayList<RuleReport>();
        for (var state : rules.values()) {
            var points = new ArrayList<RuleAtPoint>();
            for (var atPoint : state.targets.entrySet()) {
                points.add(new RuleAtPoint(atPoint.getKey(), atPoint.getValue(), state.implied.get(atPoint.getKey())));
            }
            ruleReports.add(new RuleReport(state.declared.id(), state.outcome, state.detail, points));
        }
        this.rules = List.copyOf(ruleReports);
        var takesPartNowhere = new ArrayList<String>();
        for (var contribution : contributions) {
            if (!contribution.effective()) {
                takesPartNowhere.add(contribution.id + ": " + (contribution.points.isEmpty()
                        ? "its interceptor overrides no hook and wraps no call"
                        : "no request reaches " + contribution.points + " for it ("
                                + names.requests(contribution.participation)
                                + ")"));
            }
        }
        this.ineffective = List.copyOf(takesPartNowhere);
        this.digest = digest(body(), contributions, names, this.settings);
    }

    @Override
    public List<PluginReport> plugins() {
        return plugins;
    }

    @Override
    public PolicyReport policy() {
        return policy;
    }

    @Override
    public List<FeatureReport> features() {
        return features;
    }

    @Override
    public List<ModelFeatureReport> modelFeatures() {
        return modelFeatures;
    }

    @Override
    public List<SlotReport> slots() {
        return slots;
    }

    @Override
    public List<String> metricsSinks() {
        return metricsSinks;
    }

    @Override
    public List<String> metricKeys() {
        return metricKeys;
    }

    @Override
    public List<String> additionalProtocols() {
        return additionalProtocols;
    }

    @Override
    public List<String> healthChecks() {
        return healthChecks;
    }

    @Override
    public List<SettingReport> settings() {
        return settings;
    }

    @Override
    public EngineReport engine() {
        return engine;
    }

    @Override
    public List<String> lifecycleOrder() {
        return lifecycleOrder;
    }

    @Override
    public List<Placed> order(Point point) {
        int[] order = orderAt[point.ordinal()];
        byte[] partitions = partitionAt[point.ordinal()];
        var entries = new ArrayList<Placed>(order.length);
        for (int i = 0; i < order.length; i++) {
            var node = nodes.get(order[i]);
            int partition = partitions[i];
            entries.add(new Placed(node.id(),
                    partition == Assembler.PREFIX || partition == Assembler.SUFFIX ? null
                            : Band.values()[partition - 1],
                    Assembler.partitionName(partition),
                    node.origin(),
                    node.participation(),
                    i == 0 ? null : why(point, i - 1, i)));
        }
        return List.copyOf(entries);
    }

    @Override
    public Participation participation(String contribution) {
        return nodes.get(node(contribution)).participation();
    }

    @Override
    public List<String> ineffective() {
        return ineffective;
    }

    @Override
    public List<RuleReport> rules() {
        return rules;
    }

    @Override
    public String whyBefore(String a, String b, Point point) {
        int first = position(point, node(a));
        int second = position(point, node(b));
        if (first < 0 || second < 0) {
            throw new IllegalArgumentException((first < 0 ? a : b) + " does not take part at " + point);
        }
        if (first == second) {
            throw new IllegalArgumentException(a + " is one contribution");
        }
        return first < second
                ? why(point, first, second)
                : "no: " + b + " runs before " + a + " at " + point + " (" + why(point, second, first) + ")";
    }

    @Override
    public String digest() {
        return digest;
    }

    @Override
    public String toString() {
        return body() + "Digest " + digest + "\n";
    }

    private int node(String id) {
        var index = nodeIndexes.get(id);
        if (index == null) {
            var ids = new ArrayList<String>();
            for (var node : nodes) {
                ids.add(node.id());
            }
            throw new IllegalArgumentException("There is no contribution " + id + ". Contributions: " + ids);
        }
        return index;
    }

    /** Where a node is in the order of a point, or -1. */
    private int position(Point point, int node) {
        int[] order = orderAt[point.ordinal()];
        for (int i = 0; i < order.length; i++) {
            if (order[i] == node) {
                return i;
            }
        }
        return -1;
    }

    /** Why the node at one position of a point's order is before the node at a later position. */
    private String why(Point point, int firstPosition, int secondPosition) {
        int[] order = orderAt[point.ordinal()];
        byte[] partitions = partitionAt[point.ordinal()];
        var first = nodes.get(order[firstPosition]);
        var second = nodes.get(order[secondPosition]);
        if (partitions[firstPosition] != partitions[secondPosition]) {
            return "band: " + first.id() + " is in " + Assembler.partitionName(partitions[firstPosition]) + " and "
                    + second.id() + " is in " + Assembler.partitionName(partitions[secondPosition]);
        }
        int[] edges = edgesAt[point.ordinal()];
        String[] ruleIds = edgeRulesAt[point.ordinal()];
        if (edges == null) {
            return "tie-break: " + declared(first, second);
        }
        var path = path(order[firstPosition], order[secondPosition], edges);
        if (path != null) {
            var ids = new StringBuilder(path.size() == 1 ? "rule " : "rules ");
            for (int i = 0; i < path.size(); i++) {
                ids.append(i == 0 ? "" : ", then ").append(ruleIds[path.get(i)]);
            }
            return ids.toString();
        }
        String tie = "tie-break: " + declared(first, second);
        if (first.key().compareTo(second.key()) < 0) {
            return tie;
        }
        // The key alone would have put the second first: it was not ready, because a rule made it wait for
        // something that had not run yet. That rule is not a rule between these two.
        for (int i = firstPosition + 1; i < order.length; i++) {
            for (int edge = 0; edge < ruleIds.length; edge++) {
                if (edges[2 * edge] == order[i] && edges[2 * edge + 1] == order[secondPosition]) {
                    return tie + "; " + second.id() + " was waiting for " + nodes.get(order[i]).id() + " (rule "
                            + ruleIds[edge] + ")";
                }
            }
        }
        return tie;
    }

    private static String declared(Node first, Node second) {
        if (first.sameInstance(second)) {
            return "the " + ordinal(first.key().index() + 1) + " and " + ordinal(second.key().index() + 1)
                    + " contributions of " + first.instance();
        }
        int firstGroup = first.key().group();
        int secondGroup = second.key().group();
        if (firstGroup != secondGroup) {
            return group(firstGroup) + " comes before " + group(secondGroup);
        }
        if (first.key().position() == second.key().position()) {
            return firstGroup == 0
                    ? "declared together, " + ordinal(first.key().position()) + "; by plugin id and instance name"
                    : "neither was declared by the application; by plugin id";
        }
        return (firstGroup == 0 ? "declared " : "added by the policy ") + ordinal(first.key().position()) + " and "
                + ordinal(second.key().position());
    }

    private static String group(int group) {
        return switch (group) {
            case 0 -> "what the application declared";
            case 1 -> "what only the policy added";
            default -> "what is only required";
        };
    }

    static String ordinal(int number) {
        int tens = number % 100;
        String suffix = tens >= 11 && tens <= 13 ? "th" : switch (number % 10) {
            case 1 -> "st";
            case 2 -> "nd";
            case 3 -> "rd";
            default -> "th";
        };
        return number + suffix;
    }

    /**
     * The shortest path of rule edges from one node to another, as the indexes of its edges, or null.
     *
     * @param edges pairs of nodes (from, to)
     */
    private static List<Integer> path(int from, int to, int[] edges) {
        Map<Integer, Integer> via = new HashMap<>();
        var queue = new ArrayDeque<Integer>();
        queue.add(from);
        while (!queue.isEmpty()) {
            int at = queue.poll();
            for (int edge = 0; edge < edges.length / 2; edge++) {
                int next = edges[2 * edge + 1];
                if (edges[2 * edge] != at || next == from || via.putIfAbsent(next, edge) != null) {
                    continue;
                }
                if (next == to) {
                    var path = new ArrayDeque<Integer>();
                    for (Integer step = edge; step != null; step = via.get(edges[2 * step])) {
                        path.addFirst(step);
                    }
                    return List.copyOf(path);
                }
                queue.add(next);
            }
        }
        return null;
    }

    /**
     * How the operations a server hosts are written. A service is told from another by identity, so two hosted
     * services with one shape id are told apart by their position among the services.
     */
    static final class Names {
        private final HostedOperations hosted;
        private final Map<Service, String> services = new IdentityHashMap<>();
        /** Each service's position among the hosted services, from 0. */
        private final Map<Service, Integer> positions = new IdentityHashMap<>();

        Names(HostedOperations hosted) {
            this.hosted = hosted;
            Map<String, Integer> count = new HashMap<>();
            for (var service : hosted.services()) {
                count.merge(id(service), 1, Integer::sum);
            }
            int position = 0;
            for (var service : hosted.services()) {
                positions.put(service, position);
                position++;
                String id = id(service);
                services.put(service, count.get(id) > 1 ? id + " (service " + position + ")" : id);
            }
        }

        private static String id(Service service) {
            return service.schema() == null ? "a service without a schema" : service.schema().id().toString();
        }

        HostedOperations hosted() {
            return hosted;
        }

        /** An operation, with its service when the server hosts more than one. */
        String operation(Participation.RoutedOperation routed) {
            String operation = routed.operation().getApiOperation().schema().id().toString();
            return hosted.services().size() > 1 ? operation + " of " + services.get(routed.service()) : operation;
        }

        /** The requests a contribution takes part in, in a few words. */
        String requests(Participation participation) {
            if (participation.everyOperation()) {
                return "every request";
            }
            var operations = participation.operations();
            var text = new StringBuilder("routed: ").append(operations.size())
                    .append(operations.size() == 1 ? " operation" : " operations");
            if (!operations.isEmpty() && operations.size() <= 3) {
                text.append(" (");
                for (int i = 0; i < operations.size(); i++) {
                    text.append(i == 0 ? "" : ", ").append(operation(operations.get(i)));
                }
                text.append(')');
            }
            text.append(participation.beforeRouting() ? "; before routing" : "; not before routing");
            text.append(participation.unrouted() ? "; unrouted" : "; not unrouted");
            return text.toString();
        }
    }

    private String body() {
        var text = new StringBuilder();
        if (policy.stated() != null) {
            text.append("Policy stated: ")
                    .append(policy.stated())
                    .append("   (")
                    .append(String.join("; ", policy.statedBy()))
                    .append(")\n");
            text.append("Policy in effect: ")
                    .append(policy.stated())
                    .append(' ')
                    .append(policy.version())
                    .append("   (")
                    .append(policy.provider())
                    .append(")\n");
            for (var statement : policy.statements()) {
                text.append("  ").append(statement).append('\n');
            }
        } else if (!policy.notInEffect().isEmpty()) {
            text.append("Policy: none stated\n");
        }
        for (var present : policy.notInEffect()) {
            text.append("Present, not in effect: ").append(present).append('\n');
        }
        if (explicitEnvironment >= 0) {
            text.append("Plugin environment: explicit, ").append(explicitEnvironment).append(" available\n");
        }
        text.append("Plugins and registrations\n");
        for (var plugin : plugins) {
            text.append("  ")
                    .append(plugin.instance().isEmpty() ? plugin.id() : plugin.id() + "[" + plugin.instance() + "]")
                    .append("   ")
                    .append(String.join("; ", plugin.origins()))
                    .append(", ")
                    .append(plugin.implementation())
                    .append('\n');
            for (var id : plugin.contributions()) {
                var node = nodes.get(nodeIndexes.get(id));
                text.append("      ")
                        .append(id)
                        .append("   ")
                        .append(node.type())
                        .append("   (")
                        .append(node.requests())
                        .append(")\n");
            }
            for (var other : plugin.others()) {
                text.append("      ").append(other).append('\n');
            }
        }
        if (!features.isEmpty()) {
            text.append("Features\n");
            for (var feature : features) {
                text.append("  ")
                        .append(feature.id())
                        .append("   provided by ")
                        .append(feature.provider())
                        .append(" (")
                        .append(feature.why())
                        .append(")\n");
                for (var instance : feature.instances()) {
                    text.append("      ").append(instance).append('\n');
                }
            }
        }
        if (!modelFeatures.isEmpty()) {
            text.append("Model-declared features\n");
            for (var declared : modelFeatures) {
                text.append("  ")
                        .append(declared.feature())
                        .append("   ")
                        .append(declared.declaration())
                        .append('\n')
                        .append("        ")
                        .append(switch (declared.outcome()) {
                            case BOUND -> "bound: ";
                            case SUPERSEDED -> "superseded by ";
                            case OPTED_OUT -> "opted out by ";
                            case INEFFECTIVE -> "ineffective: ";
                        })
                        .append(declared.detail())
                        .append('\n');
                if (declared.settings() != null) {
                    text.append("        settings from the trait: ").append(declared.settings()).append('\n');
                }
            }
        }
        text.append("Engine: ")
                .append(engine.name() == null ? "" : engine.name() + ", " + engine.implementation() + "; ")
                .append(engine.why())
                .append('\n');
        boolean anySetting = false;
        for (var setting : settings) {
            if (setting.why().equals("the server's default")) {
                continue;
            }
            text.append(anySetting ? "" : "Settings (the others have the server's defaults)\n");
            anySetting = true;
            text.append("  ")
                    .append(setting.name())
                    .append(" = ")
                    .append(setting.value())
                    .append("   ")
                    .append(setting.why())
                    .append('\n');
        }
        if (!slots.isEmpty()) {
            text.append("Slots\n");
            for (var slot : slots) {
                text.append("  ")
                        .append(slot.slot())
                        .append("   ")
                        .append(slot.owner())
                        .append("   ")
                        .append(slot.why());
                if (!slot.dropped().isEmpty()) {
                    text.append("; dropped: ").append(slot.dropped());
                }
                text.append('\n');
            }
        }
        if (!metricsSinks.isEmpty()) {
            text.append("Metrics sinks, in the order they are handed a record\n");
            for (int i = 0; i < metricsSinks.size(); i++) {
                text.append("  ").append(i + 1).append(' ').append(metricsSinks.get(i)).append('\n');
            }
        }
        if (!metricKeys.isEmpty()) {
            text.append("Metric keys with a fixed place in a record: ")
                    .append(String.join(", ", metricKeys))
                    .append('\n');
        }
        if (!additionalProtocols.isEmpty()) {
            text.append("Additional protocols: ").append(String.join(", ", additionalProtocols)).append('\n');
        }
        if (!healthChecks.isEmpty()) {
            text.append("Health checks, unauthenticated: ").append(String.join(", ", healthChecks)).append('\n');
        }
        for (var point : Point.values()) {
            var entries = order(point);
            if (entries.isEmpty()) {
                continue;
            }
            text.append(point).append(point == Point.INTERCEPT_CALL ? " (first is outermost)\n" : "\n");
            for (int i = 0; i < entries.size(); i++) {
                var entry = entries.get(i);
                text.append("  ")
                        .append(i + 1)
                        .append(' ')
                        .append(entry.id())
                        .append("   ")
                        .append(entry.partition())
                        .append("   ")
                        .append(entry.origin());
                if (entry.why() != null) {
                    text.append("   ").append(entry.why());
                }
                text.append('\n');
            }
        }
        if (!lifecycleOrder.isEmpty()) {
            text.append("Lifecycles, in the order they start; they stop in the reverse\n");
            for (int i = 0; i < lifecycleOrder.size(); i++) {
                text.append("  ").append(i + 1).append(' ').append(lifecycleOrder.get(i)).append('\n');
            }
        }
        if (!rules.isEmpty()) {
            text.append("Rules\n");
            for (var rule : rules) {
                text.append("  ").append(rule.id()).append("   ");
                switch (rule.outcome()) {
                    case WAIVED -> text.append("waived with ServerBuilder.waiveRule: ").append(rule.detail());
                    case DROPPED -> text.append("dropped: ").append(rule.detail());
                    case APPLIED -> {
                        text.append("applied at ");
                        for (int i = 0; i < rule.points().size(); i++) {
                            var atPoint = rule.points().get(i);
                            text.append(i == 0 ? "" : ", ")
                                    .append(atPoint.point())
                                    .append(' ')
                                    .append(atPoint.targets());
                            if (!atPoint.impliedByBands().isEmpty()) {
                                text.append(" (implied by the bands: ").append(atPoint.impliedByBands()).append(')');
                            }
                        }
                    }
                    default -> throw new IllegalStateException(rule.outcome().toString());
                }
                text.append('\n');
            }
        }
        if (!ineffective.isEmpty()) {
            text.append("Ineffective (in no order, and no rule's target)\n");
            for (var line : ineffective) {
                text.append("  ").append(line).append('\n');
            }
        }
        return text.toString();
    }

    /** Of the text, and of what the text abbreviates: every operation each scope selected, service by service. */
    private static String digest(
            String body,
            List<Contribution> contributions,
            Names names,
            List<SettingReport> settings
    ) {
        try {
            var sha = MessageDigest.getInstance("SHA-256");
            sha.update(body.getBytes(StandardCharsets.UTF_8));
            // The text leaves out the settings that have the server's defaults. Their values are decisions too:
            // a default that changes from one release to the next changes the digest.
            for (var setting : settings) {
                sha.update((byte) 2);
                sha.update((setting.name() + "=" + setting.value()).getBytes(StandardCharsets.UTF_8));
            }
            for (var contribution : contributions) {
                sha.update((byte) 0);
                sha.update(contribution.id.getBytes(StandardCharsets.UTF_8));
                for (var routed : contribution.participation.operations()) {
                    // The position of the service tells two hosted services with one shape id apart.
                    sha.update((byte) 1);
                    sha.update((names.positions.get(routed.service()) + " " + names.services.get(routed.service())
                            + " " + routed.operation().getApiOperation().schema().id())
                            .getBytes(StandardCharsets.UTF_8));
                }
            }
            return HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
