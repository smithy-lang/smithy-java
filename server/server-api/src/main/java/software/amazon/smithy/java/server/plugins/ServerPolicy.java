/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * What a distribution decides for every server that states its id: plugins that are always bound and where they
 * go, who owns what a server has one of, which plugin provides a feature, what is forbidden, and settings that
 * are defaulted or locked. An immutable value: a list of statements, which the report prints one by one.
 *
 * <p>Nothing on the server's builder removes a policy or what it requires, and a declaration of the application
 * that contradicts a statement fails the build and names the statement. A policy cannot change the sequence of
 * the points or make contradictory rules hold. It is not a security boundary against code in the same process:
 * what it promises is that what it requires cannot be removed through the builder, and that it is in the report.
 */
public final class ServerPolicy {

    /** The kinds of statement a policy makes. */
    public enum Kind {
        REQUIRE_PLUGIN,
        REQUIRE_FEATURE,
        BIND_IF_AVAILABLE,
        FORBID,
        PROVIDER,
        PROVIDER_DEFAULT,
        PIN_FIRST,
        PIN_LAST,
        BAND,
        RULE,
        SLOT,
        SETTING_DEFAULT,
        SETTING_LOCK,
        FEATURE_SETTINGS_DEFAULT,
        FEATURE_SETTINGS_LOCK,
        FORBID_MODEL_OPT_OUT,
        FORBID_WAIVERS,
        EXEMPTION
    }

    /**
     * One statement of a policy. Which members are set depends on the kind.
     *
     * @param text the statement as it was written, such as {@code require example.trace}
     * @param subject the plugin id, feature id or contribution id the statement is about; for an exemption, what
     *        is exempt; null where there is none
     * @param contributions for a pin, the contributions in the order they run
     * @param value a setting's value, a feature's settings, or an exemption's reason
     */
    public record Statement(
            Kind kind,
            String text,
            String subject,
            Feature<?> feature,
            Point point,
            List<String> contributions,
            Band band,
            Rule rule,
            Slot slot,
            ServerSetting<?> setting,
            Object value) {}

    private final String id;
    private final String version;
    private final List<Statement> statements;

    private ServerPolicy(String id, String version, List<Statement> statements) {
        this.id = id;
        this.version = version;
        this.statements = List.copyOf(statements);
    }

    /**
     * @param id the policy's id: lower case and dotted, beginning with the name of the organisation that owns it,
     *        such as {@code example.standard}. It says which policy, and stays the same from release to release
     * @param version reported, and never matched
     */
    public static Builder builder(String id, String version) {
        return new Builder(checkId(id), Objects.requireNonNull(version, "version"));
    }

    /** Checks the form of a policy id. */
    public static String checkId(String id) {
        try {
            return PluginDescriptor.checkId(id);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("A policy id is lower-case words of letters, digits and '-' "
                    + "separated by dots, such as example.standard: '" + id + "'", e);
        }
    }

    public String id() {
        return id;
    }

    public String version() {
        return version;
    }

    /** The statements, in the order they were made. */
    public List<Statement> statements() {
        return statements;
    }

    /** Builds a policy. */
    public static final class Builder {
        private final String id;
        private final String version;
        private final List<Statement> statements = new ArrayList<>();

        private Builder(String id, String version) {
            this.id = id;
            this.version = version;
        }

        private Builder add(
                Kind kind,
                String text,
                String subject,
                Feature<?> feature,
                Point point,
                List<String> contributions,
                Band band,
                Rule rule,
                Slot slot,
                ServerSetting<?> setting,
                Object value
        ) {
            statements.add(new Statement(kind,
                    text,
                    subject,
                    feature,
                    point,
                    contributions == null ? List.of() : List.copyOf(contributions),
                    band,
                    rule,
                    slot,
                    setting,
                    value));
            return this;
        }

