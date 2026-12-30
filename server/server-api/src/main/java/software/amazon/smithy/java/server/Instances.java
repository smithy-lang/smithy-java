/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import software.amazon.smithy.java.server.Assembler.Contribution;
import software.amazon.smithy.java.server.Assembler.Instance;
import software.amazon.smithy.java.server.Assembler.PluginDecl;
import software.amazon.smithy.java.server.Declarations.Disable;
import software.amazon.smithy.java.server.Declarations.Enable;
import software.amazon.smithy.java.server.PolicySelection.Policy;
import software.amazon.smithy.java.server.plugins.AssemblyReport.FeatureReport;
import software.amazon.smithy.java.server.plugins.AssemblyReport.ModelFeatureOutcome;
import software.amazon.smithy.java.server.plugins.AssemblyReport.ModelFeatureReport;
import software.amazon.smithy.java.server.plugins.Feature;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.PluginEnvironment;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
import software.amazon.smithy.java.server.plugins.ServerPolicy.Kind;
import software.amazon.smithy.java.server.plugins.ServerPolicy.Statement;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Which plugins are available, which plugin provides each feature, and which instances of which plugins are
 * active, with the features declared for each.
 *
 * <p>The catalog has one plugin object for each id. The provider of a feature is a function of the application's
 * choices and the catalog alone, never of which plugins happen to be active. Instances and declared features are
 * only ever added while the set is closed over what active plugins require, so closing it ends and gives the same
 * set whatever order it is worked in. Nothing is active by being present: a plugin is active because the
 * application added it or declared a feature it provides, or because an active plugin requires it.
 */
final class Instances {

    /** A plugin of the catalog. */
    static final class Available {
        final String id;
        final ServerPlugin plugin;
        final PluginDescriptor descriptor;
        final String implementation;
        /** Where it came from: a builder call, or the classpath with its jar. */
        final String where;

        Available(ServerPlugin plugin, PluginDescriptor descriptor, String where) {
            this(plugin, descriptor, where, null);
        }

        /**
         * @param inPlaceOf what an object the application supplied took the place of, or null
         */
        Available(ServerPlugin plugin, PluginDescriptor descriptor, String where, String inPlaceOf) {
            this.id = descriptor.id();
            this.plugin = plugin;
            this.descriptor = descriptor;
            this.implementation = Assembler.typeName(plugin) + (inPlaceOf == null ? "" : ", " + inPlaceOf);
            this.where = where;
        }
    }

    /** The plugin that provides a feature, and why it is the one. */
    record Provider(Available plugin, String why) {}

    private final Declarations declarations;
    private final Policy policy;
    /** The instances the policy requires, each with the statement that requires it. */
    private final Map<Statement, Instance> required = new IdentityHashMap<>();
    /** Whether the plugins were supplied, and not discovered. */
    final boolean explicit;
    final Map<String, Available> catalog = new TreeMap<>();
    /** For each feature id, the plugins of the catalog that provide it, by id. */
    private final Map<String, List<Available>> providing = new TreeMap<>();
    private final Map<String, Feature<?>> features = new HashMap<>();
    private final Map<String, Provider> providers = new TreeMap<>();
    /** The active plugin instances by plugin id and instance name. */
    private final Map<String, Instance> active = new TreeMap<>();
    private final ArrayDeque<Instance> work = new ArrayDeque<>();
    /** Every instance, the registrations made by hand included, in tie-key order. */
    final List<Instance> all = new ArrayList<>();
    final List<FeatureReport> reports = new ArrayList<>();
    /** For each feature that is declared for some instance, the id of its provider. */
    final Map<String, String> activeFeatures = new TreeMap<>();

    Instances(Declarations declarations, PluginEnvironment environment, Policy policy) {
        this.declarations = declarations;
        this.policy = policy;
        this.explicit = environment.isExplicit();
        catalog(environment);
        for (var hand : declarations.hands) {
            var instance = new Instance("app", "", null, null, Assembler.typeName(hand.interceptor()));
            instance.activate(0, hand.position(), hand.origin());
            instance.place();
            instance.contributions.add(new Contribution(hand.id(), instance, hand.interceptor(), hand.binding()));
            all.add(instance);
        }
        start();
        policy();
        model();
        close();
        supersededByARequirement();
        for (var instance : active.values()) {
            instance.place();
        }
        conflicts();
        forbidden();
        locks();
        all.addAll(active.values());
        all.sort(Comparator.comparing(instance -> instance.key));
        report();
        modelReport();
    }

    // ---- the catalog

