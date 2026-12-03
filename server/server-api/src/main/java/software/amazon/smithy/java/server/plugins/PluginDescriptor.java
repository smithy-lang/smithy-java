/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The constant metadata of a {@link ServerPlugin}: its id, what it needs and what it cannot be combined with, and
 * the settings it has an opinion on. Everything here is known before any plugin assembles, so that the set of
 * active plugins and every setting are final by then.
 */
public final class PluginDescriptor {

    /**
     * A condition a plugin puts on the final value of a setting.
     *
     * @param message what to tell the application when the value does not meet it
     */
    public record SettingRequirement<T>(ServerSetting<T> setting, Predicate<T> ok, String message) {
        public SettingRequirement {
            Objects.requireNonNull(setting, "setting");
            Objects.requireNonNull(ok, "ok");
            Objects.requireNonNull(message, "message");
        }

        /** Whether a value meets the condition. */
        public boolean test(Object value) {
            return ok.test(value == null ? null : setting.type().cast(value));
        }
    }

    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9-]*(\\.[a-z0-9][a-z0-9-]*)*");

    private final String id;
    private final List<Feature<?>> providedFeatures;
    private final List<String> requiredPlugins;
    private final List<Feature<?>> requiredFeatures;
    private final List<String> conflicts;
    private final Map<ServerSetting<?>, Object> settingDefaults;
    private final List<SettingRequirement<?>> settingRequirements;

    private PluginDescriptor(BuilderImpl builder) {
        this.id = builder.id;
        this.providedFeatures = List.copyOf(builder.providedFeatures);
        this.requiredPlugins = List.copyOf(builder.requiredPlugins);
        this.requiredFeatures = List.copyOf(builder.requiredFeatures);
        this.conflicts = List.copyOf(builder.conflicts);
        this.settingDefaults = Collections.unmodifiableMap(new LinkedHashMap<>(builder.settingDefaults));
        this.settingRequirements = List.copyOf(builder.settingRequirements);
    }

    /**
     * @param id the plugin's id: stable, unique, lower case and dotted, beginning with the name of whoever owns
     *        it, such as {@code example.audit}. The id {@code app} is the application's own registrations.
     * @throws IllegalArgumentException if the id is not lower-case words of letters, digits and {@code -}
     *         separated by dots, or is {@code app}
     */
    public static Builder builder(String id) {
        return new BuilderImpl(checkId(id));
    }

    /** Checks the form of a plugin id. */
    public static String checkId(String id) {
        Objects.requireNonNull(id, "id");
        if (!ID.matcher(id).matches()) {
            throw new IllegalArgumentException("A plugin id is lower-case words of letters, digits and '-' "
                    + "separated by dots, such as example.audit: '" + id + "'");
        }
        if (id.equals("app")) {
            throw new IllegalArgumentException("The plugin id 'app' is the application's own registrations");
        }
        return id;
    }

    /** Builds a descriptor. */
    public interface Builder {

        /** This plugin implements the feature: declaring the feature activates this plugin. */
        Builder provides(Feature<?> feature);

        /**
         * This plugin needs a feature: the feature's provider is activated for the whole server, with the feature
         * declared for it, whenever this plugin is active.
         */
        Builder requires(Feature<?> feature);

        /**
         * This plugin needs another: the other plugin is activated for the whole server whenever this one is
         * active. It says nothing about order.
         */
        Builder requires(String pluginId);

        /** This plugin cannot be combined with another: both active fails the build. */
        Builder conflictsWith(String pluginId);

        /**
         * A default for a setting, used when neither the application nor the policy gives a value. Not for
         * {@link ServerSetting#ENGINE}, which a plugin never chooses.
         */
        <T> Builder settingDefault(ServerSetting<T> setting, T value);

        /** A condition on the final value of a setting; the build fails with the message if it is not met. */
        <T> Builder settingRequirement(ServerSetting<T> setting, Predicate<T> ok, String message);

        PluginDescriptor build();
    }

    private static final class BuilderImpl implements Builder {
        private final String id;
        private final List<Feature<?>> providedFeatures = new ArrayList<>();
        private final List<String> requiredPlugins = new ArrayList<>();
        private final List<Feature<?>> requiredFeatures = new ArrayList<>();
        private final List<String> conflicts = new ArrayList<>();
        private final Map<ServerSetting<?>, Object> settingDefaults = new LinkedHashMap<>();
        private final List<SettingRequirement<?>> settingRequirements = new ArrayList<>();

        BuilderImpl(String id) {
            this.id = id;
        }

        @Override
        public Builder provides(Feature<?> feature) {
            Objects.requireNonNull(feature, "feature");
            for (var provided : providedFeatures) {
                if (provided.id().equals(feature.id()) && !provided.equals(feature)) {
                    throw new IllegalArgumentException("Feature " + feature.id()
                            + " is provided twice with different settings types");
                }
            }
            if (!providedFeatures.contains(feature)) {
                providedFeatures.add(feature);
            }
            return this;
        }

        @Override
        public Builder requires(Feature<?> feature) {
            requiredFeatures.add(Objects.requireNonNull(feature, "feature"));
            return this;
        }

        @Override
        public Builder requires(String pluginId) {
            requiredPlugins.add(checkId(pluginId));
            return this;
        }

        @Override
        public Builder conflictsWith(String pluginId) {
            conflicts.add(checkId(pluginId));
            return this;
        }

        @Override
        public <T> Builder settingDefault(ServerSetting<T> setting, T value) {
            if (setting == ServerSetting.ENGINE) {
                throw new IllegalArgumentException("A plugin does not choose the engine");
            }
            settingDefaults.put(setting, setting.cast(value));
            return this;
        }

        @Override
        public <T> Builder settingRequirement(ServerSetting<T> setting, Predicate<T> ok, String message) {
            settingRequirements.add(new SettingRequirement<>(setting, ok, message));
            return this;
        }

        @Override
        public PluginDescriptor build() {
            return new PluginDescriptor(this);
        }
    }

    public String id() {
        return id;
    }

    /** The features this plugin implements. */
    public List<Feature<?>> providedFeatures() {
        return providedFeatures;
    }

    /** The features this plugin requires. */
    public List<Feature<?>> requiredFeatures() {
        return requiredFeatures;
    }

    /** The ids of the plugins this one requires. */
    public List<String> requiredPlugins() {
        return requiredPlugins;
    }

    /** The ids of the plugins this one cannot be combined with. */
    public List<String> conflicts() {
        return conflicts;
    }

    /** This plugin's defaults for settings. */
    public Map<ServerSetting<?>, Object> settingDefaults() {
        return settingDefaults;
    }

    public List<SettingRequirement<?>> settingRequirements() {
        return settingRequirements;
    }

    @Override
    public String toString() {
        return id;
    }
}