        /** The plugin is bound for the whole server; it must be available, or the build fails. */
        public Builder require(String pluginId) {
            PluginDescriptor.checkId(pluginId);
            return add(Kind.REQUIRE_PLUGIN,
                    "require " + pluginId,
                    pluginId,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }

        /** The plugin that provides the feature is bound for the whole server, with the feature declared. */
        public Builder require(Feature<?> feature) {
            return add(Kind.REQUIRE_FEATURE,
                    "require " + feature.id(),
                    feature.id(),
                    feature,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }

        /** The plugin is bound for the whole server when it is available, and is not missed when it is not. */
        public Builder bindIfAvailable(String pluginId) {
            PluginDescriptor.checkId(pluginId);
            return add(Kind.BIND_IF_AVAILABLE,
                    "bindIfAvailable " + pluginId,
                    pluginId,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }

        /**
         * A plugin id: no instance of the plugin may exist, however it was activated. A feature id: the feature
         * may not be declared for any instance, by any route.
         */
        public Builder forbid(String pluginOrFeatureId) {
            Objects.requireNonNull(pluginOrFeatureId, "pluginOrFeatureId");
            return add(Kind.FORBID,
                    "forbid " + pluginOrFeatureId,
                    pluginOrFeatureId,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }

        /** The plugin that provides the feature: a lock, which the application cannot choose against. */
        public Builder provider(Feature<?> feature, String pluginId) {
            PluginDescriptor.checkId(pluginId);
            return add(Kind.PROVIDER,
                    "provider(" + feature.id() + ", " + pluginId + ")",
                    pluginId,
                    feature,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }

        /** The plugin that provides the feature when the application did not choose. */
        public Builder providerDefault(Feature<?> feature, String pluginId) {
            PluginDescriptor.checkId(pluginId);
            return add(Kind.PROVIDER_DEFAULT,
                    "providerDefault(" + feature.id() + ", " + pluginId + ")",
                    pluginId,
                    feature,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }

        /** The contributions that run first at a point, before every band, in this order. */
        public Builder pinFirst(Point point, String... contributions) {
            return add(Kind.PIN_FIRST,
                    "pinFirst(" + point + ", " + String.join(", ", contributions) + ")",
                    null,
                    null,
                    Objects.requireNonNull(point, "point"),
                    List.of(contributions),
                    null,
                    null,
                    null,
                    null,
                    null);
        }

        /** The contributions that run last at a point, after every band, in this order. */
        public Builder pinLast(Point point, String... contributions) {
            return add(Kind.PIN_LAST,
                    "pinLast(" + point + ", " + String.join(", ", contributions) + ")",
                    null,
                    null,
                    Objects.requireNonNull(point, "point"),
                    List.of(contributions),
                    null,
                    null,
                    null,
                    null,
                    null);
        }

        /**
         * First at {@code start} in the order given, and last at {@code end} in the reverse order: the first
         * named is the outermost. It is a placement at two points, and claims nothing more.
         */
        public Builder enclose(Point start, Point end, String... outerToInner) {
            String text = "enclose(" + start + ", " + end + ", " + String.join(", ", outerToInner) + ")";
            var reversed = new ArrayList<>(Arrays.asList(outerToInner));
            Collections.reverse(reversed);
            add(Kind.PIN_FIRST,
                    text,
                    null,
                    null,
                    Objects.requireNonNull(start, "start"),
                    List.of(outerToInner),
                    null,
                    null,
                    null,
                    null,
                    null);
            return add(Kind.PIN_LAST,
                    text,
                    null,
                    null,
                    Objects.requireNonNull(end, "end"),
                    reversed,
                    null,
                    null,
                    null,
                    null,
                    null);
        }

        /** The band of a contribution at a point, in place of the one its plugin gave. */
        public Builder band(Point point, String contribution, Band band) {
            return add(Kind.BAND,
                    "band(" + point + ", " + contribution + ", " + band + ")",
                    Objects.requireNonNull(contribution, "contribution"),
                    null,
                    Objects.requireNonNull(point, "point"),
                    null,
                    Objects.requireNonNull(band, "band"),
                    null,
                    null,
                    null,
                    null);
        }

        /** A required rule of the policy for a contribution at a point. The application cannot waive it. */
        public Builder rule(Point point, String contribution, Rule rule) {
            return add(Kind.RULE,
                    "rule(" + point + ", " + contribution + ", " + rule + ")",
                    Objects.requireNonNull(contribution, "contribution"),
                    null,
                    Objects.requireNonNull(point, "point"),
                    null,
                    null,
                    Objects.requireNonNull(rule, "rule"),
                    null,
                    null,
                    null);
        }

        /** The owner of a slot: the contribution must be an offer for it. */
        public Builder slot(Slot slot, String contribution) {
            return add(Kind.SLOT,
                    "slot(" + slot + ", " + contribution + ")",
                    Objects.requireNonNull(contribution, "contribution"),
                    null,
                    null,
                    null,
                    null,
                    null,
                    Objects.requireNonNull(slot, "slot"),
                    null,
                    null);
        }

        /** The value of a setting when the application gives none. */
        public <T> Builder settingDefault(ServerSetting<T> setting, T value) {
            return add(Kind.SETTING_DEFAULT,
                    "settingDefault(" + setting + ", " + value + ")",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    setting,
                    setting.cast(value));
        }

        /** The value of a setting; another value from the application fails the build. */
        public <T> Builder lock(ServerSetting<T> setting, T value) {
            return add(Kind.SETTING_LOCK,
                    "lock(" + setting + ", " + value + ")",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    setting,
                    setting.cast(value));
        }

        /** The settings of a feature where the application gives none. */
        public <S> Builder settingsDefault(Feature<S> feature, S settings) {
            return add(Kind.FEATURE_SETTINGS_DEFAULT,
                    "settingsDefault(" + feature.id() + ", " + settings + ")",
                    feature.id(),
                    feature,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    feature.settingsType().cast(Objects.requireNonNull(settings, "settings")));
        }

        /** The settings of a feature, for every instance; other settings from the application fail the build. */
        public <S> Builder lock(Feature<S> feature, S settings) {
            return add(Kind.FEATURE_SETTINGS_LOCK,
                    "lock(" + feature.id() + ", " + settings + ")",
                    feature.id(),
                    feature,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    feature.settingsType().cast(Objects.requireNonNull(settings, "settings")));
        }

        /** The application may not opt out of any feature a model declares. */
        public Builder forbidModelOptOut() {
            return add(Kind.FORBID_MODEL_OPT_OUT,
                    "forbidModelOptOut()",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }

        /** The application may not opt out of this feature where a model declares it. */
        public Builder forbidModelOptOut(String featureId) {
            return add(Kind.FORBID_MODEL_OPT_OUT,
                    "forbidModelOptOut(" + featureId + ")",
                    Objects.requireNonNull(featureId, "featureId"),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }

        /** The application may not waive any plugin's rule. */
        public Builder forbidWaivers() {
            return add(Kind.FORBID_WAIVERS, "forbidWaivers()", null, null, null, null, null, null, null, null, null);
        }

        /** The application may not waive a rule of this plugin. */
        public Builder forbidWaivers(String pluginId) {
            PluginDescriptor.checkId(pluginId);
            return add(Kind.FORBID_WAIVERS,
                    "forbidWaivers(" + pluginId + ")",
                    pluginId,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }

        /** Records that the provider left something out on purpose, and why. Shown in the report. */
        public Builder exemption(String what, String reason) {
            return add(Kind.EXEMPTION,
                    "exemption: " + what + " (" + reason + ")",
                    Objects.requireNonNull(what, "what"),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    Objects.requireNonNull(reason, "reason"));
        }

        public ServerPolicy build() {
            return new ServerPolicy(id, version, statements);
        }
    }
}
