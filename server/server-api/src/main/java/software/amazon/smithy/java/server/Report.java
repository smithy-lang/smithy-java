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
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import software.amazon.smithy.java.server.Assembler.Contribution;
import software.amazon.smithy.java.server.Assembler.Edge;
import software.amazon.smithy.java.server.Assembler.RuleState;
import software.amazon.smithy.java.server.PolicySelection.Policy;
import software.amazon.smithy.java.server.plugins.AssemblyReport;
import software.amazon.smithy.java.server.plugins.Band;
import software.amazon.smithy.java.server.plugins.HostedOperations;
import software.amazon.smithy.java.server.plugins.Participation;
import software.amazon.smithy.java.server.plugins.Point;

/** The account of one resolution. Immutable once made. */
final class Report implements AssemblyReport {

    private final List<PluginReport> plugins;
    private final Map<String, Contribution> contributions;
    private final Map<Point, List<Contribution>> ordered;
    /** For each point and node, the rule edges inside its band that leave it, in the order they are followed. */
    private final Map<Point, Map<Contribution, List<Edge>>> held;
    private final Map<Point, List<Placed>> placed = new EnumMap<>(Point.class);
    private final List<RuleReport> rules;
    private final List<String> ineffective;
    private final Names names;
    /** How many plugins an explicit environment made available, or -1 if plugins were discovered. */
    private final int explicitEnvironment;
    private final List<String> lifecycleOrder;
    private final PolicyReport policy;
    private final List<FeatureReport> features;
    private final List<ModelFeatureReport> modelFeatures;
    private final List<SettingReport> settings;
    private final EngineReport engine;
    private final List<SlotReport> slots;
    private final String text;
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
        this.names = names;
        this.contributions = Assembler.inKeyOrder(contributions);
        this.ordered = ordered;
        this.held = held;
        var pluginReports = new ArrayList<PluginReport>();
        for (var instance : instances) {
            var ids = new ArrayList<String>();
            for (var contribution : instance.contributions) {
                ids.add(contribution.id);
            }
            pluginReports.add(new PluginReport(instance.pluginId,
                    instance.name,
                    instance.originTexts(),
                    instance.implementation,
                    ids));
        }
        this.plugins = List.copyOf(pluginReports);
        for (var point : Point.values()) {
            var order = ordered.getOrDefault(point, List.of());
            var entries = new ArrayList<Placed>(order.size());
            for (int i = 0; i < order.size(); i++) {
                var contribution = order.get(i);
                entries.add(new Placed(contribution.id,
                        contribution.partitions.containsKey(point) && (contribution.partition(point) == Assembler.PREFIX
                                || contribution.partition(point) == Assembler.SUFFIX)
                                        ? null
                                        : Band
                                                .values()[contribution.partition(point) - 1],
                        Assembler.partitionName(contribution.partition(point)),
                        contribution.instance.origin,
                        contribution.participation,
                        i == 0 ? null : why(order.get(i - 1), contribution, point)));
            }
            placed.put(point, List.copyOf(entries));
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
        String body = body();
        this.digest = digest(body, contributions, names);
        this.text = body + "Digest " + digest + "\n";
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
        return placed.get(point);
    }

    @Override
    public Participation participation(String contribution) {
        return contribution(contribution).participation;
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
        var order = ordered.getOrDefault(point, List.of());
        var first = contribution(a);
        var second = contribution(b);
        int firstIndex = order.indexOf(first);
        int secondIndex = order.indexOf(second);
        if (firstIndex < 0 || secondIndex < 0) {
            throw new IllegalArgumentException((firstIndex < 0 ? a : b) + " does not take part at " + point);
        }
        if (first == second) {
            throw new IllegalArgumentException(a + " is one contribution");
        }
        return firstIndex < secondIndex
                ? why(first, second, point)
                : "no: " + b + " runs before " + a + " at " + point + " (" + why(second, first, point) + ")";
    }

    @Override
    public String digest() {
        return digest;
    }

