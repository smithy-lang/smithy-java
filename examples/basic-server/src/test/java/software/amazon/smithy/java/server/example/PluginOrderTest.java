/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.example;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import software.amazon.smithy.java.server.core.InProcessServer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.interceptors.CompletionHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.AssemblyReport;
import software.amazon.smithy.java.server.plugins.Contributions;
import software.amazon.smithy.java.server.plugins.PluginContext;
import software.amazon.smithy.java.server.plugins.PluginDescriptor;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.Rule;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
import software.amazon.smithy.java.server.plugins.Target;

/**
 * How a plugin's order is tested: resolve the server's declarations and read the report. Nothing is started, no
 * socket is opened, and no request is sent.
 */
class PluginOrderTest {

    private static List<String> callWrappers(AssemblyReport report) {
        return report.order(Point.INTERCEPT_CALL).stream().map(AssemblyReport.Placed::id).toList();
    }

    /** The audit plugin's instance for AddBeer, which the model declared: named by the feature and the shape. */
    private static final String AUDIT =
            "example.audit[model:example.features#audit@smithy.example#BeerService:smithy.example#AddBeer]/record";

    @Test
    void timingWrapsTheAuditThatTheModelDeclares() {
        AssemblyReport report = BasicServerExample.server().resolve().report();

        // The application's own wrapper is in the EARLY band, so it is outside both plugins. The audit is
        // placed where its service was added, before the timing plugin, and the timing plugin's rule still
        // puts timing outside it.
        assertEquals(List.of("app/slow-call-warning", "example.timing/measure", AUDIT), callWrappers(report));
        // The report says what decided it, and tells a rule from a tie-break.
        String why = report.whyBefore("example.timing/measure", AUDIT, Point.INTERCEPT_CALL);
        assertTrue(why.startsWith("rule"), why);
    }

    @Test
    void theAuditIsBoundBecauseTheModelDeclaresItAndOnlyForTheOperationThatCarriesTheTrait() {
        AssemblyReport report = BasicServerExample.server().resolve().report();

        AssemblyReport.ModelFeatureReport declared = report.modelFeatures().get(0);
        assertEquals("example.features#audit", declared.feature());
        assertEquals("@smithy.example#audited on operation smithy.example#AddBeer of service smithy.example#BeerService",
                declared.declaration());
        assertEquals(AssemblyReport.ModelFeatureOutcome.BOUND, declared.outcome());
        // The trait's value became the plugin's settings.
        assertEquals("Settings[subject=fridge]", declared.settings());
        // GetBeer does not meet the audit at all.
        assertEquals(1, report.participation(AUDIT).operations().size());
    }

    @Test
    void theApplicationCanTurnOffWhatTheModelDeclares() {
        AssemblyReport report = BasicServerExample.server()
                .disableModelFeature(AuditPlugin.AUDIT)
                .resolve()
                .report();

        assertEquals(List.of("app/slow-call-warning", "example.timing/measure"), callWrappers(report));
        assertEquals(AssemblyReport.ModelFeatureOutcome.OPTED_OUT, report.modelFeatures().get(0).outcome());
    }

    @Test
    void theServiceRunsUnderThePolicyItWasGeneratedFor() {
        AssemblyReport report = BasicServerExample.server().resolve().report();

        // The generated service states the id; the policy with that id is found on the classpath.
        assertEquals("example.standard", report.policy().stated());
        assertEquals(List.of("generated service smithy.example#BeerService"), report.policy().statedBy());
        // The policy requires a plugin the builder never mentions, and pins it last where it changes the response.
        List<AssemblyReport.Placed> transmit = report.order(Point.MODIFY_BEFORE_TRANSMIT);
        assertEquals("example.served-by/header", transmit.get(transmit.size() - 1).id());
        assertEquals("suffix", transmit.get(transmit.size() - 1).partition());
    }

