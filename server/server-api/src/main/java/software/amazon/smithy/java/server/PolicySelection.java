/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import software.amazon.smithy.java.server.plugins.AssemblyReport.PolicyReport;
import software.amazon.smithy.java.server.plugins.PluginEnvironment;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerPolicy;
import software.amazon.smithy.java.server.plugins.ServerPolicy.Kind;
import software.amazon.smithy.java.server.plugins.ServerPolicy.Statement;
import software.amazon.smithy.java.server.plugins.ServerPolicyProvider;
import software.amazon.smithy.java.server.plugins.ServerSetting;
import software.amazon.smithy.java.server.plugins.Slot;

/**
 * Which policy a server runs under. The whole rule is here: <em>a policy governs a server only because the server
 * states its id</em>.
 *
 * <p>The ids stated by the hosted services, the builder and the system property must all be the same id. The ids
 * of the providers that are present must be unique, whether or not any id is stated. With no id stated, no policy
 * is in effect, whatever is present. With an id stated, the provider with that id makes the policy, and no
 * provider with that id is an error. Providers that are not chosen are never called: they are listed as present
 * and not in effect.
 */
final class PolicySelection {

    /** The system property that states a policy id for every server of the process. */
    static final String PROPERTY = "smithy.java.server.policy";

    private PolicySelection() {}

    /** The policy in effect, as the phases of a resolution read it. With no policy, every question has no answer. */
    static final class Policy {
        /** The id of the policy in effect, or null. */
        final String id;
        final List<Statement> statements;
        private final Map<Statement, String> notes = new IdentityHashMap<>();
        private final String stated;
        private final List<String> statedBy;
        private final String version;
        private final String provider;
        private final List<String> notInEffect;

        Policy(
                ServerPolicy policy,
                String stated,
                List<String> statedBy,
                String provider,
                List<String> notInEffect
        ) {
            this.id = policy == null ? null : policy.id();
            this.version = policy == null ? null : policy.version();
            this.statements = policy == null ? List.of() : policy.statements();
            this.stated = stated;
            this.statedBy = statedBy;
            this.provider = provider;
            this.notInEffect = notInEffect;
            // A policy that says two different things about one subject cannot be obeyed.
            Map<String, Statement> single = new LinkedHashMap<>();
            for (var statement : statements) {
                String subject = switch (statement.kind()) {
                    case SETTING_LOCK -> "lock of setting " + statement.setting();
                    case SETTING_DEFAULT -> "default of setting " + statement.setting();
                    case PROVIDER -> "provider of " + statement.feature().id();
                    case PROVIDER_DEFAULT -> "default provider of " + statement.feature().id();
                    case FEATURE_SETTINGS_LOCK -> "lock of the settings of " + statement.subject();
                    case FEATURE_SETTINGS_DEFAULT -> "default settings of " + statement.subject();
                    case SLOT -> "owner of " + statement.slot();
                    case PIN_FIRST -> "first at " + statement.point();
                    case PIN_LAST -> "last at " + statement.point();
                    case BAND -> "band of " + statement.subject() + " at " + statement.point();
                    default -> null;
                };
                if (subject == null) {
                    continue;
                }
                var first = single.putIfAbsent(subject, statement);
                // An end of a point is declared once, by one statement, whatever a second one lists. Elsewhere
                // the same statement made twice is one.
                boolean end = statement.kind() == Kind.PIN_FIRST || statement.kind() == Kind.PIN_LAST;
                if (first != null && (end || !first.text().equals(statement.text()))) {
                    throw new ServerAssemblyException("Cannot build server: policy " + id + " states the "
                            + subject + " twice\n  " + first.text() + "\n  " + statement.text() + "\n  Two "
                            + "statements about one thing have no defined merge. The policy has to be corrected.");
                }
            }
        }

        /** A statement as a message names it. */
        String name(Statement statement) {
            return "policy " + id + ": " + statement.text();
        }