    @Override
    public String toString() {
        return text;
    }

    private Contribution contribution(String id) {
        var contribution = contributions.get(id);
        if (contribution == null) {
            throw new IllegalArgumentException("There is no contribution " + id + ". Contributions: "
                    + contributions.keySet());
        }
        return contribution;
    }

    /** Why {@code first}, which is before {@code second} in the order of the point, is before it. */
    private String why(Contribution first, Contribution second, Point point) {
        int firstBand = first.partition(point);
        int secondBand = second.partition(point);
        if (firstBand != secondBand) {
            return "band: " + first.id + " is in " + Assembler.partitionName(firstBand) + " and " + second.id
                    + " is in " + Assembler.partitionName(secondBand);
        }
        var out = held.get(point);
        var path = path(first, second, out);
        if (path != null) {
            var ids = new StringBuilder(path.size() == 1 ? "rule " : "rules ");
            for (int i = 0; i < path.size(); i++) {
                ids.append(i == 0 ? "" : ", then ").append(path.get(i).ruleId());
            }
            return ids.toString();
        }
        String tie = "tie-break: " + declared(first, second);
        if (first.key.compareTo(second.key) < 0) {
            return tie;
        }
        // The key alone would have put the second first: it was not ready, because a rule made it wait for
        // something that had not run yet. That rule is not a rule between these two.
        var order = ordered.get(point);
        int placedAt = order.indexOf(first);
        Edge blocking = null;
        for (int i = placedAt + 1; i < order.size() && blocking == null; i++) {
            for (var edge : out.get(order.get(i))) {
                if (edge.to() == second) {
                    blocking = edge;
                    break;
                }
            }
        }
        return blocking == null
                ? tie
                : tie + "; " + second.id + " was waiting for " + blocking.from().id + " (rule " + blocking.ruleId()
                        + ")";
    }

    private static String declared(Contribution first, Contribution second) {
        if (first.instance == second.instance) {
            return "the " + ordinal(first.key.index() + 1) + " and " + ordinal(second.key.index() + 1)
                    + " contributions of " + first.instance.label();
        }
        int firstGroup = first.key.group();
        int secondGroup = second.key.group();
        if (firstGroup != secondGroup) {
            return group(firstGroup) + " comes before " + group(secondGroup);
        }
        if (first.key.position() == second.key.position()) {
            return firstGroup == 0
                    ? "declared together, " + ordinal(first.key.position()) + "; by plugin id and instance name"
                    : "neither was declared by the application; by plugin id";
        }
        return (firstGroup == 0 ? "declared " : "added by the policy ") + ordinal(first.key.position()) + " and "
                + ordinal(second.key.position());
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

    /** The shortest path of rule edges from one node to another, or null. */
    private static List<Edge> path(Contribution from, Contribution to, Map<Contribution, List<Edge>> out) {
        Map<Contribution, Edge> via = new IdentityHashMap<>();
        var queue = new ArrayDeque<Contribution>();
        queue.add(from);
        while (!queue.isEmpty()) {
            var at = queue.poll();
            for (var edge : out.get(at)) {
                if (edge.to() != from && via.putIfAbsent(edge.to(), edge) == null) {
                    if (edge.to() == to) {
                        var path = new ArrayDeque<Edge>();
                        for (var step = edge; step != null; step = via.get(step.from())) {
                            path.addFirst(step);
                        }
                        return List.copyOf(path);
                    }
                    queue.add(edge.to());
                }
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
                var contribution = contributions.get(id);
                text.append("      ")
                        .append(id)
                        .append("   ")
                        .append(Assembler.typeName(contribution.interceptor))
                        .append("   (")
                        .append(names.requests(contribution.participation))
                        .append(")\n");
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
        for (var point : Point.values()) {
            var entries = placed.get(point);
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
    private static String digest(String body, List<Contribution> contributions, Names names) {
        try {
            var sha = MessageDigest.getInstance("SHA-256");
            sha.update(body.getBytes(StandardCharsets.UTF_8));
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
