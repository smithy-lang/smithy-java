/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import software.amazon.smithy.java.metrics.MetricKey;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.metrics.MetricsWriterFactory;
import software.amazon.smithy.java.server.auth.Authenticator;
import software.amazon.smithy.java.server.auth.Authorizer;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.AssemblyReport;
import software.amazon.smithy.java.server.plugins.AssemblyReport.RuleOutcome;
import software.amazon.smithy.java.server.plugins.Band;
import software.amazon.smithy.java.server.plugins.Contributions;
import software.amazon.smithy.java.server.plugins.HostedOperations;
import software.amazon.smithy.java.server.plugins.InterceptorBinding;
import software.amazon.smithy.java.server.plugins.InterceptorOrder;
import software.amazon.smithy.java.server.plugins.OperationScope;
import software.amazon.smithy.java.server.plugins.Participation;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.Rule;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
import software.amazon.smithy.java.server.plugins.ServerSetting;
import software.amazon.smithy.java.server.plugins.Slot;
import software.amazon.smithy.java.server.plugins.SlotOffer;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Turns what was registered into what a configuration carries: the {@link InterceptorOrder}, and the one value of
 * each thing a server has one of. Runs when a server is built, never for a request.
 *
 * <p>The order is one global order per point. Inside a point the bands are hard partitions; inside a band the
 * declared rules are obeyed; what they leave open is decided by the tie key, which is total and made of declared
 * positions and ids only. Nothing here depends on the order its inputs arrive in: every collection that is walked
 * is sorted by the tie key or by rule id first, so the same declarations give the same order, the same report and,
 * when they cannot be assembled, the same message.
 */
final class Assembler {

    static final Pattern LOCAL_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    private Assembler() {}

    /**
     * An interceptor registered by hand.
     *
     * @param position where its registration is among the builder's declarations, from 1
     * @param name the name it was given, or null
     * @param origin the call that registered it, for messages
     */
    record Hand(int position, String name, String origin, ServerInterceptor interceptor, BindingImpl binding) {
        String id() {
            return "app/" + (name != null ? name : "interceptor-" + position);
        }
    }

    /**
     * A plugin given to the builder.
     *
     * @param position where the call is among the builder's declarations, from 1
     */
    record PluginDecl(int position, ServerPlugin plugin) {}

    /**
     * A rule the application removed.
     *
     * @param call which call of waiveRule it was, from 1
     */
    record Waiver(int call, String ruleId, String reason) {
        String describe() {
            return "ServerBuilder.waiveRule(\"" + ruleId + "\", \"" + reason + "\") (call " + call + ")";
        }
    }

    /**
     * A value given for something a server has one of.
     *
     * @param value what was given; null only where the builder accepts null to mean none
     */
    record Offer<T>(int position, String method, T value) {
        String describe(String kind) {
            return value == null
                    ? "ServerBuilder." + method + "(null) (declaration " + position + ")"
                    : "app/" + kind + "-" + position + "   ServerBuilder." + method + " (declaration " + position
                            + "), " + typeName(value);
        }
    }

    /**
     * The name of an object's class for a message. A lambda's class has a name the virtual machine makes up, with
     * a number and an address that differ from one run to the next: of that, only the part that names where the
     * lambda was written is kept, so that the same declarations give the same message on any machine.
     */
    static String typeName(Object object) {
        var type = object.getClass();
        String name = type.getName();
        if (type.isHidden()) {
            int made = name.indexOf("$$Lambda");
            return made < 0 ? name.substring(0, name.lastIndexOf('/') < 0 ? name.length() : name.lastIndexOf('/'))
                    : name.substring(0, made + "$$Lambda".length());
        }
        return name;
    }

    /** What resolving gives: the order a configuration carries, and the account of how it came about. */
    record Assembly(
            InterceptorOrder order,
            AssemblyReport report,
            Settings settings,
            Settings.Engine engine,
            Slots slots,
            List<Service> hosted) {}

    /**
     * Decides between two contributions that the bands and the rules leave unordered. Total: no two contributions
     * have equal keys.
     *
     * @param group 0 for what the application declared. Later: 1 for what only a policy added, 2 for what exists
     *        only because something requires it
     * @param position the position among the builder's declarations of the declaration that brought the instance
     * @param plugin the plugin's id; {@code app} for a registration made by hand
     * @param instance the instance's name; empty for the server-wide instance
     * @param index the position of the contribution among those its instance declared, from 0
     */
    record TieKey(int group, int position, String plugin, String instance, int index) implements Comparable<TieKey> {
        @Override
        public int compareTo(TieKey other) {
            int c = Integer.compare(group, other.group);
            if (c == 0) {
                c = Integer.compare(position, other.position);
            }
            if (c == 0) {
                c = plugin.compareTo(other.plugin);
            }
            if (c == 0) {
                c = instance.compareTo(other.instance);
            }
            if (c == 0) {
                c = Integer.compare(index, other.index);
            }
            return c;
        }
    }

