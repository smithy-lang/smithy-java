/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import software.amazon.smithy.java.server.Assembler.Instance;
import software.amazon.smithy.java.server.PolicySelection.Policy;
import software.amazon.smithy.java.server.plugins.AssemblyReport.EngineReport;
import software.amazon.smithy.java.server.plugins.AssemblyReport.SettingReport;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerSetting;

/**
 * The one value of every server setting, and the engine. Decided from descriptors and the builder alone, before
 * any plugin assembles.
 */
final class Settings {

    /**
     * The engine a resolution chose.
     *
     * @param provider the engine, or null if none was found
     * @param missing what to say when a server is built and there is no engine
     */
    record Engine(ServerProvider provider, EngineReport report, String missing) {}

    final Map<ServerSetting<?>, Object> values = new LinkedHashMap<>();
    final List<SettingReport> reports = new ArrayList<>();

    /**
     * @param instances the active plugins, in tie-key order
     */
    Settings(Declarations declarations, List<Instance> instances, Policy policy) {
        for (var setting : ServerSetting.all()) {
            Object value;
            String why;
            var lock = policy.settingLock(setting);
            var policyDefault = policy.settingDefault(setting);
            if (lock != null) {
                value = lock.value();
                why = "locked by policy " + policy.id;
                if (declarations.settings.containsKey(setting)
                        && !Objects.equals(declarations.settings.get(setting), value)) {
                    throw new ServerAssemblyException("Cannot build server: setting " + setting.name()
                            + " is locked by the policy, and the application gave another value\n  "
                            + policy.name(lock) + "\n  the application: " + setting.name() + " = "
                            + declarations.settings.get(setting) + "\n  Remove the application's value.");
                }
            } else if (declarations.settings.containsKey(setting)) {
                value = declarations.settings.get(setting);
                why = "the application";
            } else if (policyDefault != null) {
                value = policyDefault.value();
                why = "default of policy " + policy.id;
            } else {
                Instance from = null;
                Object chosen = null;
                for (var instance : instances) {
                    if (instance.descriptor == null || !instance.descriptor.settingDefaults().containsKey(setting)) {
                        continue;
                    }
                    Object candidate = instance.descriptor.settingDefaults().get(setting);
                    if (from != null && !Objects.equals(chosen, candidate)) {
                        var two = new ArrayList<>(List.of(from, instance));
                        two.sort(Comparator.comparing(i -> i.pluginId));
                        throw new ServerAssemblyException("Cannot build server: 2 plugins have different defaults "
                                + "for setting " + setting.name() + "\n  " + two.get(0).pluginId + "   "
                                + two.get(0).descriptor.settingDefaults().get(setting) + "\n  " + two.get(1).pluginId
                                + "   " + two.get(1).descriptor.settingDefaults().get(setting)
                                + "\n  A setting has one value, and the order of plugins does not choose it. Give "
                                + "the setting a value on the builder.");
                    }
                    if (from == null) {
                        from = instance;
                        chosen = candidate;
                    }
                }
                value = from != null ? chosen : setting.defaultValue();
                why = from != null ? "default of plugin " + from.pluginId : "the server's default";
            }
            values.put(setting, value);
            reports.add(new SettingReport(setting.name(), value == null ? "none" : String.valueOf(value), why));
        }
        for (var instance : instances) {
            if (instance.descriptor == null) {
                continue;
            }
            for (var requirement : instance.descriptor.settingRequirements()) {
                Object value = values.get(requirement.setting());
                boolean met;
                try {
                    met = requirement.test(value);
                } catch (RuntimeException e) {
                    met = false;
                }
                if (!met) {
                    throw new ServerAssemblyException("Cannot build server: plugin " + instance.pluginId
                            + " does not accept the value of setting " + requirement.setting().name() + "\n  "
                            + requirement.setting().name() + " = " + value + "   ("
                            + why(requirement.setting()) + ")\n  " + requirement.message());
                }
            }
        }
    }

    private String why(ServerSetting<?> setting) {
        for (var report : reports) {
            if (report.name().equals(setting.name())) {
                return report.why();
            }
        }
        throw new IllegalStateException(setting.name());
    }

    @SuppressWarnings("unchecked")
    <T> T get(ServerSetting<T> setting) {
        return (T) values.get(setting);
    }

    /**
     * The engine: the one the application supplied, else the one with the name that was set, else the one with the
     * highest priority. Two candidates that nothing chooses between are an error, never the first one found.
     *
     * @param found the engines the environment holds, in any order
     */
    Engine engine(Declarations declarations, List<ServerProvider> found) {
        var supplied = declarations.engineProvider;
        if (supplied != null) {
            return new Engine(supplied,
                    new EngineReport(supplied.name(), Assembler.typeName(supplied), "supplied by the application"),
                    null);
        }
        var engines = new ArrayList<>(found);
        engines.sort(Comparator.comparing(ServerProvider::name).thenComparing(Assembler::typeName));
        String name = get(ServerSetting.ENGINE);
        var candidates = new ArrayList<ServerProvider>();
        if (name != null) {
            for (var engine : engines) {
                if (engine.name().equals(name)) {
                    candidates.add(engine);
                }
            }
            if (candidates.isEmpty()) {
                throw new ServerAssemblyException("Cannot build server: no server engine is named '" + name
                        + "'\n  engine = " + name + "   (" + why(ServerSetting.ENGINE) + ")\n  engines found: "
                        + describe(engines) + "\n  Add a dependency on the engine, or name one that was found.");
            }
            if (candidates.size() > 1) {
                throw new ServerAssemblyException("Cannot build server: " + candidates.size()
                        + " server engines are named '" + name + "'\n  " + describe(candidates)
                        + "\n  An engine's name chooses one engine. Remove one from the classpath, or supply the "
                        + "engine itself with ServerBuilder.engine(provider).");
            }
            var chosen = candidates.get(0);
            return new Engine(chosen,
                    new EngineReport(name, Assembler.typeName(chosen), "named by " + why(ServerSetting.ENGINE)),
                    null);
        }
        if (engines.isEmpty()) {
            return new Engine(null,
                    new EngineReport(null, null, "none found"),
                    "No server engine found on the classpath. Add a dependency such as server-http or "
                            + "server-netty.");
        }
        int highest = Integer.MIN_VALUE;
        for (var engine : engines) {
            highest = Math.max(highest, engine.priority());
        }
        for (var engine : engines) {
            if (engine.priority() == highest) {
                candidates.add(engine);
            }
        }
        if (candidates.size() > 1) {
            throw new ServerAssemblyException("Cannot build server: " + candidates.size()
                    + " server engines share the highest priority (" + highest + ")\n  " + describe(candidates)
                    + "\n  Choose one by name with ServerBuilder.engine(name).");
        }
        var chosen = Objects.requireNonNull(candidates.get(0));
        return new Engine(chosen,
                new EngineReport(chosen.name(), Assembler.typeName(chosen), "the highest priority found"),
                null);
    }

    private static String describe(List<ServerProvider> engines) {
        if (engines.isEmpty()) {
            return "none";
        }
        var text = new StringBuilder();
        for (var engine : engines) {
            text.append(text.isEmpty() ? "" : ", ")
                    .append(engine.name())
                    .append(" (")
                    .append(Assembler.typeName(engine))
                    .append(", priority ")
                    .append(engine.priority())
                    .append(')');
        }
        return text.toString();
    }
}
