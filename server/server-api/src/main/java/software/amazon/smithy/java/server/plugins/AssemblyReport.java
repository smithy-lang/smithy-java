/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.List;

/**
 * What resolving a server decided, and why: the plugins, the order of the interceptors at each point with the
 * reason each one follows its predecessor, the requests each interceptor takes part in, and what became of every
 * declared rule. It tells a forced order (a band or a rule) from a tie-break, and never presents a tie-break as
 * a rule.
 */
public interface AssemblyReport {

    /**
     * An active plugin, or one registration made by hand (plugin {@code app}).
     *
     * @param id the plugin's id
     * @param instance the instance's name; empty for the plugin's server-wide instance
     * @param origins everything that activated it: builder calls with their positions, and plugins that require it
     * @param implementation the class of the plugin, or of the interceptor registered by hand
     * @param contributions the full ids of the interceptors it contributed, in the order it declared them
     * @param others what else it contributed, each as its full id and its kind: offers, sinks, lifecycles
     */
    record PluginReport(
            String id,
            String instance,
            List<String> origins,
            String implementation,
            List<String> contributions,
            List<String> others) {
        public PluginReport {
            origins = List.copyOf(origins);
            contributions = List.copyOf(contributions);
            others = List.copyOf(others);
        }
    }

    /**
     * A feature that is declared, and the plugin that provides it.
     *
     * @param id the feature's id
     * @param provider the id of the plugin that provides it
     * @param why why that plugin: the application's choice, or the only one that provides it
     * @param instances the instances it is declared for, each with its settings
     */
    record FeatureReport(String id, String provider, String why, List<String> instances) {
        public FeatureReport {
            instances = List.copyOf(instances);
        }
    }

    /**
     * The policy a server runs under.
     *
     * @param stated the id the server states, or null if it states none
     * @param statedBy everything that stated it: hosted services, the builder, the system property
     * @param version the version of the policy in effect; null if none is
     * @param provider the class of the provider of the policy in effect, with where it came from; null if none is
     * @param statements each statement of the policy in effect, with what it did
     * @param notInEffect the policies that are present and have no authority over this server
     */
    record PolicyReport(
            String stated,
            List<String> statedBy,
            String version,
            String provider,
            List<String> statements,
            List<String> notInEffect) {
        public PolicyReport {
            statedBy = List.copyOf(statedBy);
            statements = List.copyOf(statements);
            notInEffect = List.copyOf(notInEffect);
        }
    }

    /** What became of a feature that a model declares. */
    enum ModelFeatureOutcome {
        /** It is declared for an instance of the feature's provider. */
        BOUND,
        /** Another declaration of the same feature stands for it. */
        SUPERSEDED,
        /** The application turned it off with {@code disableModelFeature}. */
        OPTED_OUT,
        /** It applies to no operation the service hosts. */
        INEFFECTIVE
    }

    /**
     * A feature that a hosted service's model declares, and what became of it.
     *
     * @param feature the feature's id
     * @param declaration the trait and the shape that carries it, with its service
     * @param outcome what became of it
     * @param detail the instance it is bound to; or what superseded it; or the call that opted it out
     * @param settings the settings made from the trait's value, as text; null if they were not made
     */
    record ModelFeatureReport(
            String feature,
            String declaration,
            ModelFeatureOutcome outcome,
            String detail,
            String settings) {}

    /**
     * Who owns a slot.
     *
     * @param slot the slot, as it is written in code
     * @param owner the id of the owning contribution, or null if nobody offered
     * @param why why it is the owner
     * @param dropped the optional offers that lost
     */
    record SlotReport(String slot, String owner, String why, List<String> dropped) {
        public SlotReport {
            dropped = List.copyOf(dropped);
        }
    }

    /**
     * The value of a setting.
     *
     * @param value the value as text
     * @param why where it came from: the application, a plugin's default, or the server's default
     */
    record SettingReport(String name, String value, String why) {}