    private void catalog(PluginEnvironment environment) {
        var found = new ArrayList<ServerPlugin>(environment.plugins());
        Map<ServerPlugin, PluginDescriptor> descriptors = new IdentityHashMap<>();
        for (var plugin : found) {
            descriptors.put(plugin,
                    descriptor(plugin, explicit ? "given to the environment" : "found on the classpath"));
        }
        // The order plugins are found in is not used for anything.
        found.sort(Comparator.comparing((ServerPlugin plugin) -> descriptors.get(plugin).id())
                .thenComparing(Assembler::typeName));
        for (var plugin : found) {
            var descriptor = descriptors.get(plugin);
            var entry = new Available(plugin,
                    descriptor,
                    (explicit ? "given to the environment" : "found on the classpath") + " (" + jar(plugin) + ")");
            var first = catalog.putIfAbsent(descriptor.id(), entry);
            if (first != null && plugin.getClass() != first.plugin.getClass()) {
                throw new ServerAssemblyException("Cannot build server: 2 plugins have the id " + descriptor.id()
                        + "\n  " + first.implementation + "   " + first.where + "\n  " + entry.implementation + "   "
                        + entry.where + "\n  An id names one plugin. Remove one of the two.");
            }
        }
        var added = new ArrayList<>(declarations.plugins);
        added.sort(Comparator.comparingInt(PluginDecl::position));
        Map<String, Available> byHand = new HashMap<>();
        for (var plugin : added) {
            var descriptor = descriptor(plugin.plugin(), origin(plugin));
            var entry = new Available(plugin.plugin(), descriptor, origin(plugin));
            var first = byHand.putIfAbsent(descriptor.id(), entry);
            if (first != null) {
                throw new ServerAssemblyException("Cannot build server: 2 plugins were added with the id "
                        + descriptor.id() + "\n  " + first.where + ", " + first.implementation + "\n  "
                        + entry.where + ", " + entry.implementation
                        + "\n  A plugin is added once, and an id names one plugin. Remove one of the calls.");
            }
            var discovered = catalog.get(descriptor.id());
            if (discovered != null && discovered.plugin.getClass() != plugin.plugin().getClass()) {
                throw new ServerAssemblyException("Cannot build server: plugin " + descriptor.id()
                        + " was added, and another plugin with that id is available\n  added:      " + entry.where
                        + ", " + entry.implementation + "\n  available:  " + discovered.implementation + "   "
                        + discovered.where + "\n  An object given to addPlugin takes the place of the available "
                        + "plugin of its own class, and of no other.");
            }
            // The application supplied the object, with its dependencies: it is the catalog's plugin.
            catalog.put(descriptor.id(),
                    discovered == null ? entry
                            : new Available(plugin.plugin(),
                                    descriptor,
                                    origin(plugin),
                                    "in place of the one " + discovered.where));
        }
        for (var entry : catalog.values()) {
            for (var feature : entry.descriptor.providedFeatures()) {
                var known = features.putIfAbsent(feature.id(), feature);
                if (known != null && !known.equals(feature)) {
                    var first = providing.get(feature.id()).get(0);
                    throw new ServerAssemblyException("Cannot build server: 2 plugins provide feature " + feature.id()
                            + " with different settings types\n  " + first.id + "   "
                            + known.settingsType().getName() + "\n  " + entry.id + "   "
                            + feature.settingsType().getName()
                            + "\n  A feature's id stands for one contract. One of the plugins is built against "
                            + "another version of it.");
                }
                providing.computeIfAbsent(feature.id(), id -> new ArrayList<>()).add(entry);
            }
        }
    }

    private static PluginDescriptor descriptor(ServerPlugin plugin, String where) {
        var descriptor = plugin.descriptor();
        if (descriptor == null) {
            throw new ServerAssemblyException("Cannot build server: a plugin has no descriptor\n  " + where + ", "
                    + Assembler.typeName(plugin) + "\n  ServerPlugin.descriptor() returned null.");
        }
        return descriptor;
    }

    private static String origin(PluginDecl plugin) {
        return "ServerBuilder.addPlugin (declaration " + plugin.position() + ")";
    }

    /** The file a plugin's class came from, for a message. */
    static String jar(Object object) {
        try {
            var source = object.getClass().getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null) {
                return "unknown location";
            }
            String path = source.getLocation().getPath();
            while (path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
            return path.substring(path.lastIndexOf('/') + 1);
        } catch (SecurityException e) {
            return "unknown location";
        }
    }

    // ---- the provider of a feature

