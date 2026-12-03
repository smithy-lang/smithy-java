/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import software.amazon.smithy.java.server.Assembler.Contribution;
import software.amazon.smithy.java.server.Assembler.Instance;
import software.amazon.smithy.java.server.Assembler.PluginDecl;
import software.amazon.smithy.java.server.Declarations.Enable;
import software.amazon.smithy.java.server.plugins.AssemblyReport.FeatureReport;
import software.amazon.smithy.java.server.plugins.Feature;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.PluginEnvironment;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerPlugin;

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
            this.id = descriptor.id();
            this.plugin = plugin;
            this.descriptor = descriptor;
            this.implementation = Assembler.typeName(plugin);
            this.where = where;
        }
    }

    /** The plugin that provides a feature, and why it is the one. */
    record Provider(Available plugin, String why) {}

    private final Declarations declarations;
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

    Instances(Declarations declarations, PluginEnvironment environment) {
        this.declarations = declarations;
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
        close();
        for (var instance : active.values()) {
            instance.place();
        }
        conflicts();
        all.addAll(active.values());
        all.sort(Comparator.comparing(instance -> instance.key));
        report();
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
            catalog.put(descriptor.id(), entry);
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
        var known = providers.get(feature.id());
        if (known != null) {
            return known;
        }
        var candidates = providing.getOrDefault(feature.id(), List.of());
        var contract = features.get(feature.id());
        if (contract != null && !contract.equals(feature)) {
            throw new ServerAssemblyException("Cannot build server: feature " + feature.id() + " is declared with "
                    + "settings type " + feature.settingsType().getName() + ", and " + candidates.get(0).id
                    + " provides it with settings type " + contract.settingsType().getName() + "\n  " + declaredAt
                    + "\n  A feature's id stands for one contract. The application and the plugin are built "
                    + "against different versions of it.");
        }
        Provider provider;
        var choice = declarations.providers.get(feature.id());
        if (choice != null) {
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
                        .add(instance.label() + "   settings: "
                                + (given != null ? given + " (the application's)"
                                        : feature.defaults()
                                                + " (the feature's defaults)"));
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
