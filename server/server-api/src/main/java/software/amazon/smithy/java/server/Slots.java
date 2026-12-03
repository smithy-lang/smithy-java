/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import software.amazon.smithy.java.metrics.MetricKey;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.metrics.MetricsWriterFactory;
import software.amazon.smithy.java.server.Assembler.Instance;
import software.amazon.smithy.java.server.Assembler.Offer;
import software.amazon.smithy.java.server.Assembler.TieKey;
import software.amazon.smithy.java.server.Declarations.Select;
import software.amazon.smithy.java.server.PolicySelection.Policy;
import software.amazon.smithy.java.server.auth.Authenticator;
import software.amazon.smithy.java.server.auth.Authorizer;
import software.amazon.smithy.java.server.plugins.AssemblyReport.SlotReport;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerPolicy;
import software.amazon.smithy.java.server.plugins.Slot;
import software.amazon.smithy.java.server.plugins.SlotOffer;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Who owns each thing a server has one of, and the things that add up: sinks, metric keys, protocols.
 *
 * <p>An owner is the application's own value or the offer it selected, else the only offer. Several offers with
 * nothing to choose between them are an error; an offer that loses is dropped if it is optional and an error if
 * it is not. The order of plugins never chooses.
 */
final class Slots {

    /** A plugin's offer to own a slot. */
    static final class PluginOffer implements SlotOffer {
        final Slot slot;
        final String id;
        final Instance instance;
        final Object value;
        boolean optional;
        private boolean closed;

        PluginOffer(Slot slot, String id, Instance instance, Object value) {
            this.slot = slot;
            this.id = id;
            this.instance = instance;
            this.value = value;
        }

        @Override
        public SlotOffer optional() {
            if (closed) {
                throw new IllegalStateException("An offer is written while its plugin's assemble runs, and not "
                        + "afterwards");
            }
            optional = true;
            return this;
        }

        void close() {
            closed = true;
        }

        String describe() {
            return id + "   offered by plugin " + instance.pluginId + " (" + String.join("; ", instance.originTexts())
                    + "); "
                    + (optional ? "optional" : "must own");
        }
    }

    /** A sink, from the application or a plugin, with what orders it among the sinks. */
    record Sink(TieKey key, String id, String origin, MetricsSink sink) {}

    private final Policy policy;
    Authorizer authorizer;
    MetricsWriterFactory metricsFactory;
    final List<Authenticator> authenticators = new ArrayList<>();
    final List<MetricsSink> sinks = new ArrayList<>();
    final List<MetricKey> metricKeys = new ArrayList<>();
    final Set<ShapeId> protocols = new LinkedHashSet<>();
    final List<SlotReport> reports = new ArrayList<>();
    /** The sinks in the order they are handed a record, each as its id and where it came from. */
    final List<String> sinkLines = new ArrayList<>();