    /** An active plugin, or one registration made by hand. */
    static final class Instance {
        final TieKey key;
        final String pluginId;
        /** Everything that activated it; the first is where it is placed. */
        final List<String> origins = new ArrayList<>();
        final String origin;
        final String implementation;
        /** The plugin and its descriptor; null for a registration made by hand. */
        final ServerPlugin plugin;
        final PluginDescriptor descriptor;
        final List<Contribution> contributions = new ArrayList<>();
        final List<Slots.PluginOffer> offers = new ArrayList<>();
        final List<Slots.Sink> sinks = new ArrayList<>();
        final List<MetricKey> metricKeys = new ArrayList<>();
        final List<ShapeId> protocols = new ArrayList<>();

        Instance(TieKey key, String pluginId, String origin, String implementation) {
            this(key, pluginId, origin, implementation, null, null);
        }

        Instance(
                TieKey key,
                String pluginId,
                String origin,
                String implementation,
                ServerPlugin plugin,
                PluginDescriptor descriptor
        ) {
            this.key = key;
            this.pluginId = pluginId;
            this.origin = origin;
            this.origins.add(origin);
            this.implementation = implementation;
            this.plugin = plugin;
            this.descriptor = descriptor;
        }
    }

    /** One interceptor an instance contributed, with everything the resolution finds out about it. */
    static final class Contribution {
        final String id;
        final Instance instance;
        final TieKey key;
        final ServerInterceptor interceptor;
        final BindingImpl binding;
        /** The points whose hook the interceptor overrides, and the call wrapper if it wraps. */
        Set<Point> points;
        Participation participation;
        /** What the order holds for it: one object, listed at each point it is a node of. */
        InterceptorOrder.Entry entry;
        /** The points where it takes part in some request: where it is a node of the order. */
        final Set<Point> nodes = EnumSet.noneOf(Point.class);

        Contribution(String id, Instance instance, ServerInterceptor interceptor, BindingImpl binding) {
            this.id = id;
            this.instance = instance;
            var base = instance.key;
            this.key = new TieKey(base.group, base.position, base.plugin, base.instance, instance.contributions.size());
            this.interceptor = interceptor;
            this.binding = binding;
        }

        boolean effective() {
            return !nodes.isEmpty();
        }

        String describe() {
            return id + "   " + instance.origin + ", " + typeName(interceptor);
        }
    }

    /**
     * A rule as declared, with its id.
     *
     * @param point the point it was declared for, or null for a form that holds at every point
     */
    record Declared(String id, Contribution source, Point point, Rule rule) {}

    /** What became of a declared rule. */
    static final class RuleState {
        final Declared declared;
        RuleOutcome outcome = RuleOutcome.DROPPED;
        String detail;
        /** For each point it applies at, the targets there, and those of them the bands already order. */
        final Map<Point, List<String>> targets = new EnumMap<>(Point.class);
        final Map<Point, List<String>> implied = new EnumMap<>(Point.class);

        RuleState(Declared declared) {
            this.declared = declared;
        }
    }

    /**
     * "from runs before to", because of a rule.
     *
     * @param target the end that is not the rule's own contribution
     */
    record Edge(Contribution from, Contribution to, Contribution target, String ruleId) {}

    private static final Comparator<Edge> EDGE_ORDER = Comparator.comparing((Edge e) -> e.from().key)
            .thenComparing(e -> e.to().key)
            .thenComparing(Edge::ruleId);

    /** The order of interceptors given to a configuration as a plain list: the order of the list. */
    static InterceptorOrder inListOrder(List<Service> services, List<ServerConfig.ScopedInterceptor> interceptors) {
        var hands = new ArrayList<Hand>();
        for (var scoped : interceptors) {
            var binding = new BindingImpl();
            binding.scope(scoped.scope().toOperationScope());
            int position = hands.size() + 1;
            hands.add(new Hand(position,
                    null,
                    "ServerConfig (interceptor " + position + " of its list)",
                    scoped.interceptor(),
                    binding.close()));
        }
        var declarations = new Declarations();
        declarations.services.addAll(services);
        declarations.hands.addAll(hands);
        return resolve(declarations, List.of()).order();
    }

    /** As {@link #resolve(Declarations, List)}, with the engines found on the classpath. */
    static Assembly resolve(Declarations declarations) {
        var engines = new ArrayList<ServerProvider>();
        if (declarations.engineProvider == null) {
            for (var engine : ServiceLoader.load(ServerProvider.class, ServerProvider.class.getClassLoader())) {
                engines.add(engine);
            }
        }
        return resolve(declarations, engines);
    }