        /** The position of a statement in the policy, from 1. */
        int position(Statement statement) {
            for (int i = 0; i < statements.size(); i++) {
                if (statements.get(i) == statement) {
                    return i + 1;
                }
            }
            throw new IllegalArgumentException(statement.text());
        }

        List<Statement> of(Kind kind) {
            var found = new ArrayList<Statement>();
            for (var statement : statements) {
                if (statement.kind() == kind) {
                    found.add(statement);
                }
            }
            return found;
        }

        private Statement first(Kind kind, Predicate<Statement> matches) {
            for (var statement : statements) {
                if (statement.kind() == kind && matches.test(statement)) {
                    return statement;
                }
            }
            return null;
        }

        Statement providerLock(String featureId) {
            return first(Kind.PROVIDER, s -> s.feature().id().equals(featureId));
        }

        Statement providerDefault(String featureId) {
            return first(Kind.PROVIDER_DEFAULT, s -> s.feature().id().equals(featureId));
        }

        Statement settingLock(ServerSetting<?> setting) {
            return first(Kind.SETTING_LOCK, s -> s.setting() == setting);
        }

        Statement settingDefault(ServerSetting<?> setting) {
            return first(Kind.SETTING_DEFAULT, s -> s.setting() == setting);
        }

        Statement featureLock(String featureId) {
            return first(Kind.FEATURE_SETTINGS_LOCK, s -> s.subject().equals(featureId));
        }

        Statement featureDefault(String featureId) {
            return first(Kind.FEATURE_SETTINGS_DEFAULT, s -> s.subject().equals(featureId));
        }

        Statement slotPin(Slot slot) {
            return first(Kind.SLOT, s -> s.slot().equals(slot));
        }

        Statement forbids(String pluginOrFeatureId) {
            return first(Kind.FORBID, s -> s.subject().equals(pluginOrFeatureId));
        }

        Statement forbidsOptOut(String featureId) {
            return first(Kind.FORBID_MODEL_OPT_OUT, s -> s.subject() == null || s.subject().equals(featureId));
        }

        Statement forbidsWaiver(String pluginId) {
            return first(Kind.FORBID_WAIVERS, s -> s.subject() == null || s.subject().equals(pluginId));
        }

        Statement pin(Kind firstOrLast, Point point) {
            return first(firstOrLast, s -> s.point() == point);
        }

        Statement band(Point point, String contribution) {
            return first(Kind.BAND, s -> s.point() == point && s.subject().equals(contribution));
        }

        /** Whether the policy binds a plugin only if it is available. */
        boolean bindsIfAvailable(String pluginId) {
            return first(Kind.BIND_IF_AVAILABLE, s -> s.subject().equals(pluginId)) != null;
        }

        /** Records what a statement did, for the report. */
        void note(Statement statement, String note) {
            notes.merge(statement, note, (first, second) -> first.contains(second) ? first : first + "; " + second);
        }

        /** Whether some policy is present. */
        boolean anything() {
            return id != null || !notInEffect.isEmpty();
        }

        /** The policies that are present and have no authority. */
        List<String> notInEffect() {
            return notInEffect;
        }

        PolicyReport report() {
            var lines = new ArrayList<String>();
            for (var statement : statements) {
                String note = notes.get(statement);
                lines.add(note == null ? statement.text() : statement.text() + "   " + note);
            }
            return new PolicyReport(stated, statedBy, version, provider, lines, notInEffect);
        }
    }