    /**
     * The one plugin that provides a feature: the application's choice, else the only plugin of the catalog that
     * provides it.
     *
     * @param declaredAt what declared the feature, for a message
     */
    Provider provider(Feature<?> feature, String declaredAt) {
        // Every declaration's feature is checked against the contract, also when the provider is already known.
        var candidates = providing.getOrDefault(feature.id(), List.of());
        var contract = features.get(feature.id());
        if (contract != null && !contract.equals(feature)) {
            throw new ServerAssemblyException("Cannot build server: feature " + feature.id() + " is declared with "
                    + "settings type " + feature.settingsType().getName() + ", and " + candidates.get(0).id
                    + " provides it with settings type " + contract.settingsType().getName() + "\n  " + declaredAt
                    + "\n  A feature's id stands for one contract. The application and the plugin are built "
                    + "against different versions of it.");
        }
        var known = providers.get(feature.id());
        if (known != null) {
            return known;
        }
        Provider provider;
        var choice = declarations.providers.get(feature.id());
        var lock = policy.providerLock(feature.id());
        var byDefault = policy.providerDefault(feature.id());
        if (lock != null) {
            // A lock: the application cannot choose against it.
            if (choice != null && !choice.pluginId().equals(lock.subject())) {
                throw new ServerAssemblyException("Cannot build server: the policy chooses the provider of feature "
                        + feature.id() + ", and the application chose another\n  " + policy.name(lock) + "\n  "
                        + choice.describe() + "\n  Remove the application's choice.");
            }
            provider =
                    new Provider(named(feature, lock.subject(), policy.name(lock)), "chosen by " + policy.name(lock));
        } else if (choice == null && byDefault != null) {
            provider = new Provider(named(feature, byDefault.subject(), policy.name(byDefault)),
                    "default of " + policy.name(byDefault));
        } else if (choice != null) {
            var chosen = catalog.get(choice.pluginId());
            if (chosen == null) {
                throw new ServerAssemblyException("Cannot build server: the provider chosen for feature "
                        + feature.id() + " is not available\n  " + choice.describe() + "\n  " + available()
                        + "\n  Add a dependency on the plugin, or choose one that is available.");
            }
            if (!chosen.descriptor.providedFeatures().contains(feature)) {
                throw new ServerAssemblyException("Cannot build server: the provider chosen for feature "
                        + feature.id() + " does not provide it\n  " + choice.describe() + "\n  " + chosen.id
                        + " provides: " + provided(chosen) + "\n  Choose a plugin that provides the feature.");
            }
            provider = new Provider(chosen, "chosen with " + choice.describe());
        } else if (candidates.isEmpty()) {
            throw new ServerAssemblyException("Cannot build server: no plugin provides feature " + feature.id()
                    + "\n  " + declaredAt + "\n  " + available()
                    + "\n  Add a dependency on a plugin that provides the feature.");
        } else if (candidates.size() > 1) {
            var message = new StringBuilder("Cannot build server: " + candidates.size() + " plugins provide feature "
                    + feature.id());
            for (var candidate : candidates) {
                message.append("\n  ").append(candidate.id).append("   (").append(candidate.where).append(')');
            }
            message.append("\n  ")
                    .append(declaredAt)
                    .append("\n  Choose one: ServerBuilder.provider(<the feature>, \"")
                    .append(candidates.get(0).id)
                    .append("\")");
            throw new ServerAssemblyException(message.toString());
        } else {
            provider = new Provider(candidates.get(0), "the only plugin that provides it");
        }
        providers.put(feature.id(), provider);
        return provider;
    }

    /** A provider that the policy names: it must be available and provide the feature. */
    private Available named(Feature<?> feature, String pluginId, String statement) {
        var chosen = catalog.get(pluginId);
        if (chosen == null) {
            throw new ServerAssemblyException("Cannot build server: the policy's provider of feature " + feature.id()
                    + " is not available\n  " + statement + "\n  " + available()
                    + "\n  Add a dependency on the plugin.");
        }
        if (!chosen.descriptor.providedFeatures().contains(feature)) {
            throw new ServerAssemblyException("Cannot build server: the policy's provider of feature " + feature.id()
                    + " does not provide it\n  " + statement + "\n  " + chosen.id + " provides: " + provided(chosen)
                    + "\n  The policy has to be corrected.");
        }
        return chosen;
    }

    private String available() {
        var text = new StringBuilder(explicit ? "plugins in the environment: " : "plugins found on the classpath: ");
        if (catalog.isEmpty()) {
            return text.append("none").toString();
        }
        boolean first = true;
        for (var entry : catalog.values()) {
            text.append(first ? "" : ", ").append(entry.id).append(" (provides ").append(provided(entry)).append(')');
            first = false;
        }
        return text.toString();
    }

    private static String provided(Available entry) {
        var ids = new ArrayList<String>();
        for (var feature : entry.descriptor.providedFeatures()) {
            ids.add(feature.id());
        }
        ids.sort(null);
        return ids.isEmpty() ? "no feature" : String.join(", ", ids);
    }

    // ---- activation