    @Test
    void theApplicationCannotGoAgainstThePolicy() {
        ServerAssemblyException e = assertThrows(ServerAssemblyException.class,
                () -> BasicServerExample.server().disableAuthentication().resolve());
        // The message names the statement of the policy.
        assertTrue(e.getMessage().contains("policy example.standard: lock(authenticationDisabled, false)"),
                e.getMessage());
    }

    @Test
    void theOrderDoesNotDependOnWhichPluginIsAddedFirst() {
        // Added to the builder, the audit plugin is for the whole server, and the model's declaration is
        // superseded.
        AssemblyReport swapped = Server.builder()
                .endpoints(URI.create("http://localhost:8080"))
                .addService(BasicServerExample.implementedAsOneClass())
                .addPlugin(new TimingPlugin())
                .addPlugin(new AuditPlugin())
                .resolve()
                .report();

        assertEquals(List.of("example.timing/measure", "example.audit/record"), callWrappers(swapped));
        assertEquals(AssemblyReport.ModelFeatureOutcome.SUPERSEDED, swapped.modelFeatures().get(0).outcome());
    }

    @Test
    void theAccessLogFeatureIsProvidedByThePluginFoundOnTheClasspath() {
        AssemblyReport report = BasicServerExample.server().resolve().report();

        // Nothing in the builder names AccessLogPlugin: the feature was declared, and its provider was found.
        AssemblyReport.FeatureReport feature = report.features().get(0);
        assertEquals("example.features#accessLog", feature.id());
        assertEquals("example.access-log", feature.provider());
        assertTrue(report.toString().contains("Settings[beersAdded=true] (the application's)"), report.toString());
    }

    @Test
    void theAccessLogIsOpenedWhenTheServerStartsAndClosedWhenItStops() {
        // The report lists what starts and stops with the server.
        assertEquals(List.of("example.access-log/log"), BasicServerExample.server().resolve().report().lifecycleOrder());

        // An in-process server starts the plugins without an engine or a socket, and stops them when closed.
        PrintStream console = System.out;
        ByteArrayOutputStream printed = new ByteArrayOutputStream();
        System.setOut(new PrintStream(printed, true, StandardCharsets.UTF_8));
        try (InProcessServer server = InProcessServer.start(BasicServerExample.server().toConfig())) {
            assertTrue(printed.toString(StandardCharsets.UTF_8).contains("access log opened"));
        } finally {
            System.setOut(console);
        }
        assertTrue(printed.toString(StandardCharsets.UTF_8).endsWith("access log closed" + System.lineSeparator()));
    }

    @Test
    void theSameDeclarationsGiveTheSameDigest() {
        // A test can pin the whole assembly of a server with one string.
        assertEquals(
                BasicServerExample.server().resolve().report().digest(),
                BasicServerExample.server().resolve().report().digest());
    }

    @Test
    void twoPluginsThatEachWantToBeFirstAreRefusedWhenTheServerIsBuilt() {
        var builder = Server.builder()
                .endpoints(URI.create("http://localhost:8080"))
                .addService(BasicServerExample.implementedAsOneClass())
                .addPlugin(new Insists("example.first", "example.second"))
                .addPlugin(new Insists("example.second", "example.first"));

        ServerAssemblyException e = assertThrows(ServerAssemblyException.class, builder::resolve);
        // The message names the contributions and the rules that cannot both hold.
        assertTrue(e.getMessage().contains("example.first") && e.getMessage().contains("example.second"),
                e.getMessage());
    }

    /** A plugin whose interceptor must run before another plugin's. Two of them, pointed at each other, cycle. */
    private record Insists(String id, String other) implements ServerPlugin {
        @Override
        public PluginDescriptor descriptor() {
            return PluginDescriptor.builder(id).build();
        }

        @Override
        public void assemble(PluginContext context, Contributions out) {
            out.interceptor("end", new ServerInterceptor() {
                @Override
                public void readAfterExecution(CompletionHook hook) {}
            }).at(Point.READ_AFTER_EXECUTION, Rule.before(Target.plugin(other)));
        }
    }
}