    /**
     * Resolves everything that was declared. The lists of the declarations and of the engines may be in any
     * order: positions are in the elements.
     *
     * @throws ServerAssemblyException if the declarations cannot be assembled
     */
    static Assembly resolve(Declarations declarations, List<ServerProvider> engines) {
        var services = List.copyOf(declarations.services);
        var hosted = HostedOperations.of(services);
        var names = new Report.Names(hosted);
        // The set of active plugins is closed first; every setting is decided next, from descriptors alone;
        // only then does any plugin assemble, so none sees a value that another later changes.
        var instances = instances(declarations);
        var settings = new Settings(declarations, instances);
        var engine = settings.engine(declarations, engines);
        assemble(instances, settings, services);
        var slots = new Slots(declarations, instances);
        var contributions = new ArrayList<Contribution>();
        for (var instance : instances) {
            contributions.addAll(instance.contributions);
        }
        Map<String, Contribution> byId = uniqueIds(contributions);

        for (var contribution : contributions) {
            contribution.points = Point.of(contribution.interceptor);
            checkNamedPoints(contribution);
            contribution.participation = participation(hosted, contribution);
            contribution.entry = new InterceptorOrder.Entry(contribution.id,
                    contribution.interceptor,
                    contribution.participation);
            for (var point : contribution.points) {
                if (contribution.participation.reaches(point)) {
                    contribution.nodes.add(point);
                }
            }
        }

        Map<String, RuleState> rules = declaredRules(contributions);
        applyWaivers(rules, declarations.waivers);
        Map<Point, List<Edge>> edges = edges(rules, contributions, byId, instances);
        checkCoverage(contributions, hosted, names);

        Map<Point, List<Contribution>> ordered = new EnumMap<>(Point.class);
        Map<Point, Map<Contribution, List<Edge>>> held = new EnumMap<>(Point.class);
        Map<Point, List<InterceptorOrder.Entry>> entries = new EnumMap<>(Point.class);
        for (var point : Point.values()) {
            var nodes = new ArrayList<Contribution>();
            for (var contribution : contributions) {
                if (contribution.nodes.contains(point)) {
                    nodes.add(contribution);
                }
            }
            if (nodes.isEmpty()) {
                continue;
            }
            Map<Contribution, List<Edge>> out = new IdentityHashMap<>();
            var order = sort(point, nodes, edges.getOrDefault(point, List.of()), rules, out, names);
            ordered.put(point, order);
            held.put(point, out);
            var atPoint = new ArrayList<InterceptorOrder.Entry>(order.size());
            for (var contribution : order) {
                atPoint.add(contribution.entry);
            }
            entries.put(point, atPoint);
        }
        return new Assembly(InterceptorOrder.of(hosted, entries),
                new Report(instances, contributions, ordered, held, rules, names, settings, engine, slots),
                settings,
                engine,
                slots,
                services);
    }

    // ---- instances and contributions

    /**
     * The registrations made by hand and the active plugins, in tie-key order, not yet assembled. A plugin is
     * active because it was added, or because an active plugin requires it; the set only grows while it is
     * closed, so closing it ends and gives the same set whatever order it is worked in.
     */
    private static List<Instance> instances(Declarations declarations) {
        var instances = new ArrayList<Instance>();
        for (var hand : declarations.hands) {
            var instance = new Instance(new TieKey(0, hand.position(), "app", "", 0),
                    "app",
                    hand.origin(),
                    typeName(hand.interceptor()));
            instance.contributions.add(new Contribution(hand.id(), instance, hand.interceptor(), hand.binding()));
            instances.add(instance);
        }
        var declared = new ArrayList<>(declarations.plugins);
        declared.sort(Comparator.comparingInt(PluginDecl::position));
        // The catalog: one plugin object for each id.
        Map<String, PluginDecl> catalog = new HashMap<>();
        Map<String, Instance> active = new TreeMap<>();
        for (var plugin : declared) {
            var descriptor = plugin.plugin().descriptor();
            if (descriptor == null) {
                throw new ServerAssemblyException("Cannot build server: a plugin has no descriptor\n  "
                        + origin(plugin) + ", " + typeName(plugin.plugin())
                        + "\n  ServerPlugin.descriptor() returned null.");
            }
            var instance = new Instance(new TieKey(0, plugin.position(), descriptor.id(), "", 0),
                    descriptor.id(),
                    origin(plugin),
                    typeName(plugin.plugin()),
                    plugin.plugin(),
                    descriptor);
            var first = active.putIfAbsent(descriptor.id(), instance);
            if (first != null) {
                throw new ServerAssemblyException("Cannot build server: 2 plugins were added with the id "
                        + descriptor.id() + "\n  " + first.origin + ", " + first.implementation + "\n  "
                        + instance.origin + ", " + instance.implementation
                        + "\n  A plugin is added once, and an id names one plugin. Remove one of the calls.");
            }
            catalog.put(descriptor.id(), plugin);
        }
        // Close over what the active plugins require. Worked in id order, which the result does not depend on.
        var work = new ArrayDeque<>(active.values());
        while (!work.isEmpty()) {
            var requirer = work.poll();
            for (var required : requirer.descriptor.requiredPlugins()) {
                var existing = active.get(required);
                if (existing != null) {
                    existing.origins.add("required by " + requirer.pluginId);
                    continue;
                }
                var available = catalog.get(required);
                if (available == null) {
                    throw new ServerAssemblyException("Cannot build server: plugin " + requirer.pluginId
                            + " requires plugin " + required + ", which is not available\n  " + requirer.pluginId
                            + "   " + String.join("; ", requirer.origins) + ", " + requirer.implementation
                            + "\n  Add the plugin it requires with ServerBuilder.addPlugin(...).");
                }
                var instance = new Instance(new TieKey(2, 0, required, "", 0),
                        required,
                        "required by " + requirer.pluginId,
                        typeName(available.plugin()),
                        available.plugin(),
                        available.plugin().descriptor());
                active.put(required, instance);
                work.add(instance);
            }
        }
        for (var instance : active.values()) {
            // Origins were added in the order the closure was worked in; the report needs one order.
            var later = new ArrayList<>(instance.origins.subList(1, instance.origins.size()));
            later.sort(null);
            instance.origins.subList(1, instance.origins.size()).clear();
            instance.origins.addAll(later);
            for (var conflicting : instance.descriptor.conflicts()) {
                var other = active.get(conflicting);
                if (other != null) {
                    throw new ServerAssemblyException("Cannot build server: plugin " + instance.pluginId
                            + " cannot be combined with plugin " + other.pluginId + "\n  " + instance.pluginId
                            + "   " + String.join("; ", instance.origins) + "\n  " + other.pluginId + "   "
                            + String.join("; ", other.origins) + "\n  " + instance.pluginId
                            + " declares the conflict. Remove one of the two.");
                }
            }
        }
        instances.addAll(active.values());
        instances.sort(Comparator.comparing(instance -> instance.key));
        return instances;
    }