    /** What the application declared: plugins it added, and features it enabled. */
    private void start() {
        var added = new ArrayList<>(declarations.plugins);
        added.sort(Comparator.comparingInt(PluginDecl::position));
        for (var plugin : added) {
            var entry = catalog.get(plugin.plugin().descriptor().id());
            var instance = serverWide(entry, 0, plugin.position(), origin(plugin));
            declareAll(instance, entry, origin(plugin));
        }
        var enables = new ArrayList<>(declarations.enables);
        enables.sort(Comparator.comparingInt(Enable::position));
        Map<String, Enable> serverWide = new HashMap<>();
        for (var enable : enables) {
            var feature = enable.feature();
            var provider = provider(feature, "declared at " + enable.describe()).plugin();
            if (enable.name() == null) {
                var first = serverWide.putIfAbsent(feature.id(), enable);
                if (first != null) {
                    throw new ServerAssemblyException("Cannot build server: feature " + feature.id()
                            + " is enabled twice for the whole server\n  " + first.describe() + "\n  "
                            + enable.describe() + "\n  A feature is enabled for the whole server once. To enable it "
                            + "again for some operations, give the\n  second a name and a scope: enable(name, "
                            + "feature, settings, scope).");
                }
                var instance = serverWide(provider, 0, enable.position(), enable.describe());
                declare(instance, feature, enable.settings());
                continue;
            }
            String key = provider.id + '\0' + enable.name();
            var existing = active.get(key);
            if (existing != null) {
                throw new ServerAssemblyException("Cannot build server: 2 instances of plugin " + provider.id
                        + " are named " + enable.name() + "\n  " + existing.origin + "\n  " + enable.describe()
                        + "\n  A named instance has one declaration, one feature and one scope. Give one of them "
                        + "another name.");
            }
            var instance = new Instance(provider.id,
                    enable.name(),
                    provider.plugin,
                    provider.descriptor,
                    provider.implementation);
            instance.scope = enable.scope();
            instance.activate(0, enable.position(), enable.describe());
            active.put(key, instance);
            work.add(instance);
            declare(instance, feature, enable.settings());
        }
    }

    /** What the policy binds: always for the whole server, after the application's in the tie key. */
    private void policy() {
        for (var statement : policy.statements) {
            int position = policy.position(statement);
            switch (statement.kind()) {
                case REQUIRE_PLUGIN, BIND_IF_AVAILABLE -> {
                    var entry = catalog.get(statement.subject());
                    if (entry == null) {
                        if (statement.kind() == Kind.BIND_IF_AVAILABLE) {
                            policy.note(statement, "not available");
                            continue;
                        }
                        throw new ServerAssemblyException("Cannot build server: policy " + policy.id
                                + " requires plugin " + statement.subject() + ", which is not "
                                + (explicit ? "in the environment" : "on the classpath") + ".\n  "
                                + policy.name(statement) + "\n  " + available()
                                + "\n  Add the plugin's artifact. Nothing on the builder takes a required plugin out.");
                    }
                    String origin = statement.kind() == Kind.REQUIRE_PLUGIN
                            ? "required by policy " + policy.id
                            : "bound by policy " + policy.id + " (available)";
                    var instance = serverWide(entry, 1, position, origin);
                    declareAll(instance, entry, origin);
                    policy.note(statement, "bound (" + entry.where + ")");
                    if (statement.kind() == Kind.REQUIRE_PLUGIN) {
                        required.put(statement, instance);
                    }
                }
                case REQUIRE_FEATURE -> {
                    String origin = "feature " + statement.subject() + " required by policy " + policy.id;
                    var provider = provider(statement.feature(), policy.name(statement)).plugin();
                    var instance = serverWide(provider, 1, position, origin);
                    declare(instance, statement.feature(), null);
                    policy.note(statement, "bound: " + provider.id);
                    required.put(statement, instance);
                }
                default -> {
                }
            }
        }
    }

    /** A plugin the policy requires must contribute something that takes effect. Checked once it has assembled. */
    void requiredTakeEffect() {
        for (var statement : policy.statements) {
            var instance = required.get(statement);
            if (instance == null) {
                continue;
            }
            boolean effective = !instance.offers.isEmpty() || !instance.sinks.isEmpty()
                    || !instance.metricKeys.isEmpty()
                    || !instance.lifecycles.isEmpty()
                    || !instance.healthChecks.isEmpty();
            for (var contribution : instance.contributions) {
                effective |= contribution.effective();
            }
            if (!effective) {
                throw new ServerAssemblyException("Cannot build server: policy " + policy.id + " requires plugin "
                        + instance.pluginId + ", and the plugin contributes nothing that takes effect\n  "
                        + policy.name(statement) + "\n  " + instance.label() + "   "
                        + String.join("; ", instance.originTexts()) + ", " + instance.implementation
                        + "\n  A required plugin that does nothing is not what the policy asked for.");
            }
        }
    }

    /** What the policy forbids: a plugin, however it was activated; a feature, by whatever route it was declared. */
    private void forbidden() {
        for (var instance : active.values()) {
            var plugin = policy.forbids(instance.pluginId);
            if (plugin != null) {
                throw new ServerAssemblyException("Cannot build server: policy " + policy.id + " forbids plugin "
                        + instance.pluginId + "\n  " + policy.name(plugin) + "\n  " + instance.label() + "   "
                        + String.join("; ", instance.originTexts())
                        + "\n  Remove what activates the plugin.");
            }
            for (var feature : instance.declared.keySet()) {
                var forbidden = policy.forbids(feature);
                if (forbidden != null) {
                    throw new ServerAssemblyException("Cannot build server: policy " + policy.id + " forbids feature "
                            + feature + "\n  " + policy.name(forbidden) + "\n  declared for " + instance.label()
                            + "   " + String.join("; ", instance.originTexts())
                            + "\n  Remove what declares the feature. Activating a plugin by id declares every "
                            + "feature it provides.");
                }
            }
        }
    }

