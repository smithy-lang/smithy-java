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
import software.amazon.smithy.java.server.PolicySelection.Policy;
import software.amazon.smithy.java.server.auth.Authenticator;
import software.amazon.smithy.java.server.auth.Authorizer;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.AssemblyReport;
import software.amazon.smithy.java.server.plugins.AssemblyReport.RuleOutcome;
import software.amazon.smithy.java.server.plugins.Band;
import software.amazon.smithy.java.server.plugins.Contributions;
import software.amazon.smithy.java.server.plugins.Feature;
import software.amazon.smithy.java.server.plugins.HostedOperations;
import software.amazon.smithy.java.server.plugins.InterceptorBinding;
import software.amazon.smithy.java.server.plugins.InterceptorOrder;
import software.amazon.smithy.java.server.plugins.LifecycleBinding;
import software.amazon.smithy.java.server.plugins.OperationScope;
import software.amazon.smithy.java.server.plugins.Participation;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.PluginEnvironment;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.Rule;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerLifecycle;
import software.amazon.smithy.java.server.plugins.ServerLifecycles;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
import software.amazon.smithy.java.server.plugins.ServerPolicy.Kind;
import software.amazon.smithy.java.server.plugins.ServerPolicy.Statement;
import software.amazon.smithy.java.server.plugins.ServerSetting;
import software.amazon.smithy.java.server.plugins.Slot;
import software.amazon.smithy.java.server.plugins.SlotOffer;
import software.amazon.smithy.java.server.plugins.Target;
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
            List<Service> hosted,
            ServerLifecycles lifecycles) {}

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

    /** An instance of an active plugin, or one registration made by hand. */
    static final class Instance {

        /** Something that activated the instance. */
        record Activation(int group, int position, String text) {}

        TieKey key;
        final String pluginId;
        /** Empty for the plugin's server-wide instance. */
        final String name;
        private final List<Activation> activations = new ArrayList<>();
        /** The activation that places it: the application's earliest declaration, if it has one. */
        String origin;
        final String implementation;
        /** The plugin and its descriptor; null for a registration made by hand. */
        final ServerPlugin plugin;
        final PluginDescriptor descriptor;
        /** The operations the instance is for; everything for a server-wide instance. */
        OperationScope scope = OperationScope.ALL;
        /** The features declared for it, by id, and the settings the application gave for some of them. */
        final Map<String, Feature<?>> declared = new TreeMap<>();
        final Map<String, Object> featureSettings = new HashMap<>();
        final List<Contribution> contributions = new ArrayList<>();
        final List<Slots.PluginOffer> offers = new ArrayList<>();
        final List<Slots.Sink> sinks = new ArrayList<>();
        final List<MetricKey> metricKeys = new ArrayList<>();
        final List<ShapeId> protocols = new ArrayList<>();
        /** The start and stop hooks it contributed. */
        final List<Lifecycles.Declared> lifecycles = new ArrayList<>();

        Instance(
                String pluginId,
                String name,
                ServerPlugin plugin,
                PluginDescriptor descriptor,
                String implementation
        ) {
            this.pluginId = pluginId;
            this.name = name;
            this.implementation = implementation;
            this.plugin = plugin;
            this.descriptor = descriptor;
        }

        void activate(int group, int position, String text) {
            var activation = new Activation(group, position, text);
            if (!activations.contains(activation)) {
                activations.add(activation);
            }
        }

        /** Gives the instance its tie key, once everything that activates it is known. */
        void place() {
            activations.sort(Comparator.comparingInt(Activation::group)
                    .thenComparingInt(Activation::position)
                    .thenComparing(Activation::text));
            var first = activations.get(0);
            this.key = new TieKey(first.group(), first.position(), pluginId, name, 0);
            this.origin = first.text();
        }

        /** Everything that activated it, the placing one first. */
        List<String> originTexts() {
            var texts = new ArrayList<String>();
            for (var activation : activations) {
                texts.add(activation.text());
            }
            return texts;
        }

        /** The instance as it is written: {@code example.audit}, or {@code example.audit[admin]}. */
        String label() {
            return name.isEmpty() ? pluginId : pluginId + "[" + name + "]";
        }

        boolean named() {
            return !name.isEmpty();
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
        /** Where the policy put it at a point: its prefix, its suffix, or another band. Empty without a policy. */
        final Map<Point, Integer> partitions = new EnumMap<>(Point.class);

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

        /**
         * Its partition at a point. A point has five: the policy's prefix, the three bands, the policy's suffix.
         * Everything in one runs before everything in the next.
         */
        int partition(Point point) {
            var pinned = partitions.get(point);
            return pinned != null ? pinned : binding.bandAt(point).ordinal() + 1;
        }

        String describe() {
            return id + "   " + instance.origin + ", " + typeName(interceptor);
        }
    }

    static final int PREFIX = 0;
    static final int SUFFIX = 4;

    /** A partition of a point as the report writes it. */
    static String partitionName(int partition) {
        return partition == PREFIX ? "prefix" : partition == SUFFIX ? "suffix" : Band.values()[partition - 1].name();
    }

    /** A partition of a point in a sentence. */
    private static String partitionPhrase(int partition) {
        return partition == PREFIX ? "the policy's prefix"
                : partition == SUFFIX ? "the policy's suffix" : "band " + Band.values()[partition - 1];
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

        /** The statement of the policy that made the rule, or null for a rule of a plugin or a placement. */
        Statement policy;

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

    /** As {@link #resolve(Declarations, List, PluginEnvironment)}, with what is found on the classpath. */
    static Assembly resolve(Declarations declarations, PluginEnvironment environment) {
        var engines = new ArrayList<ServerProvider>();
        if (declarations.engineProvider == null) {
            for (var engine : ServiceLoader.load(ServerProvider.class, ServerProvider.class.getClassLoader())) {
                engines.add(engine);
            }
        }
        return resolve(declarations, engines, environment);
    }

    /** With these engines, and no plugin but those the declarations hold. */
    static Assembly resolve(Declarations declarations, List<ServerProvider> engines) {
        return resolve(declarations, engines, PluginEnvironment.isolated());
    }

    /**
     * Resolves everything that was declared. The lists of the declarations, the engines and the environment's
     * plugins may be in any order: positions are in the elements, and the rest is ordered by id.
     *
     * @throws ServerAssemblyException if the declarations cannot be assembled
     */
    static Assembly resolve(Declarations declarations, List<ServerProvider> engines, PluginEnvironment environment) {
        var services = List.copyOf(declarations.services);
        var hosted = HostedOperations.of(services);
        var names = new Report.Names(hosted);
        // The set of active plugins is closed first; every setting is decided next, from descriptors alone;
        // only then does any plugin assemble, so none sees a value that another later changes.
        var policy = PolicySelection.select(declarations,
                environment,
                services,
                System.getProperty(PolicySelection.PROPERTY));
        var active = new Instances(declarations, environment, policy);
        var instances = active.all;
        var settings = new Settings(declarations, instances, policy);
        var engine = settings.engine(declarations, engines);
        assemble(active, settings, services);
        var slots = new Slots(declarations, instances, policy);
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

        active.requiredTakeEffect();
        Map<String, RuleState> rules = declaredRules(contributions);
        Map<Point, List<Edge>> pinned = placements(policy, rules, byId, active);
        applyWaivers(rules, declarations.waivers, policy);
        Map<Point, List<Edge>> edges = edges(rules, contributions, byId, active);
        checkCoverage(contributions, active, hosted, names);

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
            var atPoint = new ArrayList<>(edges.getOrDefault(point, List.of()));
            atPoint.addAll(pinned.getOrDefault(point, List.of()));
            var order = sort(point, nodes, atPoint, rules, out, names);
            ordered.put(point, order);
            held.put(point, out);
            var inOrder = new ArrayList<InterceptorOrder.Entry>(order.size());
            for (var contribution : order) {
                inOrder.add(contribution.entry);
            }
            entries.put(point, inOrder);
        }
        var lifecycles = new Lifecycles(instances);
        return new Assembly(InterceptorOrder.of(hosted, entries),
                new Report(active,
                        contributions,
                        ordered,
                        held,
                        rules,
                        names,
                        settings,
                        engine,
                        slots,
                        policy,
                        lifecycles.order),
                settings,
                engine,
                slots,
                services,
                ServerLifecycles.of(lifecycles.entries));
    }

    // ---- instances and contributions

    /** Calls the plugin of each active instance once, in tie-key order, and closes what it declared. */
    private static void assemble(Instances active, Settings settings, List<Service> services) {
        Set<String> plugins = new HashSet<>();
        for (var instance : active.all) {
            plugins.add(instance.pluginId);
        }
        for (var instance : active.all) {
            if (instance.plugin == null) {
                continue;
            }
            var context = new PluginContext() {
                @Override
                public String instanceName() {
                    return instance.name;
                }

                @Override
                public OperationScope scope() {
                    return instance.scope;
                }

                @Override
                public boolean declares(Feature<?> feature) {
                    return feature.equals(instance.declared.get(feature.id()));
                }

                @Override
                public <S> S settings(Feature<S> feature) {
                    if (!instance.descriptor.providedFeatures().contains(feature)) {
                        throw new IllegalArgumentException("Plugin " + instance.pluginId
                                + " does not provide feature " + feature.id());
                    }
                    return feature.settingsType().cast(active.settingsOf(instance, feature));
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
                    return plugins.contains(pluginId);
                }

                @Override
                public boolean isActive(Feature<?> feature) {
                    return active.activeFeatures.containsKey(feature.id());
                }
            };
            var collected = new Collected(instance);
            instance.plugin.assemble(context, collected);
            collected.close();
        }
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
            return instance.label() + "/" + localId;
        }

        /** Some things act on the whole server, and only a plugin's server-wide instance contributes them. */
        private void serverWideOnly(String what, String why) {
            if (instance.named()) {
                throw new ServerAssemblyException("Cannot build server: " + instance.label() + " contributes " + what
                        + ", which only a plugin's instance for the whole server can\n  " + instance.label() + "   "
                        + String.join("; ", instance.originTexts()) + "\n  " + why + " Enable the feature without "
                        + "a name and a scope.");
            }
        }

        private void open() {
            if (closed) {
                throw new IllegalStateException("Plugin " + instance.pluginId + " contributes while it assembles, "
                        + "and not afterwards");
            }
        }

        private SlotOffer offer(Slot slot, String localId, Object value, String what) {
            serverWideOnly(what.startsWith("a") ? "an " + what : "a " + what,
                    "A server has one " + what + ", for every operation.");
            var offer = new Slots.PluginOffer(slot, declare(localId, value, what), instance, value);
            instance.offers.add(offer);
            return offer;
        }

        @Override
        public SlotOffer authenticator(String localId, Authenticator authenticator) {
            serverWideOnly("an authenticator", "An authenticator serves its scheme wherever the model uses it.");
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
            serverWideOnly("a metrics sink", "A sink is handed the record of every request.");
            String id = declare(localId, sink, "metrics sink");
            var base = instance.key;
            instance.sinks.add(new Slots.Sink(
                    new TieKey(base.group(), base.position(), base.plugin(), base.instance(), instance.sinks.size()),
                    id,
                    "plugin " + instance.pluginId + " (" + String.join("; ", instance.originTexts()) + ")",
                    sink));
        }

        @Override
        public LifecycleBinding lifecycle(String localId, ServerLifecycle lifecycle) {
            String id = declare(localId, lifecycle, "lifecycle");
            var declared = new Lifecycles.Declared(id, instance, instance.lifecycles.size(), lifecycle);
            instance.lifecycles.add(declared);
            return declared;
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
            for (var lifecycle : instance.lifecycles) {
                lifecycle.close();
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
        // Scoped by its instance being named, or by a scope of its own, whatever either selects.
        if (!binding.scoped() && !contribution.instance.named()) {
            return Participation.everywhere();
        }
        var scope = contribution.instance.scope.and(binding.scope);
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
            if (scope.test(routed.service(), routed.operation().getApiOperation())) {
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

    /**
     * What the policy places: the prefix and the suffix of points, bands it overrides, and its own rules. Every
     * contribution a placement names must take part at the point, so that a misspelled name cannot pass; the one
     * exception, which is reported, is a contribution of a plugin that the policy binds only if available and
     * that is not available.
     *
     * @return for each point, the edges that keep its prefix and its suffix in the policy's stated order
     */
    private static Map<Point, List<Edge>> placements(
            Policy policy,
            Map<String, RuleState> rules,
            Map<String, Contribution> byId,
            Instances active
    ) {
        Map<Point, List<Edge>> chains = new EnumMap<>(Point.class);
        for (var statement : policy.statements) {
            switch (statement.kind()) {
                case PIN_FIRST, PIN_LAST -> {
                    int partition = statement.kind() == Kind.PIN_FIRST ? PREFIX : SUFFIX;
                    Contribution previous = null;
                    for (var name : statement.contributions()) {
                        var contribution = placed(policy, statement, name, statement.point(), byId, active);
                        if (contribution == null) {
                            continue;
                        }
                        var other = contribution.partitions.put(statement.point(), partition);
                        if (other != null && other != partition) {
                            throw new ServerAssemblyException("Cannot build server: the policy pins " + name
                                    + " both first and last at " + statement.point() + "\n  "
                                    + policy.name(policy.pin(Kind.PIN_FIRST, statement.point())) + "\n  "
                                    + policy.name(policy.pin(Kind.PIN_LAST, statement.point()))
                                    + "\n  The policy has to be corrected.");
                        }
                        if (previous != null && previous != contribution) {
                            chains.computeIfAbsent(statement.point(), p -> new ArrayList<>())
                                    .add(new Edge(previous,
                                            contribution,
                                            contribution,
                                            "policy:" + policy.id + ":" + statement.text()));
                        }
                        previous = contribution;
                    }
                }
                case BAND -> {
                    var contribution = placed(policy, statement, statement.subject(), statement.point(), byId, active);
                    if (contribution != null) {
                        contribution.partitions.putIfAbsent(statement.point(), statement.band().ordinal() + 1);
                    }
                }
                case RULE -> {
                    var contribution = placed(policy, statement, statement.subject(), statement.point(), byId, active);
                    if (contribution != null) {
                        String id = "policy:" + policy.id + ":" + contribution.id + ":" + statement.point() + ":"
                                + statement.rule().relation() + ":" + statement.rule().target().id();
                        var state = new RuleState(new Declared(id, contribution, statement.point(), statement.rule()));
                        state.policy = statement;
                        rules.putIfAbsent(id, state);
                    }
                }
                default -> {
                }
            }
        }
        return chains;
    }

    /** The contribution a placement of the policy names at a point, or null if the placement is skipped for it. */
    private static Contribution placed(
            Policy policy,
            Statement statement,
            String name,
            Point point,
            Map<String, Contribution> byId,
            Instances active
    ) {
        var contribution = byId.get(name);
        if (contribution != null && contribution.nodes.contains(point)) {
            return contribution;
        }
        int slash = name.indexOf('/');
        String plugin = slash < 0 ? name : name.substring(0, slash);
        if (plugin.indexOf('[') >= 0) {
            plugin = plugin.substring(0, plugin.indexOf('['));
        }
        if (contribution == null && policy.bindsIfAvailable(plugin) && !active.catalog.containsKey(plugin)) {
            policy.note(statement, "skipped for " + name + ": plugin " + plugin + " is not available");
            return null;
        }
        throw new ServerAssemblyException("Cannot build server: a placement of the policy names nothing at " + point
                + "\n  " + policy.name(statement) + "\n  " + name + ": "
                + (contribution == null ? "there is no such contribution"
                        : !contribution.effective() ? "it takes part in no request"
                                : "it does not take part at " + point + "; it takes part in " + contribution.nodes)
                + "\n  A placement names a contribution that takes part at its point, so that a misspelled name "
                + "cannot pass. The policy has to be corrected.");
    }

    /** Waivers are matched against the declared rules before anything is checked for those rules. */
    private static void applyWaivers(Map<String, RuleState> rules, List<Waiver> waivers, Policy policy) {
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
            if (rule.policy != null) {
                throw new ServerAssemblyException("Cannot build server: a rule of the policy cannot be waived\n  "
                        + waiver.describe() + "\n  " + policy.name(rule.policy)
                        + "\n  A waiver removes a rule that a plugin or a placement declared. Remove the waiver.");
            }
            var forbidden = policy.forbidsWaiver(rule.declared.source().instance.pluginId);
            if (forbidden != null) {
                throw new ServerAssemblyException("Cannot build server: the policy forbids waiving this rule\n  "
                        + waiver.describe() + "\n  " + policy.name(forbidden) + "\n  Remove the waiver.");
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
            Instances active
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
                if (candidate != source && candidate.effective() && names(target, candidate, active)) {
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
            String absent = absent(declared, targets, byId, active);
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

    /**
     * Whether a target names a contribution: the one with its id; or any of the plugin with its id; or any of
     * the plugin that provides its feature, if the feature is declared for some instance.
     */
    static boolean names(Target target, Contribution candidate, Instances active) {
        if (target.isContribution()) {
            return candidate.id.equals(target.id());
        }
        if (target.feature() != null) {
            return candidate.instance.pluginId.equals(active.activeFeatures.get(target.feature()));
        }
        return candidate.instance.pluginId.equals(target.id());
    }

    /** Why a rule's target has nothing at the rule's point, or at any point of a rule for every point. */
    private static String absent(
            Declared declared,
            List<Contribution> targets,
            Map<String, Contribution> byId,
            Instances active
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
        String plugin = target.id();
        if (target.feature() != null) {
            plugin = active.activeFeatures.get(target.feature());
            if (plugin == null) {
                return "Feature " + target.feature() + " is not declared";
            }
        }
        boolean added = false;
        for (var instance : active.all) {
            added |= instance.pluginId.equals(plugin);
        }
        if (!added) {
            return plugin.equals("app") ? "No interceptor was registered by hand"
                    : "Plugin " + plugin
                            + " is not active";
        }
        if (targets.isEmpty()) {
            return "Plugin " + plugin + " has no other contribution that takes part in a request";
        }
        return "No contribution of plugin " + plugin + " takes part " + where;
    }

    // ---- coverage

    /**
     * Every requiresWherever: in each domain in which the binding takes part at the point, some contribution of
     * the target takes part at the point too.
     */
    private static void checkCoverage(
            List<Contribution> contributions,
            Instances active,
            HostedOperations hosted,
            Report.Names names
    ) {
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
                            && names(needed.target(), candidate, active)) {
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
            int from = edge.from().partition(point);
            int to = edge.to().partition(point);
            int bands = Integer.compare(from, to);
            if (bands > 0) {
                throw new ServerAssemblyException("Cannot build server: ordering rule against a band at " + point
                        + "\n  rule " + edge.ruleId() + "\n    needs " + edge.from().id + " before " + edge.to().id
                        + "\n  but " + edge.from().id + " is in " + partitionPhrase(from) + " and " + edge.to().id
                        + " is in " + partitionPhrase(to) + ", and "
                        + (to == PREFIX ? "the prefix" : partitionName(to))
                        + " runs first.\n  Change one of the bands, or remove or waive the rule.");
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
        for (int band = PREFIX; band <= SUFFIX; band++) {
            var ready = new PriorityQueue<Contribution>(Comparator.comparing(node -> node.key));
            int size = 0;
            for (var node : nodes) {
                if (node.partition(point) == band) {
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
            int band,
            List<Contribution> nodes,
            Map<Contribution, List<Edge>> out,
            Set<Contribution> placed,
            Report.Names names
    ) {
        var left = new ArrayList<Contribution>();
        for (var node : nodes) {
            if (node.partition(point) == band && !placed.contains(node)) {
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
            var message =
                    new StringBuilder("Cannot build server: ordering cycle at " + point + " (" + partitionPhrase(band)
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