    /** Calls each active plugin once, in tie-key order, and closes what it declared. */
    private static void assemble(List<Instance> instances, Settings settings, List<Service> services) {
        Set<String> active = new HashSet<>();
        for (var instance : instances) {
            active.add(instance.pluginId);
        }
        for (var instance : instances) {
            if (instance.plugin == null) {
                continue;
            }
            var context = new PluginContext() {
                @Override
                public String instanceName() {
                    return instance.key.instance();
                }

                @Override
                public OperationScope scope() {
                    return OperationScope.ALL;
                }

                @Override
                public <T> T setting(ServerSetting<T> setting) {
                    return settings.get(setting);
                }

                @Override
                public List<Service> services() {
                    return services;
                }

                @Override
                public boolean isActive(String pluginId) {
                    return active.contains(pluginId);
                }
            };
            var collected = new Collected(instance);
            instance.plugin.assemble(context, collected);
            collected.close();
        }
    }

    private static String origin(PluginDecl plugin) {
        return "ServerBuilder.addPlugin (declaration " + plugin.position() + ")";
    }

    /** What a plugin declares while it assembles. */
    private static final class Collected implements Contributions {
        private final Instance instance;
        private final Set<String> localIds = new HashSet<>();
        private boolean closed;

        Collected(Instance instance) {
            this.instance = instance;
        }

        @Override
        public InterceptorBinding interceptor(String localId, ServerInterceptor interceptor) {
            String id = declare(localId, interceptor, "interceptor");
            var binding = new BindingImpl();
            instance.contributions.add(new Contribution(id, instance, interceptor, binding));
            return binding;
        }

        /** Checks a contribution's local id and value, and gives its full id. */
        private String declare(String localId, Object value, String what) {
            open();
            if (localId == null || !LOCAL_ID.matcher(localId).matches()) {
                throw new ServerAssemblyException("Cannot build server: plugin " + instance.pluginId
                        + " gave a contribution the local id '" + localId + "'\n  " + instance.origin + ", "
                        + instance.implementation + "\n  A local id is made of letters, digits, '.', '_' and '-' "
                        + "and starts with a letter or a digit.");
            }
            if (value == null) {
                throw new ServerAssemblyException("Cannot build server: plugin " + instance.pluginId
                        + " contributed no " + what + " as " + instance.pluginId + "/" + localId + "\n  "
                        + instance.origin + ", " + instance.implementation);
            }
            if (!localIds.add(localId)) {
                throw new ServerAssemblyException("Cannot build server: plugin " + instance.pluginId
                        + " declared 2 contributions with the local id " + localId + "\n  " + instance.origin + ", "
                        + instance.implementation
                        + "\n  A local id names one contribution of a plugin.");
            }
            return instance.pluginId + "/" + localId;
        }

        private void open() {
            if (closed) {
                throw new IllegalStateException("Plugin " + instance.pluginId + " contributes while it assembles, "
                        + "and not afterwards");
            }
        }

        private SlotOffer offer(Slot slot, String localId, Object value, String what) {
            var offer = new Slots.PluginOffer(slot, declare(localId, value, what), instance, value);
            instance.offers.add(offer);
            return offer;
        }

        @Override
        public SlotOffer authenticator(String localId, Authenticator authenticator) {
            String id = declare(localId, authenticator, "authenticator");
            var offer =
                    new Slots.PluginOffer(Slot.authenticator(authenticator.schemeId()), id, instance, authenticator);
            instance.offers.add(offer);
            return offer;
        }

        @Override
        public SlotOffer authorizer(String localId, Authorizer authorizer) {
            return offer(Slot.AUTHORIZER, localId, authorizer, "authorizer");
        }

        @Override
        public SlotOffer metricsFactory(String localId, MetricsWriterFactory factory) {
            return offer(Slot.METRICS_FACTORY, localId, factory, "metrics factory");
        }

        @Override
        public void metricsSink(String localId, MetricsSink sink) {
            String id = declare(localId, sink, "metrics sink");
            var base = instance.key;
            instance.sinks.add(new Slots.Sink(
                    new TieKey(base.group(), base.position(), base.plugin(), base.instance(), instance.sinks.size()),
                    id,
                    "plugin " + instance.pluginId + " (" + String.join("; ", instance.origins) + ")",
                    sink));
        }

        @Override
        public void metricKeys(MetricKey... keys) {
            open();
            for (var key : keys) {
                instance.metricKeys.add(Objects.requireNonNull(key, "key"));
            }
        }