    /** Settings the application gave for a feature, on the builder or in a model, against the policy's lock. */
    private void locks() {
        for (var instance : active.values()) {
            for (var given : instance.featureSettings.entrySet()) {
                var lock = policy.featureLock(given.getKey());
                if (lock != null && !lock.value().equals(given.getValue())) {
                    throw new ServerAssemblyException("Cannot build server: the settings of feature " + given.getKey()
                            + " are locked by the policy, and the application gave others\n  " + policy.name(lock)
                            + "\n  " + instance.label() + "   " + String.join("; ", instance.originTexts())
                            + "   settings: " + given.getValue() + "\n  Remove the application's settings.");
                }
            }
        }
    }

    /**
     * The settings of a feature for an instance: what the application gave, on the builder or as a trait's value;
     * else the policy's lock; else the policy's default; else the feature's defaults. Never null.
     */
    Object settingsOf(Instance instance, Feature<?> feature) {
        Object given = instance.featureSettings.get(feature.id());
        if (given != null) {
            return given;
        }
        var lock = policy.featureLock(feature.id());
        if (lock != null) {
            return lock.value();
        }
        var byDefault = policy.featureDefault(feature.id());
        return byDefault != null ? byDefault.value() : feature.defaults();
    }

    /** Adds what active plugins require, until nothing is added. Requirements are about server-wide instances. */
    private void close() {
        while (!work.isEmpty()) {
            var requirer = work.poll();
            for (var required : requirer.descriptor.requiredPlugins()) {
                var entry = catalog.get(required);
                if (entry == null) {
                    throw new ServerAssemblyException("Cannot build server: plugin " + requirer.pluginId
                            + " requires plugin " + required + ", which is not available\n  " + requirer.label()
                            + "   " + String.join("; ", requirer.originTexts()) + ", " + requirer.implementation
                            + "\n  " + available() + "\n  Add a dependency on the plugin it requires.");
                }
                String origin = "required by " + requirer.label();
                declareAll(serverWide(entry, 2, 0, origin), entry, origin);
            }
            for (var feature : requirer.descriptor.requiredFeatures()) {
                String origin = "feature " + feature.id() + " required by " + requirer.label();
                var provider = provider(feature, origin).plugin();
                declare(serverWide(provider, 2, 0, origin), feature, null);
            }
        }
    }

    /** The server-wide instance of a plugin: it exists once, and everything that activates it joins. */
    private Instance serverWide(Available entry, int group, int position, String origin) {
        String key = entry.id + '\0';
        var instance = active.get(key);
        if (instance == null) {
            instance = new Instance(entry.id, "", entry.plugin, entry.descriptor, entry.implementation);
            active.put(key, instance);
            work.add(instance);
        }
        instance.activate(group, position, origin);
        return instance;
    }

    /** Activating a plugin by id declares every feature it provides, so it must be the provider of each. */
    private void declareAll(Instance instance, Available entry, String origin) {
        for (var feature : entry.descriptor.providedFeatures()) {
            var provider = provider(feature,
                    "declared by " + origin + ", which activates plugin " + entry.id
                            + " and with it every feature the plugin provides");
            if (provider.plugin() != entry) {
                throw new ServerAssemblyException("Cannot build server: feature " + feature.id()
                        + " is declared on plugin " + entry.id + ", which is not its provider\n  provider:  "
                        + provider.plugin().id + "   (" + provider.why() + ")\n  " + entry.id + "   " + origin
                        + "\n  Activating a plugin by id declares every feature it provides. Make " + entry.id
                        + " the provider with\n  ServerBuilder.provider(<the feature>, \"" + entry.id + "\"), or "
                        + "enable its other features by feature instead.");
            }
            declare(instance, feature, null);
        }
    }

    private static void declare(Instance instance, Feature<?> feature, Object settings) {
        instance.declared.put(feature.id(), feature);
        if (settings != null) {
            instance.featureSettings.put(feature.id(), settings);
        }
    }

    // ---- features declared by the models of the hosted services

    /** A declaration of a hosted service's model, and what becomes of it. */
    private static final class ModelDeclaration {
        final Service service;
        final String serviceId;
        final int position;
        final ModelFeature feature;
        /** The operations it applies to that the service hosts. */
        final Set<ShapeId> operations = new LinkedHashSet<>();
        ModelFeatureOutcome outcome;
        String detail;
        Object settings;
        Instance instance;
        Provider provider;

        ModelDeclaration(Service service, int position, ModelFeature feature) {
            this.service = service;
            this.serviceId = service.schema() == null ? "a service without a schema" : service.schema().id().toString();
            this.position = position;
            this.feature = feature;
            Set<ShapeId> hosted = new HashSet<>();
            for (var operation : service.getAllOperations()) {
                hosted.add(operation.getApiOperation().schema().id());
            }
            for (var operation : feature.operations()) {
                if (hosted.contains(operation)) {
                    operations.add(operation);
                }
            }
        }