    /**
     * @param instances the active plugins, assembled, in tie-key order
     */
    Slots(Declarations declarations, List<Instance> instances, Policy policy) {
        this.policy = policy;
        Map<Slot, List<PluginOffer>> offered = new LinkedHashMap<>();
        for (var instance : instances) {
            for (var offer : instance.offers) {
                offered.computeIfAbsent(offer.slot, slot -> new ArrayList<>()).add(offer);
            }
        }
        Map<Slot, List<Select>> selected = new LinkedHashMap<>();
        var selects = new ArrayList<>(declarations.selects);
        selects.sort(Comparator.comparingInt(Select::call));
        for (var select : selects) {
            selected.computeIfAbsent(select.slot(), slot -> new ArrayList<>()).add(select);
        }

        String factoryWhy = owner(Slot.METRICS_FACTORY,
                "metrics-factory",
                "metrics factory",
                "metrics factories",
                "",
                "A server",
                declarations.metricsFactories,
                offered,
                selected,
                value -> metricsFactory = (MetricsWriterFactory) value);
        owner(Slot.AUTHORIZER,
                "authorizer",
                "authorizer",
                "authorizers",
                "",
                "A server",
                declarations.authorizers,
                offered,
                selected,
                value -> authorizer = (Authorizer) value);

        // Schemes in a fixed order: the application's as it gave them, then the plugins' by scheme id.
        Map<ShapeId, List<Offer<Authenticator>>> byScheme = new LinkedHashMap<>();
        var given = new ArrayList<>(declarations.authenticators);
        given.sort(Comparator.comparingInt(Offer::position));
        for (var offer : given) {
            byScheme.computeIfAbsent(offer.value().schemeId(), scheme -> new ArrayList<>()).add(offer);
        }
        var schemes = new ArrayList<ShapeId>();
        for (var slot : offered.keySet()) {
            if (slot.scheme() != null && !byScheme.containsKey(slot.scheme())) {
                schemes.add(slot.scheme());
            }
        }
        for (var slot : selected.keySet()) {
            if (slot.scheme() != null && !byScheme.containsKey(slot.scheme()) && !schemes.contains(slot.scheme())) {
                schemes.add(slot.scheme());
            }
        }
        for (var statement : policy.of(ServerPolicy.Kind.SLOT)) {
            var scheme = statement.slot().scheme();
            if (scheme != null && !byScheme.containsKey(scheme) && !schemes.contains(scheme)) {
                schemes.add(scheme);
            }
        }
        schemes.sort(Comparator.comparing(ShapeId::toString));
        for (var scheme : schemes) {
            byScheme.put(scheme, List.of());
        }
        for (var scheme : byScheme.entrySet()) {
            owner(Slot.authenticator(scheme.getKey()),
                    "authenticator",
                    "authenticator",
                    "authenticators",
                    " for scheme " + scheme.getKey(),
                    "A scheme",
                    scheme.getValue(),
                    offered,
                    selected,
                    value -> authenticators.add((Authenticator) value));
        }
        for (var slot : selected.keySet()) {
            if (slot.scheme() == null && !slot.equals(Slot.AUTHORIZER) && !slot.equals(Slot.METRICS_FACTORY)) {
                throw new IllegalStateException(slot.toString());
            }
        }

        var allSinks = new ArrayList<Sink>();
        for (var sink : declarations.metricsSinks) {
            allSinks.add(new Sink(new TieKey(0, sink.position(), "app", "", 0),
                    "app/metrics-sink-" + sink.position(),
                    "ServerBuilder.addMetricsSink (declaration " + sink.position() + ")",
                    sink.value()));
        }
        for (var instance : instances) {
            allSinks.addAll(instance.sinks);
        }
        allSinks.sort(Comparator.comparing(Sink::key));
        if (metricsFactory != null && !allSinks.isEmpty()) {
            var message = new StringBuilder("Cannot build server: a metrics sink cannot be combined with a metrics "
                    + "factory");
            for (var sink : allSinks) {
                message.append("\n  sink:     ").append(sink.id()).append("   ").append(sink.origin());
            }
            message.append("\n  factory:  ")
                    .append(factoryWhy)
                    .append("\n  With a factory the server makes no MetricsRecord for a sink to receive. Write "
                            + "the access log from an\n  interceptor, or use a writer that feeds both.");
            throw new ServerAssemblyException(message.toString());
        }
        for (var sink : allSinks) {
            sinks.add(sink.sink());
            sinkLines.add(sink.id() + "   " + sink.origin());
        }
        Set<MetricKey> keys = new LinkedHashSet<>(declarations.metricKeys);
        protocols.addAll(declarations.additionalProtocols);
        for (var instance : instances) {
            keys.addAll(instance.metricKeys);
            protocols.addAll(instance.protocols);
        }
        metricKeys.addAll(keys);
    }