        @Override
        public void additionalProtocols(ShapeId... protocols) {
            open();
            for (var protocol : protocols) {
                instance.protocols.add(Objects.requireNonNull(protocol, "protocol"));
            }
        }

        void close() {
            closed = true;
            for (var contribution : instance.contributions) {
                contribution.binding.close();
            }
            for (var offer : instance.offers) {
                offer.close();
            }
        }
    }

    private static Map<String, Contribution> uniqueIds(List<Contribution> contributions) {
        Map<String, Contribution> byId = new HashMap<>();
        for (var contribution : contributions) {
            var first = byId.putIfAbsent(contribution.id, contribution);
            if (first != null) {
                throw new ServerAssemblyException("Cannot build server: 2 contributions have the id "
                        + contribution.id + "\n  " + first.instance.origin + ", "
                        + typeName(first.interceptor) + "\n  " + contribution.instance.origin + ", "
                        + typeName(contribution.interceptor)
                        + "\n  A contribution id names exactly one contribution. Give one of them another name.");
            }
        }
        return byId;
    }

    private static void checkNamedPoints(Contribution contribution) {
        var points = contribution.points;
        for (var named : contribution.binding.bandAt.entrySet()) {
            if (!points.contains(named.getKey())) {
                throw notAPoint(contribution, named.getKey(), "at(" + named.getKey() + ", " + named.getValue() + ")");
            }
        }
        for (var rule : contribution.binding.rules) {
            if (rule.point() != null && !points.contains(rule.point())) {
                throw notAPoint(contribution,
                        rule.point(),
                        "at(" + rule.point() + ", " + rule.rule().relation() + ":" + rule.rule().target() + ")");
            }
        }
    }

    private static ServerAssemblyException notAPoint(Contribution contribution, Point point, String said) {
        return new ServerAssemblyException("Cannot build server: " + contribution.id
                + " names a point it does not take part in\n  " + contribution.describe() + "\n  " + said
                + ": the interceptor "
                + (point == Point.INTERCEPT_CALL
                        ? "does not wrap calls (interceptCalls() is false)"
                        : "does not override " + point.hookName())
                + "\n  It takes part in: " + (contribution.points.isEmpty() ? "no point" : contribution.points)
                + ".");
    }

    /** The scope rule: which requests a binding takes part in. Each scope is asked once per hosted operation. */
    private static Participation participation(HostedOperations hosted, Contribution contribution) {
        var binding = contribution.binding;
        if (!binding.scoped()) {
            return Participation.everywhere();
        }
        if (!binding.alsoBeforeRouting) {
            for (var point : contribution.points) {
                if (point.beforeRouting()) {
                    throw new ServerAssemblyException("Cannot build server: " + contribution.id
                            + " is scoped and overrides " + point.hookName() + "\n  " + contribution.describe()
                            + "\n  readBeforeExecution and modifyBeforeRouting run for every request, before its "
                            + "operation is known, so a scope\n  cannot choose the requests they run for. Say "
                            + "alsoBeforeRouting() in the interceptor's placement to run them for\n  every request, "
                            + "or register the interceptor without a scope.");
                }
            }
        }
        var selected = new BitSet(hosted.size());
        for (int index = 0; index < hosted.size(); index++) {
            var routed = hosted.get(index);
            if (binding.scope.test(routed.service(), routed.operation().getApiOperation())) {
                selected.set(index);
            }
        }
        return Participation.of(binding.alsoBeforeRouting, binding.alsoUnrouted, hosted, selected);
    }

    // ---- rules

    /** Every declared rule by its id. The same rule declared twice by one binding is one rule. */
    private static Map<String, RuleState> declaredRules(List<Contribution> contributions) {
        Map<String, RuleState> rules = new TreeMap<>();
        for (var contribution : contributions) {
            for (var placed : contribution.binding.rules) {
                String id = "plugin:" + contribution.id + ":" + (placed.point() == null ? "*" : placed.point()) + ":"
                        + placed.rule().relation() + ":" + placed.rule().target().id();
                rules.putIfAbsent(id, new RuleState(new Declared(id, contribution, placed.point(), placed.rule())));
            }
        }
        return rules;
    }

    /** Waivers are matched against the declared rules before anything is checked for those rules. */
    private static void applyWaivers(Map<String, RuleState> rules, List<Waiver> waivers) {
        var sorted = new ArrayList<>(waivers);
        sorted.sort(Comparator.comparing(Waiver::ruleId).thenComparingInt(Waiver::call));
        Waiver previous = null;
        for (var waiver : sorted) {
            if (previous != null && previous.ruleId().equals(waiver.ruleId())) {
                throw new ServerAssemblyException("Cannot build server: a rule is waived twice\n  "
                        + previous.describe() + "\n  " + waiver.describe() + "\n  Remove one of the calls.");
            }
            previous = waiver;
            var rule = rules.get(waiver.ruleId());
            if (rule == null) {
                var message = new StringBuilder("Cannot build server: a waiver matches no declared rule\n  ")
                        .append(waiver.describe())
                        .append("\n  A waiver names one declared rule by its whole id, and a rule that changed has "
                                + "another id. Remove the waiver,\n  or name one of the declared rules:");
                if (rules.isEmpty()) {
                    message.append(" there are none.");
                }
                for (var id : rules.keySet()) {
                    message.append("\n    ").append(id);
                }
                throw new ServerAssemblyException(message.toString());
            }
            rule.outcome = RuleOutcome.WAIVED;
            rule.detail = waiver.reason();
        }
    }