        boolean onService() {
            return feature.shape().toString().equals(serviceId);
        }

        String describe() {
            if (onService()) {
                return "@" + feature.trait() + " on service " + serviceId;
            }
            return "@" + feature.trait() + " on " + (feature.operations().contains(feature.shape()) ? "operation "
                    : "resource ") + feature.shape() + " of service " + serviceId;
        }
    }

    private final List<ModelDeclaration> modelDeclarations = new ArrayList<>();
    final List<ModelFeatureReport> modelReports = new ArrayList<>();

    /**
     * What the models declare, before the set of instances is closed. Whether a declaration is opted out, applies
     * to nothing, or is superseded by the builder is read from the builder and the declaration alone; every other
     * declaration is live and is a starting point of the closure like the builder's own.
     */
    private void model() {
        var disables = new ArrayList<>(declarations.disables);
        disables.sort(Comparator.comparingInt(Disable::position));
        Set<Disable> used = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Service> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int i = 0; i < declarations.services.size(); i++) {
            var service = declarations.services.get(i);
            if (!seen.add(service)) {
                continue;
            }
            int position = i < declarations.servicePositions.size() ? declarations.servicePositions.get(i) : i + 1;
            for (var feature : service.modelFeatures()) {
                var declaration = new ModelDeclaration(service, position, feature);
                modelDeclarations.add(declaration);
                for (var disable : disables) {
                    var forbidden = policy.forbidsOptOut(disable.featureId());
                    if (forbidden != null) {
                        throw new ServerAssemblyException("Cannot build server: policy " + policy.id
                                + " forbids opting out of model-declared features\n  " + disable.describe() + "\n  "
                                + policy.name(forbidden) + "\n  Remove the call.");
                    }
                    if (disable.featureId().equals(feature.feature())
                            && (disable.service() == null
                                    || disable.service().toString().equals(declaration.serviceId))) {
                        used.add(disable);
                        if (declaration.outcome == null) {
                            declaration.outcome = ModelFeatureOutcome.OPTED_OUT;
                            declaration.detail = disable.describe();
                        }
                    }
                }
                if (declaration.outcome != null) {
                    continue;
                }
                if (declaration.operations.isEmpty()) {
                    declaration.outcome = ModelFeatureOutcome.INEFFECTIVE;
                    declaration.detail = "it applies to no operation the service hosts";
                    continue;
                }
                String builder = enabledOnTheBuilder(feature.feature());
                if (builder != null) {
                    // The builder is the more specific word of the same owner. The declaration is still checked
                    // against its feature, because the report shows its settings.
                    var contract = contract(declaration);
                    declaration.provider = provider(contract, "declared by the model: " + declaration.describe());
                    declaration.settings = settings(contract, declaration);
                    var instance = active.get(declaration.provider.plugin().id + '\0');
                    Object own = settingsOf(instance, contract);
                    declaration.outcome = ModelFeatureOutcome.SUPERSEDED;
                    declaration.detail = builder + (own.equals(declaration.settings)
                            ? "; the settings are equal"
                            : "; the builder's settings are " + own);
                }
            }
        }
        for (var disable : disables) {
            if (!used.contains(disable)) {
                throw new ServerAssemblyException(
                        "Cannot build server: an opt-out matches no declaration of a model\n  "
                                + disable.describe() + "\n  " + declared()
                                + "\n  Remove the call: an opt-out that turns nothing off would hide a mistake.");
            }
        }