    /**
     * The engine.
     *
     * @param name the engine's name, or null if none was found
     * @param implementation the provider's class, or null
     * @param why why this one
     */
    record EngineReport(String name, String implementation, String why) {}

    /**
     * One interceptor in the order of a point.
     *
     * @param id the contribution's full id
     * @param band its band at this point; null for one the policy pinned first or last
     * @param partition where it is at this point: {@code prefix}, a band's name, or {@code suffix}
     * @param origin the builder call that brought it, with its position among the declarations
     * @param participation the requests it takes part in
     * @param why why it comes after the entry before it: a band, a rule or a tie-break; null for the first
     */
    record Placed(String id, Band band, String partition, String origin, Participation participation, String why) {}

    /** What became of a declared rule. */
    enum RuleOutcome {
        /** It orders something at one point at least, or the bands already imply all of it. */
        APPLIED,
        /** It had nothing to order, and was tolerant of that or its own interceptor takes part nowhere. */
        DROPPED,
        /** The application removed it with {@code waiveRule}. */
        WAIVED
    }

    /**
     * A declared rule and what became of it.
     *
     * @param id the rule's id
     * @param outcome what became of it
     * @param detail why it was dropped, or the waiver's reason; null for an applied rule
     * @param points for an applied rule, the points it applies at
     */
    record RuleReport(String id, RuleOutcome outcome, String detail, List<RuleAtPoint> points) {
        public RuleReport {
            points = List.copyOf(points);
        }
    }

    /**
     * A rule at one point.
     *
     * @param point the point
     * @param targets the contributions it orders its own against there
     * @param impliedByBands those of the targets that the bands order the same way already
     */
    record RuleAtPoint(Point point, List<String> targets, List<String> impliedByBands) {
        public RuleAtPoint {
            targets = List.copyOf(targets);
            impliedByBands = List.copyOf(impliedByBands);
        }
    }

    /** The policy the server runs under, and the policies that are present without authority. */
    PolicyReport policy();

    /** The active plugins and the registrations made by hand, in the order that breaks ties. */
    List<PluginReport> plugins();

    /** Every declared feature, by id. */
    List<FeatureReport> features();

    /** Every feature a hosted service's model declares, in the order of the services. */
    List<ModelFeatureReport> modelFeatures();

    /** Every slot that has an owner or an offer. */
    List<SlotReport> slots();

    /** The metrics sinks in the order they are handed a record, each as its id and where it came from. */
    List<String> metricsSinks();

    /**
     * The metric keys that have a fixed place in every request's record, each as its kind, its name and, for a
     * count or a level, its unit: {@code count ItemsOrdered in ONE}.
     */
    List<String> metricKeys();

    /** The protocols enabled on every service besides those its model names. */
    List<String> additionalProtocols();

    /** The paths that answer a load balancer. They are served without authentication. */
    List<String> healthChecks();

    /** Every setting with its value and where the value came from. */
    List<SettingReport> settings();

    /** The engine that {@code build()} uses. */
    EngineReport engine();

    /** The full ids of the lifecycles in the order they start. They stop in the reverse. */
    List<String> lifecycleOrder();

    /** The interceptors at a point in the order they run, for the whole server. */
    List<Placed> order(Point point);

    /**
     * The requests a contribution takes part in.
     *
     * @throws IllegalArgumentException if there is no such contribution
     */
    Participation participation(String contribution);

    /** The contributions that take part in no request, each with the reason. They are in no order. */
    List<String> ineffective();

    /** Every declared rule, by id. */
    List<RuleReport> rules();

    /**
     * Why {@code a} runs before {@code b} at a point: the bands, the rules on a path from one to the other, or
     * {@code tie-break: declared 2nd and 5th}. If {@code b} runs first, it says so and why.
     *
     * @throws IllegalArgumentException if one of them does not take part at the point
     */
    String whyBefore(String a, String b, Point point);

    /** A digest of every decision: equal inputs give an equal digest, on any machine. */
    String digest();

    /** All of the above as text. */
    @Override
    String toString();
}