    /** Turns the rules that are left into edges, point by point, and records what became of each. */
    private static Map<Point, List<Edge>> edges(
            Map<String, RuleState> rules,
            List<Contribution> contributions,
            Map<String, Contribution> byId,
            List<Instance> instances
    ) {
        Map<Point, List<Edge>> edges = new EnumMap<>(Point.class);
        for (var state : rules.values()) {
            if (state.outcome == RuleOutcome.WAIVED) {
                continue;
            }
            var declared = state.declared;
            var source = declared.source();
            if (!source.effective()) {
                state.detail = source.id + " takes part in no request";
                continue;
            }
            var targets = new ArrayList<Contribution>();
            var target = declared.rule().target();
            for (var candidate : contributions) {
                if (candidate != source && candidate.effective()
                        && (target.isContribution() ? candidate.id.equals(target.id())
                                : candidate.instance.pluginId.equals(target.id()))) {
                    targets.add(candidate);
                }
            }
            if (declared.point() != null && !source.nodes.contains(declared.point())) {
                // Its interceptor overrides the hook, but its scope leaves it no request to run in there.
                state.detail = source.id + " takes part in no request at " + declared.point();
                continue;
            }
            var points = declared.point() != null ? List.of(declared.point()) : List.copyOf(source.nodes);
            for (var point : points) {
                var atPoint = new ArrayList<Contribution>();
                for (var candidate : targets) {
                    if (candidate.nodes.contains(point)) {
                        atPoint.add(candidate);
                    }
                }
                if (atPoint.isEmpty()) {
                    continue;
                }
                var names = new ArrayList<String>();
                for (var candidate : atPoint) {
                    names.add(candidate.id);
                    edges.computeIfAbsent(point, p -> new ArrayList<>())
                            .add(declared.rule().isBefore()
                                    ? new Edge(source, candidate, candidate, declared.id())
                                    : new Edge(candidate, source, candidate, declared.id()));
                }
                state.targets.put(point, names);
                state.implied.put(point, new ArrayList<>());
            }
            if (!state.targets.isEmpty()) {
                state.outcome = RuleOutcome.APPLIED;
                continue;
            }
            String absent = absent(declared, targets, byId, instances);
            if (declared.rule().isTolerant()) {
                state.detail = absent;
                continue;
            }
            String relation = declared.rule().isBefore() ? "before" : "after";
            throw new ServerAssemblyException("Cannot build server: ordering rule with nothing to order against"
                    + (declared.point() == null ? "" : " at " + declared.point()) + "\n  rule " + declared.id()
                    + "\n    declared by " + source.describe() + "\n  " + absent + ".\n  Add what the rule names, "
                    + "or declare the rule with " + relation + "IfPresent if the order only matters when it is "
                    + "there,\n  or waive the rule by its id with ServerBuilder.waiveRule(id, reason).");
        }
        return edges;
    }

    /** Why a rule's target has nothing at the rule's point, or at any point of a rule for every point. */
    private static String absent(
            Declared declared,
            List<Contribution> targets,
            Map<String, Contribution> byId,
            List<Instance> instances
    ) {
        var target = declared.rule().target();
        String where = declared.point() != null
                ? "at " + declared.point()
                : "at any point where " + declared.source().id + " takes part";
        if (target.isContribution()) {
            var named = byId.get(target.id());
            if (named == null) {
                return "There is no contribution " + target.id();
            }
            if (named == declared.source()) {
                return target.id() + " is the contribution that declared the rule, and a rule orders it against "
                        + "others";
            }
            if (!named.effective()) {
                return target.id() + " takes part in no request";
            }
            return target.id() + " does not take part " + where;
        }
        boolean added = false;
        for (var instance : instances) {
            added |= instance.pluginId.equals(target.id());
        }
        if (!added) {
            return target.id().equals("app")
                    ? "No interceptor was registered by hand"
                    : "Plugin " + target.id() + " was not added";
        }
        if (targets.isEmpty()) {
            return "Plugin " + target.id() + " has no other contribution that takes part in a request";
        }
        return "No contribution of plugin " + target.id() + " takes part " + where;
    }

    // ---- coverage