    /**
     * @param propertyValue the value of the system property, read once for this resolution, or null
     */
    static Policy select(
            Declarations declarations,
            PluginEnvironment environment,
            List<Service> services,
            String propertyValue
    ) {
        // Everything that states an id, in a fixed order: the services as they were added, the builder, the
        // property.
        Map<String, List<String>> stated = new TreeMap<>();
        Set<Service> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (var service : services) {
            if (seen.add(service) && service.policyId() != null) {
                String name =
                        service.schema() == null ? "a service without a schema" : service.schema().id().toString();
                state(stated, service.policyId(), "generated service " + name);
            }
        }
        for (var id : declarations.policies) {
            state(stated, id, "ServerBuilder.policy");
        }
        if (propertyValue != null) {
            state(stated, propertyValue, "-D" + PROPERTY);
        }
        if (stated.size() > 1) {
            var message = new StringBuilder("Cannot build server: " + stated.size() + " different policies are stated");
            for (var entry : stated.entrySet()) {
                message.append("\n  ")
                        .append(entry.getKey())
                        .append("   stated by ")
                        .append(String.join("; ", entry.getValue()));
            }
            message.append("\n  A server runs under one policy. Services generated for different policies are two "
                    + "servers.");
            throw new ServerAssemblyException(message.toString());
        }

        // The ids of the providers that are present are unique, whether or not any id is stated.
        var providers = new ArrayList<>(environment.policyProviders());
        for (var provider : providers) {
            if (provider.id() == null) {
                throw new ServerAssemblyException("Cannot build server: a policy provider has no id\n  "
                        + describe(provider) + "\n  ServerPolicyProvider.id() returned null.");
            }
        }
        providers.sort(Comparator.comparing(ServerPolicyProvider::id).thenComparing(Assembler::typeName));
        Map<String, ServerPolicyProvider> byId = new TreeMap<>();
        for (var provider : providers) {
            var first = byId.putIfAbsent(provider.id(), provider);
            if (first != null) {
                throw new ServerAssemblyException("Cannot build server: 2 policy providers have the id "
                        + provider.id() + "\n  " + describe(first) + "\n  " + describe(provider)
                        + "\n  An id names one policy. Remove one of the two.");
            }
        }
        String where = environment.isExplicit() ? "in the environment" : "on the classpath";
        if (stated.isEmpty()) {
            var present = new ArrayList<String>();
            for (var provider : byId.values()) {
                present.add(provider.id() + "   (" + describe(provider) + ")");
            }
            return new Policy(null, null, List.of(), null, present);
        }
        var only = stated.entrySet().iterator().next();
        String id = only.getKey();
        var statedBy = only.getValue();
        var chosen = byId.get(id);
        if (chosen == null) {
            throw new ServerAssemblyException("Cannot build server: this server runs under policy " + id
                    + ", stated by " + String.join("; ", statedBy) + "; no such policy is " + where + " (present: "
                    + (byId.isEmpty() ? "none" : String.join(", ", byId.keySet())) + ").\n  Add the policy's "
                    + "artifact. A policy that a server states cannot be left out.");
        }
        var hosted = List.copyOf(services);
        ServerPolicy policy = chosen.policy(() -> hosted);
        if (policy == null || !id.equals(policy.id())) {
            throw new ServerAssemblyException("Cannot build server: the provider of policy " + id + " made "
                    + (policy == null ? "no policy" : "policy " + policy.id()) + "\n  " + describe(chosen)
                    + "\n  A provider makes the policy whose id it has.");
        }
        var others = new ArrayList<String>();
        for (var provider : byId.values()) {
            if (provider != chosen) {
                others.add(provider.id() + "   (" + describe(provider) + ")");
            }
        }
        return new Policy(policy,
                id,
                statedBy,
                describe(chosen) + "; "
                        + (environment.isExplicit() ? "explicit environment" : "found on the classpath"),
                others);
    }

    private static void state(Map<String, List<String>> stated, String id, String source) {
        try {
            ServerPolicy.checkId(id == null ? "" : id);
        } catch (IllegalArgumentException e) {
            throw new ServerAssemblyException("Cannot build server: a policy id is malformed\n  '" + id
                    + "'   stated by " + source + "\n  A policy id is lower-case words separated by dots, such as "
                    + "example.standard. There is no way to state that a server has no policy.");
        }
        stated.computeIfAbsent(id, key -> new ArrayList<>()).add(source);
    }

    private static String describe(ServerPolicyProvider provider) {
        return Assembler.typeName(provider) + ", " + Instances.jar(provider);
    }
}