    /**
     * Chooses the owner of one slot and hands its value to {@code set}.
     *
     * @return the owner as a line for a message, or null if the slot has no owner
     */
    private <T> String owner(
            Slot slot,
            String kind,
            String noun,
            String plural,
            String qualifier,
            String holder,
            List<Offer<T>> given,
            Map<Slot, List<PluginOffer>> offered,
            Map<Slot, List<Select>> selected,
            Consumer<Object> set
    ) {
        var sorted = new ArrayList<>(given);
        sorted.sort(Comparator.comparingInt(Offer::position));
        Offer<T> own = Assembler.single(kind, noun, plural, qualifier, holder, sorted);
        var offers = offered.getOrDefault(slot, List.of());
        var selects = selected.getOrDefault(slot, List.of());
        String what = noun + qualifier;

        PluginOffer chosen = null;
        Select by = null;
        for (var select : selects) {
            PluginOffer named = null;
            for (var offer : offers) {
                if (offer.id.equals(select.contributionId())) {
                    named = offer;
                }
            }
            if (named == null) {
                var message = new StringBuilder("Cannot build server: a selection names no offer for the " + what
                        + "\n  " + select.describe() + "\n  Offers for the " + what + ":");
                if (offers.isEmpty()) {
                    message.append(" there are none.");
                }
                for (var offer : offers) {
                    message.append("\n    ").append(offer.describe());
                }
                throw new ServerAssemblyException(message.toString());
            }
            if (chosen != null && chosen != named) {
                throw new ServerAssemblyException("Cannot build server: 2 different offers were selected for the "
                        + what + "\n  " + by.describe() + "\n  " + select.describe() + "\n  " + holder + " has one "
                        + noun + ". Remove one of the calls.");
            }
            chosen = named;
            by = select;
        }
        var pin = policy.slotPin(slot);
        if (pin != null) {
            PluginOffer pinned = null;
            for (var offer : offers) {
                if (offer.id.equals(pin.subject())) {
                    pinned = offer;
                }
            }
            if (pinned == null) {
                var message = new StringBuilder("Cannot build server: the policy's owner of the " + what
                        + " is not an offer for it\n  " + policy.name(pin) + "\n  Offers for the " + what + ":");
                if (offers.isEmpty()) {
                    message.append(" there are none.");
                }
                for (var offer : offers) {
                    message.append("\n    ").append(offer.describe());
                }
                throw new ServerAssemblyException(message.toString());
            }
            if (own != null || (chosen != null && chosen != pinned)) {
                throw new ServerAssemblyException("Cannot build server: the policy chooses the " + what
                        + ", and the application chose another\n  " + policy.name(pin) + "\n  "
                        + (own != null ? own.describe(kind) : by.describe())
                        + "\n  Remove the application's choice.");
            }
            chosen = pinned;
            by = null;
        }
        if (own != null && chosen != null) {
            throw new ServerAssemblyException("Cannot build server: the " + what
                    + " was given and another was selected\n  " + own.describe(kind) + "\n  " + by.describe() + "\n  "
                    + holder + " has one " + noun + ". Remove one of the calls.");
        }

        String ownerId;
        String ownerLine;
        String why;
        Object value;
        if (own != null) {
            ownerId = "app/" + kind + "-" + own.position();
            ownerLine = own.describe(kind);
            why = "the application's own";
            value = own.value();
        } else if (chosen != null) {
            ownerId = chosen.id;
            ownerLine = chosen.describe();
            why = by != null ? "selected with " + by.describe() : "pinned by " + policy.name(pin);
            value = chosen.value;
        } else if (offers.isEmpty()) {
            return null;
        } else if (offers.size() == 1) {
            chosen = offers.get(0);
            ownerId = chosen.id;
            ownerLine = chosen.describe();
            why = "the only offer";
            value = chosen.value;
        } else {
            int mustOwn = 0;
            for (var offer : offers) {
                mustOwn += offer.optional ? 0 : 1;
            }
            var message = new StringBuilder("Cannot build server: ");
            message.append(mustOwn > 1
                    ? mustOwn + " plugins each need to be the " + what
                    : offers.size() + " offers for the " + what + " and nothing chooses between them");
            for (var offer : offers) {
                message.append("\n  ").append(offer.describe());
            }
            message.append("\n  ").append(holder).append(" has one ").append(noun);
            if (mustOwn > 1) {
                message.append(" and ")
                        .append(mustOwn == offers.size() ? "neither offer is" : mustOwn + " offers are not")
                        .append(" optional, so no choice makes this valid. Remove one plugin.");
            } else {
                message.append(". Choose with ServerBuilder.select(")
                        .append(slot)
                        .append(", \"<id>\"); an optional offer that is not chosen is dropped.");
            }
            throw new ServerAssemblyException(message.toString());
        }

        var dropped = new ArrayList<String>();
        for (var offer : offers) {
            if (offer == chosen) {
                continue;
            }
            if (!offer.optional) {
                throw new ServerAssemblyException("Cannot build server: " + offer.id + " needs to be the " + what
                        + ", and another owner was chosen\n  owner:  " + ownerLine + "   (" + why + ")\n  loses:  "
                        + offer.describe() + "\n  " + holder + " has one " + noun + ", and a plugin that must own "
                        + "it cannot be left without it. Remove the plugin, or let it be the owner.");
            }
            dropped.add(offer.id);
        }
        set.accept(value);
        reports.add(new SlotReport(slot.toString(), ownerId, why, dropped));
        return ownerLine + "   (" + why + ")";
    }
}