    /**
     * Every requiresWherever: in each domain in which the binding takes part at the point, some contribution of
     * the target takes part at the point too.
     */
    private static void checkCoverage(List<Contribution> contributions, HostedOperations hosted, Report.Names names) {
        for (var source : contributions) {
            for (var needed : source.binding.coverage) {
                var point = needed.point();
                if (!source.points.contains(point)) {
                    throw notAPoint(source, point, "requiresWherever(" + needed.target() + ", " + point + ")");
                }
                if (!source.nodes.contains(point)) {
                    continue;
                }
                var targets = new ArrayList<Contribution>();
                for (var candidate : contributions) {
                    if (candidate != source && candidate.nodes.contains(point)
                            && (needed.target().isContribution() ? candidate.id.equals(needed.target().id())
                                    : candidate.instance.pluginId.equals(needed.target().id()))) {
                        targets.add(candidate);
                    }
                }
                var uncovered = new ArrayList<String>();
                if (point.beforeRouting() && source.participation.beforeRouting()) {
                    boolean covered = false;
                    for (var target : targets) {
                        covered |= target.participation.beforeRouting();
                    }
                    if (!covered) {
                        uncovered.add("every request, before routing");
                    }
                }
                if (point.routed()) {
                    for (int index = 0; index < hosted.size(); index++) {
                        var routed = hosted.get(index);
                        if (!source.participation.routed(routed.service(), routed.operation())) {
                            continue;
                        }
                        boolean covered = false;
                        for (var target : targets) {
                            covered |= target.participation.routed(routed.service(), routed.operation());
                        }
                        if (!covered) {
                            uncovered.add(names.operation(routed));
                        }
                    }
                }
                if (point.unrouted() && source.participation.unrouted()) {
                    boolean covered = false;
                    for (var target : targets) {
                        covered |= target.participation.unrouted();
                    }
                    if (!covered) {
                        uncovered.add("requests that are never routed");
                    }
                }
                if (uncovered.isEmpty()) {
                    continue;
                }
                int shown = Math.min(uncovered.size(), 10);
                String list = String.join(", ", uncovered.subList(0, shown))
                        + (uncovered.size() > shown ? ", and " + (uncovered.size() - shown) + " more" : "");
                throw new ServerAssemblyException("Cannot build server: " + source.id + " needs " + needed.target()
                        + " at " + point + " wherever it runs itself\n  requiresWherever(" + needed.target() + ", "
                        + point + ") declared by " + source.describe() + "\n  not covered: " + list + "\n  "
                        + (targets.isEmpty()
                                ? "Nothing of " + needed.target() + " takes part at " + point + "."
                                : "What it names runs for fewer requests than " + source.id + " does. Widen its "
                                        + "scope, or narrow the scope of " + source.id + "."));
            }
        }
    }

    // ---- the order at one point

    /**
     * Sorts the nodes of a point: bands first, then inside each band the nodes all of whose predecessors are
     * placed, smallest tie key first.
     *
     * @param nodes the contributions that take part at the point, in any order
     * @param declaredEdges the edges of the rules that apply at the point, in any order
     * @param out receives, for each node, the edges inside its band that leave it
     */
    static List<Contribution> sort(
            Point point,
            List<Contribution> nodes,
            List<Edge> declaredEdges,
            Map<String, RuleState> rules,
            Map<Contribution, List<Edge>> out,
            Report.Names names
    ) {
        var edges = new ArrayList<>(declaredEdges);
        edges.sort(EDGE_ORDER);
        Map<Contribution, int[]> waiting = new IdentityHashMap<>();
        for (var node : nodes) {
            out.put(node, new ArrayList<>());
            waiting.put(node, new int[1]);
        }
        for (var edge : edges) {
            var from = edge.from().binding.bandAt(point);
            var to = edge.to().binding.bandAt(point);
            int bands = from.compareTo(to);
            if (bands > 0) {
                throw new ServerAssemblyException("Cannot build server: ordering rule against a band at " + point
                        + "\n  rule " + edge.ruleId() + "\n    needs " + edge.from().id + " before " + edge.to().id
                        + "\n  but " + edge.from().id + " is in band " + from + " and " + edge.to().id
                        + " is in band " + to + ", and " + to + " runs first.\n  Change one of the bands, or remove "
                        + "or waive the rule.");
            }
            if (bands < 0) {
                rules.get(edge.ruleId()).implied.get(point).add(edge.target().id);
                continue;
            }
            out.get(edge.from()).add(edge);
            waiting.get(edge.to())[0]++;
        }
        var result = new ArrayList<Contribution>(nodes.size());
        Set<Contribution> placed = Collections.newSetFromMap(new IdentityHashMap<>());
        for (var band : Band.values()) {
            var ready = new PriorityQueue<Contribution>(Comparator.comparing(node -> node.key));
            int size = 0;
            for (var node : nodes) {
                if (node.binding.bandAt(point) == band) {
                    size++;
                    if (waiting.get(node)[0] == 0) {
                        ready.add(node);
                    }
                }
            }
            int count = 0;
            while (!ready.isEmpty()) {
                var node = ready.poll();
                result.add(node);
                placed.add(node);
                count++;
                for (var edge : out.get(node)) {
                    if (--waiting.get(edge.to())[0] == 0) {
                        ready.add(edge.to());
                    }
                }
            }
            if (count != size) {
                throw new ServerAssemblyException(cycle(point, band, nodes, out, placed, names));
            }
        }
        return result;
    }