        // Live declarations, feature by feature in the order of their ids.
        Map<String, List<ModelDeclaration>> forTheServer = new TreeMap<>();
        for (var declaration : modelDeclarations) {
            if (declaration.outcome != null) {
                continue;
            }
            var contract = contract(declaration);
            declaration.provider = provider(contract, "declared by the model: " + declaration.describe());
            declaration.settings = settings(contract, declaration);
            if (contract.isModelServerWide()) {
                if (!declaration.onService()) {
                    throw new ServerAssemblyException("Cannot build server: feature " + contract.id()
                            + " is for the whole server, and a model declares it on a shape inside a service\n  "
                            + declaration.describe() + "\n  Its trait belongs on services only. Move the trait to "
                            + "the service, or opt the declaration out.");
                }
                forTheServer.computeIfAbsent(contract.id(), id -> new ArrayList<>()).add(declaration);
                continue;
            }
            var plugin = declaration.provider.plugin();
            String name = "model:" + contract.id() + "@" + declaration.serviceId
                    + (declaration.onService() ? "" : ":" + declaration.feature.shape());
            String key = plugin.id + '\0' + name;
            if (active.containsKey(key)) {
                throw new ServerAssemblyException("Cannot build server: 2 hosted services have the id "
                        + declaration.serviceId + " and both declare feature " + contract.id() + "\n  "
                        + declaration.describe() + "\n  A model's declaration is named by its service. Host the "
                        + "services in two servers, or opt the feature out and enable it on the builder.");
            }
            var instance = new Instance(plugin.id, name, plugin.plugin, plugin.descriptor, plugin.implementation);
            var service = declaration.service;
            var operations = declaration.operations;
            instance.scope = (hosted, operation) -> hosted == service && operations.contains(operation.schema().id());
            instance.activate(0, declaration.position, "declared by the model: " + declaration.describe());
            active.put(key, instance);
            work.add(instance);
            declare(instance, contract, declaration.settings);
            declaration.instance = instance;
            declaration.outcome = ModelFeatureOutcome.BOUND;
        }
        for (var live : forTheServer.entrySet()) {
            forTheServer(live.getKey(), live.getValue());
        }
    }

    /**
     * A feature for the whole server that models declare: every hosted service that has operations must carry it,
     * with equal settings, or it would be applied to a service whose model did not ask for it.
     */
    private void forTheServer(String featureId, List<ModelDeclaration> live) {
        var first = live.get(0);
        for (var declaration : modelDeclarations) {
            if (declaration.feature.feature().equals(featureId)
                    && declaration.outcome == ModelFeatureOutcome.OPTED_OUT) {
                throw new ServerAssemblyException("Cannot build server: feature " + featureId
                        + " is for the whole server, and is opted out for one service while another declares it\n  "
                        + "opted out:  " + declaration.describe() + "   (" + declaration.detail + ")\n  declared:   "
                        + first.describe() + "\n  It would still act on the service that opted out. Opt it out for "
                        + "every service with\n  ServerBuilder.disableModelFeature(\"" + featureId
                        + "\"), or enable it "
                        + "on the builder.");
            }
        }
        Set<Service> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (var service : declarations.services) {
            if (!seen.add(service) || service.getAllOperations().isEmpty()) {
                continue;
            }
            ModelDeclaration own = null;
            for (var declaration : live) {
                if (declaration.service == service) {
                    own = declaration;
                }
            }
            if (own == null) {
                String id = service.schema() == null ? "a service without a schema" : service.schema().id().toString();
                throw new ServerAssemblyException("Cannot build server: feature " + featureId
                        + " is for the whole server, and a hosted service does not declare it\n  declared:      "
                        + first.describe() + "\n  not declared:  service " + id + "\n  It would be applied to a "
                        + "service whose model did not ask for it. Enable the feature on the builder to\n  decide for "
                        + "the server, or opt it out.");
            }
            if (!own.settings.equals(first.settings)) {
                throw new ServerAssemblyException("Cannot build server: feature " + featureId
                        + " is for the whole server, and hosted services declare it with different settings\n  "
                        + first.describe() + "   " + first.settings + "\n  " + own.describe() + "   " + own.settings
                        + "\n  Enable the feature on the builder to decide for the server, or opt it out.");
            }
        }
        var plugin = first.provider.plugin();
        Instance instance = null;
        for (var declaration : live) {
            instance = serverWide(plugin, 0, declaration.position, "declared by the model: " + declaration.describe());
            declaration.instance = instance;
            declaration.outcome = ModelFeatureOutcome.BOUND;
        }
        declare(instance, features.get(featureId), first.settings);
    }

    /**
     * After the closure, on the final set: a live declaration for some operations of a feature that something
     * other than the application also declared for the whole server. Equal settings: the declaration is
     * superseded. Other settings: the model and the requirement contradict each other, and the application
     * decides. Removing the named instance changes nothing else: the same plugin's instance for the whole server
     * keeps every requirement of its descriptor in effect.
     */
    private void supersededByARequirement() {
        for (var declaration : modelDeclarations) {
            var named = declaration.instance;
            if (declaration.outcome != ModelFeatureOutcome.BOUND || !named.named()) {
                continue;
            }
            String featureId = declaration.feature.feature();
            var whole = active.get(named.pluginId + '\0');
            if (whole == null || !whole.declared.containsKey(featureId)) {
                continue;
            }
            var contract = features.get(featureId);
            Object settings = settingsOf(whole, contract);
            whole.place();
            if (!settings.equals(declaration.settings)) {
                throw new ServerAssemblyException("Cannot build server: the model and a requirement disagree about "
                        + "the settings of feature " + featureId + "\n  declared by the model: "
                        + declaration.describe() + "   settings: " + declaration.settings
                        + "\n  for the whole server:  " + whole.label() + "   "
                        + String.join("; ", whole.originTexts()) + "   settings: " + settings
                        + "\n  Enable the feature on the builder to decide, or opt the model's declaration out "
                        + "with\n  ServerBuilder.disableModelFeature(\"" + featureId + "\").");
            }
            active.remove(named.pluginId + '\0' + named.name);
            declaration.instance = whole;
            declaration.outcome = ModelFeatureOutcome.SUPERSEDED;
            declaration.detail = whole.label() + " for the whole server (" + String.join("; ", whole.originTexts())
                    + "); the settings are equal";
        }
    }

    /** The builder call that declares a feature for the whole server, or null. */
    private String enabledOnTheBuilder(String featureId) {
        var enables = new ArrayList<>(declarations.enables);
        enables.sort(Comparator.comparingInt(Enable::position));
        for (var enable : enables) {
            if (enable.name() == null && enable.feature().id().equals(featureId)) {
                return enable.describe();
            }
        }
        var added = new ArrayList<>(declarations.plugins);
        added.sort(Comparator.comparingInt(PluginDecl::position));
        for (var plugin : added) {
            for (var provided : plugin.plugin().descriptor().providedFeatures()) {
                if (provided.id().equals(featureId)) {
                    return origin(plugin);
                }
            }
        }
        return null;
    }

    /** The feature a model's declaration is of, checked against the trait that declared it. */
    private Feature<?> contract(ModelDeclaration declaration) {
        String featureId = declaration.feature.feature();
        var contract = features.get(featureId);
        if (contract == null) {
            throw new ServerAssemblyException("Cannot build server: no plugin provides feature " + featureId
                    + "\n  declared by the model: " + declaration.describe() + "\n  " + available()
                    + "\n  Add a dependency on a plugin that provides the feature, or opt this declaration out "
                    + "with\n  ServerBuilder.disableModelFeature(\"" + featureId + "\").");
        }
        if (!declaration.feature.trait().equals(contract.modelTrait())) {
            throw new ServerAssemblyException("Cannot build server: the generated service maps "
                    + declaration.feature.trait() + " to " + featureId + ", but that feature "
                    + (contract.modelTrait() == null ? "cannot be declared by a model"
                            : "is declared by " + contract.modelTrait())
                    + "\n  declared by the model: " + declaration.describe() + "\n  What code generation was told "
                    + "and the feature's contract disagree. Correct the mapping given to code\n  generation, or opt "
                    + "this declaration out.");
        }
        return contract;
    }

    private static Object settings(Feature<?> contract, ModelDeclaration declaration) {
        try {
            return contract.settingsFromTrait(declaration.feature.value());
        } catch (RuntimeException e) {
            throw new ServerAssemblyException("Cannot build server: the model's settings for " + contract.id()
                    + " are refused\n  " + declaration.describe() + ": " + e.getMessage());
        }
    }

    /** What the models declare, for a message. */
    private String declared() {
        if (modelDeclarations.isEmpty()) {
            return "The models of the hosted services declare no feature.";
        }
        var text = new StringBuilder("declared by the models:");
        for (var declaration : modelDeclarations) {
            text.append("\n    ").append(declaration.feature.feature()).append("   ").append(declaration.describe());
        }
        return text.toString();
    }

    private void modelReport() {
        for (var declaration : modelDeclarations) {
            String detail = declaration.detail;
            if (declaration.outcome == ModelFeatureOutcome.BOUND) {
                var operations = new ArrayList<String>();
                for (var operation : declaration.operations) {
                    operations.add(operation.getName());
                }
                detail = declaration.instance.label()
                        + (declaration.instance.named() ? "   operations: " + String.join(", ", operations) : "");
            }
            modelReports.add(new ModelFeatureReport(declaration.feature.feature(),
                    declaration.describe(),
                    declaration.outcome,
                    detail,
                    declaration.settings == null ? null : declaration.settings.toString()));
        }
    }

    private void conflicts() {
        Map<String, List<Instance>> byPlugin = new TreeMap<>();
        for (var instance : active.values()) {
            byPlugin.computeIfAbsent(instance.pluginId, id -> new ArrayList<>()).add(instance);
        }
        for (var instances : byPlugin.values()) {
            var first = instances.get(0);
            for (var conflicting : first.descriptor.conflicts()) {
                var others = byPlugin.get(conflicting);
                if (others != null) {
                    var other = others.get(0);
                    throw new ServerAssemblyException("Cannot build server: plugin " + first.pluginId
                            + " cannot be combined with plugin " + other.pluginId + "\n  " + first.label() + "   "
                            + String.join("; ", first.originTexts()) + "\n  " + other.label() + "   "
                            + String.join("; ", other.originTexts()) + "\n  " + first.pluginId
                            + " declares the conflict. Remove one of the two.");
                }
            }
        }
    }

    private void report() {
        Map<String, List<String>> declaredFor = new TreeMap<>();
        for (var instance : active.values()) {
            for (var feature : instance.declared.values()) {
                Object given = instance.featureSettings.get(feature.id());
                declaredFor.computeIfAbsent(feature.id(), id -> new ArrayList<>())
                        .add(instance.label() + "   settings: " + settingsOf(instance, feature)
                                + (given != null ? " (the application's)"
                                        : policy.featureLock(feature.id()) != null ? " (locked by the policy)"
                                                : policy.featureDefault(feature.id()) != null
                                                        ? " (the policy's default)"
                                                        : " (the feature's defaults)"));
                activeFeatures.put(feature.id(), instance.pluginId);
            }
        }
        for (var declared : declaredFor.entrySet()) {
            var provider = providers.get(declared.getKey());
            reports.add(new FeatureReport(declared.getKey(),
                    provider.plugin().id,
                    provider.why(),
                    declared.getValue()));
        }
    }
}