    /**
     * A witness for a cycle among the nodes of a band that could not be placed. Not every one of them is on a
     * cycle (one may only be downstream of a cycle), so: take them in tie-key order, and for the first that can
     * reach itself, the shortest path back to it, breadth first, visiting each node's edges in the order of (tie
     * key of the target, rule id). Every choice is by key or id, so the same declarations give the same message.
     */
    private static String cycle(
            Point point,
            Band band,
            List<Contribution> nodes,
            Map<Contribution, List<Edge>> out,
            Set<Contribution> placed,
            Report.Names names
    ) {
        var left = new ArrayList<Contribution>();
        for (var node : nodes) {
            if (node.binding.bandAt(point) == band && !placed.contains(node)) {
                left.add(node);
            }
        }
        left.sort(Comparator.comparing(node -> node.key));
        Set<Contribution> unplaced = Collections.newSetFromMap(new IdentityHashMap<>());
        unplaced.addAll(left);
        for (var start : left) {
            Map<Contribution, Edge> via = new IdentityHashMap<>();
            var queue = new ArrayDeque<Contribution>();
            queue.add(start);
            Edge closing = null;
            while (!queue.isEmpty() && closing == null) {
                var at = queue.poll();
                // Already in the order of (tie key of the target, rule id): all leave the same node.
                for (var edge : out.get(at)) {
                    if (!unplaced.contains(edge.to())) {
                        continue;
                    }
                    if (edge.to() == start) {
                        closing = edge;
                        break;
                    }
                    if (via.putIfAbsent(edge.to(), edge) == null) {
                        queue.add(edge.to());
                    }
                }
            }
            if (closing == null) {
                continue;
            }
            var path = new ArrayDeque<Edge>();
            path.addFirst(closing);
            for (var at = closing.from(); at != start; at = via.get(at).from()) {
                path.addFirst(via.get(at));
            }
            var message = new StringBuilder("Cannot build server: ordering cycle at " + point + " (band " + band
                    + ")\n");
            var members = new ArrayList<Contribution>();
            for (var edge : path) {
                members.add(edge.from());
                message.append("  ")
                        .append(edge.from().id)
                        .append(" before ")
                        .append(edge.to().id)
                        .append('\n')
                        .append("      rule ")
                        .append(edge.ruleId())
                        .append('\n');
            }
            message.append("  These rules cannot all hold in one order. The order the plugins were declared in is "
                    + "only a\n  tie-break and cannot settle it. Remove one of the plugins, or waive one rule by its "
                    + "id\n  with ServerBuilder.waiveRule(id, reason).");
            if (!meet(point, members, names.hosted())) {
                message.append("\n  No operation runs all of these (scopes:");
                for (var member : members) {
                    message.append(' ')
                            .append(member.id)
                            .append(": ")
                            .append(names.requests(member.participation))
                            .append(';');
                }
                message.setLength(message.length() - 1);
                message.append("); the server still needs one order per point.");
            }
            return message.toString();
        }
        throw new IllegalStateException("Nodes were left unplaced at " + point + " without a cycle");
    }

    /** Whether some request that reaches the point runs every one of the contributions. */
    private static boolean meet(Point point, List<Contribution> members, HostedOperations hosted) {
        boolean beforeRouting = point.beforeRouting();
        boolean unrouted = point.unrouted();
        for (var member : members) {
            beforeRouting &= member.participation.beforeRouting();
            unrouted &= member.participation.unrouted();
        }
        if (beforeRouting || unrouted) {
            return true;
        }
        if (!point.routed()) {
            return false;
        }
        for (int index = 0; index < hosted.size(); index++) {
            var routed = hosted.get(index);
            boolean all = true;
            for (var member : members) {
                all &= member.participation.routed(routed.service(), routed.operation());
            }
            if (all) {
                return true;
            }
        }
        return false;
    }

    // ---- things a server has one of

    /**
     * The one value among the offers for something a server has one of, or null if none was given. The same value
     * given twice is one; a second, different value is an error, and so is clearing a value that was given.
     *
     * @param kind what it is in a contribution id, such as {@code authorizer}
     * @param noun what it is in a sentence, and its plural
     * @param qualifier what narrows it, such as {@code " for scheme smithy.api#httpBearerAuth"}, or empty
     * @param owner what has one of it, such as {@code A server} or {@code A scheme}
     */
    static <T> Offer<T> single(
            String kind,
            String noun,
            String plural,
            String qualifier,
            String owner,
            List<Offer<T>> offers
    ) {
        Offer<T> chosen = null;
        for (var offer : offers) {
            if (offer.value() == null) {
                if (chosen != null) {
                    throw new ServerAssemblyException("Cannot build server: the " + noun + qualifier
                            + " was given and then cleared\n  " + chosen.describe(kind) + "\n  " + offer.describe(kind)
                            + "\n  A second call does not replace the first, and null does not take a value back. "
                            + "Remove one of the calls.");
                }
            } else if (chosen == null) {
                chosen = offer;
            } else if (chosen.value() != offer.value() && !chosen.value().equals(offer.value())) {
                throw new ServerAssemblyException("Cannot build server: 2 different " + plural + qualifier
                        + " were given\n  " + chosen.describe(kind) + "\n  " + offer.describe(kind) + "\n  " + owner
                        + " has one " + noun
                        + ", and a second call does not replace the first. Remove one of the calls.");
            }
        }
        return chosen;
    }

    /** For the report's lists: the contributions in tie-key order by id. */
    static Map<String, Contribution> inKeyOrder(List<Contribution> contributions) {
        Map<String, Contribution> byId = new LinkedHashMap<>();
        for (var contribution : contributions) {
            byId.put(contribution.id, contribution);
        }
        return byId;
    }
}
