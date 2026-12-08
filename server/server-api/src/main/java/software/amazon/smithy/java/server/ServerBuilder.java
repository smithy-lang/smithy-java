/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import software.amazon.smithy.java.metrics.MetricKey;
import software.amazon.smithy.java.metrics.MetricsSink;
import software.amazon.smithy.java.metrics.MetricsWriterFactory;
import software.amazon.smithy.java.server.auth.Authenticator;
import software.amazon.smithy.java.server.auth.Authorizer;
import software.amazon.smithy.java.server.interceptors.InterceptorScope;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.AssemblyReport;
import software.amazon.smithy.java.server.plugins.Feature;
import software.amazon.smithy.java.server.plugins.InterceptorBinding;
import software.amazon.smithy.java.server.plugins.OperationScope;
import software.amazon.smithy.java.server.plugins.PluginEnvironment;
import software.amazon.smithy.java.server.plugins.ResolvedServer;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
import software.amazon.smithy.java.server.plugins.ServerSetting;
import software.amazon.smithy.java.server.plugins.Slot;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Builds a {@link Server}.
 *
 * <p>Size limits and the idle timeout are on by default. A service whose operations use an auth scheme needs an
 * {@link Authenticator} for it, or an explicit {@link #disableAuthentication()}.
 */
public final class ServerBuilder {

    private static final Pattern CONTRIBUTION_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    private final List<Service> services = new ArrayList<>();
    /** Everything that was declared, as the resolver reads it. */
    private final Declarations declared = new Declarations();
    private final List<InetSocketAddress> listeners = new ArrayList<>();
    private SSLContext tls;
    private boolean httpsEndpoint;

    ServerBuilder() {}

    public ServerBuilder addService(Service service) {
        declared.services.add(Objects.requireNonNull(service, "service"));
        declared.servicePositions.add(++declared.count);
        return this;
    }

    /**
     * Adds interceptors that apply to every operation. At every hook they run in the order they were added,
     * unless a placement says otherwise.
     */
    public ServerBuilder interceptors(ServerInterceptor... interceptors) {
        for (var interceptor : interceptors) {
            addInterceptor(interceptor);
        }
        return this;
    }

    public ServerBuilder addInterceptor(ServerInterceptor interceptor) {
        return addInterceptor(null, interceptor, new BindingImpl());
    }

    /**
     * Adds an interceptor that applies only to the operations its scope selects. See {@link InterceptorScope} for
     * what a scope leaves out.
     */
    public ServerBuilder addInterceptor(ServerInterceptor interceptor, InterceptorScope scope) {
        return addInterceptor(interceptor, Objects.requireNonNull(scope, "scope").toOperationScope());
    }

    /**
     * Adds an interceptor that applies only to the operations its scope selects, which may depend on the service
     * that hosts them. See {@link OperationScope} for what a scope leaves out.
     */
    public ServerBuilder addInterceptor(ServerInterceptor interceptor, OperationScope scope) {
        var binding = new BindingImpl();
        binding.scope(scope);
        return addInterceptor(null, interceptor, binding);
    }

    /**
     * Adds a plugin: everything it contributes, placed where the plugin says. Where the plugin says nothing, its
     * contributions are ordered among the interceptors and the other plugins by the position of this call.
     *
     * <p>A plugin is added once; two plugins with one id fail when the server is built.
     */
    public ServerBuilder addPlugin(ServerPlugin plugin) {
        declared.plugins.add(new Assembler.PluginDecl(++declared.count, Objects.requireNonNull(plugin, "plugin")));
        return this;
    }

    /**
     * States the id of the policy this server runs under. The policy with that id must be present, or the server
     * does not build. A hosted service that was generated for a policy, and the system property
     * {@code smithy.java.server.policy}, state an id too; every id stated must be the same one. Nothing states
     * that a server has no policy, and nothing on the builder removes a policy or what it requires.
     */
    public ServerBuilder policy(String policyId) {
        declared.policies.add(Objects.requireNonNull(policyId, "policyId"));
        return this;
    }

    /**
     * Declares a feature for the whole server, with the feature's default settings. The one plugin that provides
     * the feature is found among the plugins on the classpath and those added to the builder, and is activated;
     * none, or several with no {@link #provider} to choose, fails when the server is built. A plugin on the
     * classpath that nothing declares, adds or requires stays inactive.
     */
    public ServerBuilder enable(Feature<?> feature) {
        declared.enables.add(new Declarations.Enable(++declared.count,
                null,
                Objects.requireNonNull(feature, "feature"),
                null,
                null));
        return this;
    }

    /**
     * Declares a feature for the whole server, with settings. A feature is enabled for the whole server once.
     */
    public <S> ServerBuilder enable(Feature<S> feature, S settings) {
        declared.enables.add(new Declarations.Enable(++declared.count,
                null,
                Objects.requireNonNull(feature, "feature"),
                feature.settingsType().cast(Objects.requireNonNull(settings, "settings")),
                null));
        return this;
    }

    /**
     * Declares a feature for some operations: a named instance of the plugin that provides it, with its own
     * settings. Everything the instance contributes is inside the scope. A feature can be declared this way any
     * number of times, each under a name of its own.
     *
     * @param name the instance's name: letters, digits, {@code .}, {@code _}, {@code -}
     */
    public <S> ServerBuilder enable(String name, Feature<S> feature, S settings, OperationScope scope) {
        Objects.requireNonNull(name, "name");
        if (!CONTRIBUTION_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("An instance's name is made of letters, digits, '.', '_' and '-' "
                    + "and starts with a letter or a digit: '" + name + "'");
        }
        declared.enables.add(new Declarations.Enable(++declared.count,
                name,
                Objects.requireNonNull(feature, "feature"),
                feature.settingsType().cast(Objects.requireNonNull(settings, "settings")),
                Objects.requireNonNull(scope, "scope")));
        return this;
    }

    /**
     * Turns off a feature that the models of the hosted services declare: their declarations of it create
     * nothing. An opt-out that matches no declaration fails when the server is built, so that a stale one does
     * not linger. It removes the models' declarations and nothing else.
     */
    public ServerBuilder disableModelFeature(Feature<?> feature) {
        return disableModelFeature(feature.id());
    }

    /** As {@link #disableModelFeature(Feature)}, by the feature's id, for when no plugin that knows it is present. */
    public ServerBuilder disableModelFeature(String featureId) {
        declared.disables.add(new Declarations.Disable(++declared.count,
                Objects.requireNonNull(featureId, "featureId"),
                null));
        return this;
    }

    /** As {@link #disableModelFeature(Feature)}, for the declarations of one hosted service. */
    public ServerBuilder disableModelFeature(Feature<?> feature, ShapeId service) {
        return disableModelFeature(feature.id(), service);
    }

    /** As {@link #disableModelFeature(String)}, for the declarations of one hosted service. */
    public ServerBuilder disableModelFeature(String featureId, ShapeId service) {
        declared.disables.add(new Declarations.Disable(++declared.count,
                Objects.requireNonNull(featureId, "featureId"),
                Objects.requireNonNull(service, "service")));
        return this;
    }

    /**
     * Chooses the plugin that provides a feature, by the plugin's id: needed only when several available plugins
     * provide it. The plugin must be available and provide the feature.
     */
    public ServerBuilder provider(Feature<?> feature, String pluginId) {
        Objects.requireNonNull(feature, "feature");
        Objects.requireNonNull(pluginId, "pluginId");
        var choice = new Declarations.ProviderChoice(++declared.providerCalls, feature.id(), pluginId);
        var first = declared.providers.putIfAbsent(feature.id(), choice);
        if (first != null && !first.pluginId().equals(pluginId)) {
            throw new IllegalArgumentException("Two providers were chosen for feature " + feature.id() + ": "
                    + first.pluginId() + " and " + pluginId);
        }
        return this;
    }

    /**
     * Chooses the owner of a {@link Slot} among the offers of plugins, by the offer's contribution id, when
     * several plugins offer and none is the only one: {@code select(Slot.AUTHORIZER, "example.rbac/authorizer")}.
     * The offers that lose are dropped if they are optional, and fail the build if they are not. A selection that
     * names no offer for the slot fails the build.
     */
    public ServerBuilder select(Slot slot, String contributionId) {
        declared.selects.add(new Declarations.Select(declared.selects.size() + 1,
                Objects.requireNonNull(slot, "slot"),
                Objects.requireNonNull(contributionId, "contributionId")));
        return this;
    }

    /**
     * Removes one ordering rule that a plugin or a placement declared, by the rule's id, as the report prints it:
     * for when two libraries ship rules that contradict each other. It removes that rule and nothing else. The
     * id holds the rule's whole definition, so a waiver does not match a rule that has changed, and a waiver that
     * matches no declared rule fails when the server is built. The report shows the waiver with its reason.
     */
    public ServerBuilder waiveRule(String ruleId, String reason) {
        declared.waivers.add(new Assembler.Waiver(declared.waivers.size() + 1,
                Objects.requireNonNull(ruleId, "ruleId"),
                Objects.requireNonNull(reason, "reason")));
        return this;
    }

    /**
     * Adds an interceptor under a name, with a placement: the operations it runs for, and its band and its rules
     * at the points it takes part in.
     *
     * <pre>{@code
     * Server.builder()
     *         .addInterceptor("report", new Report(), b -> b.at(Point.READ_AFTER_EXECUTION, Band.LATE))
     *         .addInterceptor("admin", new AdminAudit(), b -> b.scope(OperationScope.service(ADMIN)).alsoUnrouted())
     *         .addInterceptor("digest", new Digest(), b -> b.afterIfPresent(Target.plugin("example.compression")))
     * }</pre>
     *
     * <p>The interceptor is the contribution {@code app/<name>}, which a rule can name as its target. Without a
     * placement, interceptors and plugins run at every hook in the order they were added to the builder.
     *
     * @param name a name no other interceptor of this server has: letters, digits, {@code .}, {@code _}, {@code -}
     */
    public ServerBuilder addInterceptor(
            String name,
            ServerInterceptor interceptor,
            Consumer<InterceptorBinding> placement
    ) {
        Objects.requireNonNull(name, "name");
        if (!CONTRIBUTION_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("An interceptor's name is made of letters, digits, '.', '_' and '-' "
                    + "and starts with a letter or a digit: '" + name + "'");
        }
        var binding = new BindingImpl();
        Objects.requireNonNull(placement, "placement").accept(binding);
        return addInterceptor(name, interceptor, binding);
    }

    private ServerBuilder addInterceptor(String name, ServerInterceptor interceptor, BindingImpl binding) {
        Objects.requireNonNull(interceptor, "interceptor");
        int position = ++declared.count;
        declared.hands.add(new Assembler.Hand(position,
                name,
                "ServerBuilder.addInterceptor (declaration " + position + ")",
                interceptor,
                binding.close()));
        return this;
    }

    /**
     * Adds a sink for metrics. Every request then has a {@link software.amazon.smithy.java.metrics.MetricsRecord},
     * reachable through {@link RequestContext#metrics()}, which the server and the application write to and which
     * is handed to each sink when the request has ended and every child the application made of it with
     * {@code newChild()} has been closed (see {@link #metricsChildGrace}). Records the application starts with
     * {@code newUnitOfWork()} go to the same sinks. Access logs, metrics and tracing are built on this.
     *
     * <p>Without a sink, and without a {@link #metricsFactory metrics factory}, nothing is measured or recorded.
     */
    public ServerBuilder addMetricsSink(MetricsSink sink) {
        Objects.requireNonNull(sink, "sink");
        declared.metricsSinks.add(new Assembler.Offer<>(++declared.count, "addMetricsSink", sink));
        return this;
    }

    /**
     * Names keys of the application's own metrics, the ones its handlers and interceptors write for most requests,
     * so that each has a place of its own in every request's record, as the server's own metrics have. Writing
     * one is then a store, by key or by name, and the record does not grow to hold it.
     *
     * <pre>{@code
     * static final CountKey ITEMS = CountKey.of("ItemsOrdered");
     * static final TimeKey INVENTORY = TimeKey.of("InventoryTime");
     *
     * Server.builder().addMetricsSink(sink).addMetricKeys(ITEMS, INVENTORY)
     * }</pre>
     *
     * <p>This is only for speed: a key that is not named here works the same way. Each key named costs a few bytes
     * in every request's record, whether the request writes it or not, so name the ones that are usually written.
     * Naming a key twice, or one of the server's own, changes nothing. Without a metrics sink this does nothing.
     */
    public ServerBuilder addMetricKeys(MetricKey... keys) {
        for (MetricKey key : keys) {
            declared.metricKeys.add(Objects.requireNonNull(key, "key"));
        }
        return this;
    }

    /**
     * Makes each request's metrics go where the factory sends them, in place of a
     * {@link software.amazon.smithy.java.metrics.MetricsRecord} handed to sinks: the server opens a unit of work
     * with the factory when a request starts, the application writes to it through
     * {@link RequestContext#metrics()} as the request runs, the server adds its own entries when the request is
     * over, and then closes it (once every child the application made of it has been closed, or the grace period
     * of {@link #metricsChildGrace} is over). This is how a service whose metrics are another library's makes the request's
     * unit of work that library's own object, with nothing kept in between.
     *
     * <pre>{@code
     * Server.builder()
     *         .addService(service)
     *         .metricsFactory(() -> new LibraryWriter(library.newUnitOfWork()))
     *         .build();
     * }</pre>
     *
     * <p>The server stands between the application and the factory's writer. Whatever the writer is, the
     * application may write from any thread, cannot end the request's unit of work, and has late writes dropped;
     * the writer is never called from two threads at once or after its {@code close()}, which the server calls
     * exactly once whatever happens to the request; and a factory or a writer that fails is logged and costs
     * the request nothing but its metrics. See
     * {@link software.amazon.smithy.java.metrics.MetricsWriterFactory}. What the server writes is in
     * {@link ServerMetrics}.
     *
     * <p>A server has sinks or a factory: {@link #addMetricsSink} together with this is refused when the server
     * is built. Keys named with {@link #addMetricKeys} mean nothing to a factory.
     *
     * <p>A server has one metrics factory. Giving the same one again changes nothing; a second, different one
     * fails when the server is built.
     */
    public ServerBuilder metricsFactory(MetricsWriterFactory factory) {
        Objects.requireNonNull(factory, "factory");
        declared.metricsFactories.add(new Assembler.Offer<>(++declared.count, "metricsFactory", factory));
        return this;
    }

    /**
     * How long a request's metrics wait for a child that the application made with
     * {@link software.amazon.smithy.java.metrics.MetricsWriter#newChild()} and has not closed, once the request
     * has ended. A request's metrics are reported when the request has ended and every child has been closed. If
     * a child is open when the server closes the request's unit, a deadline is set this long from then. If
     * the deadline comes before the last child is closed, they are reported anyway, and say that they are
     * incomplete:
     * a record with {@link software.amazon.smithy.java.metrics.MetricsRecord#isComplete()} false, a factory's
     * unit of work with the property {@link ServerMetrics#INCOMPLETE}. The default is five seconds; zero is not
     * to wait.
     *
     * @throws IllegalArgumentException if the duration is negative
     */
    public ServerBuilder metricsChildGrace(Duration grace) {
        declared.settings.put(ServerSetting.METRICS_CHILD_GRACE,
                ServerSetting.METRICS_CHILD_GRACE.cast(Objects.requireNonNull(grace, "grace")));
        return this;
    }

    /**
     * Adds the authenticator of an auth scheme. A scheme has one authenticator: giving the same one again changes
     * nothing, and a second, different one for the same scheme fails when the server is built.
     */
    public ServerBuilder addAuthenticator(Authenticator authenticator) {
        Objects.requireNonNull(authenticator, "authenticator");
        declared.authenticators.add(new Assembler.Offer<>(++declared.count, "addAuthenticator", authenticator));
        return this;
    }

    /**
     * Lets operations run without authentication even when the model gives them auth schemes. Without this,
     * {@link #build} fails if an operation requires a scheme that has no authenticator.
     */
    public ServerBuilder disableAuthentication() {
        declared.settings.put(ServerSetting.AUTHENTICATION_DISABLED, true);
        return this;
    }

    /**
     * Sets the authorizer. A server has one: giving the same one again changes nothing, and a second, different
     * one fails when the server is built. {@code null} means none, and cannot take back one that was given.
     */
    public ServerBuilder authorizer(Authorizer authorizer) {
        declared.authorizers.add(new Assembler.Offer<>(++declared.count, "authorizer", authorizer));
        return this;
    }

    /**
     * Enables protocols on every service in addition to the ones its protocol traits name. A protocol
     * implementation on the classpath is never enabled just by being there.
     */
    public ServerBuilder additionalProtocols(ShapeId... protocols) {
        declared.additionalProtocols.addAll(List.of(protocols));
        return this;
    }

    /** Listens on the given port on all interfaces. Port 0 picks a free port. */
    public ServerBuilder listen(int port) {
        return listen(new InetSocketAddress(port));
    }

    public ServerBuilder listen(InetSocketAddress address) {
        listeners.add(Objects.requireNonNull(address, "address"));
        return this;
    }

    /** Listens on the host and port of each URI. An {@code https} URI also needs {@link #tls}. */
    public ServerBuilder endpoints(URI... endpoints) {
        for (var endpoint : endpoints) {
            boolean https = "https".equalsIgnoreCase(endpoint.getScheme());
            if (endpoint.getScheme() != null && !https && !"http".equalsIgnoreCase(endpoint.getScheme())) {
                throw new IllegalArgumentException("Unsupported endpoint scheme: " + endpoint);
            }
            httpsEndpoint |= https;
            int port = endpoint.getPort() < 0 ? (https ? 443 : 80) : endpoint.getPort();
            listeners.add(endpoint.getHost() == null
                    ? new InetSocketAddress(port)
                    : new InetSocketAddress(endpoint.getHost(), port));
        }
        return this;
    }

    public ServerBuilder maxRequestBodyBytes(long maxRequestBodyBytes) {
        declared.settings.put(ServerSetting.MAX_REQUEST_BODY_BYTES,
                positive(maxRequestBodyBytes, "maxRequestBodyBytes"));
        return this;
    }

    public ServerBuilder maxHeaderBytes(int maxHeaderBytes) {
        declared.settings.put(ServerSetting.MAX_HEADER_BYTES, (int) positive(maxHeaderBytes, "maxHeaderBytes"));
        return this;
    }

    public ServerBuilder idleTimeout(Duration idleTimeout) {
        declared.settings.put(ServerSetting.IDLE_TIMEOUT, Objects.requireNonNull(idleTimeout, "idleTimeout"));
        return this;
    }

    public ServerBuilder headerReadTimeout(Duration headerReadTimeout) {
        declared.settings.put(ServerSetting.HEADER_READ_TIMEOUT,
                Objects.requireNonNull(headerReadTimeout, "headerReadTimeout"));
        return this;
    }

    /** Gives every request a deadline, visible through {@link RequestContext#remainingTime()}. */
    public ServerBuilder requestTimeout(Duration requestTimeout) {
        // Null is the application's explicit choice of no deadline, and stands above a plugin's or a policy's
        // default like any other value it gives.
        declared.settings.put(ServerSetting.REQUEST_TIMEOUT, requestTimeout);
        return this;
    }

    public ServerBuilder maxConnections(int maxConnections) {
        declared.settings.put(ServerSetting.MAX_CONNECTIONS, (int) positive(maxConnections, "maxConnections"));
        return this;
    }

    /** Rejects requests as throttled when this many are already in flight. 0, the default, means no limit. */
    public ServerBuilder maxConcurrentRequests(int maxConcurrentRequests) {
        if (maxConcurrentRequests < 0) {
            throw new IllegalArgumentException("maxConcurrentRequests must not be negative");
        }
        declared.settings.put(ServerSetting.MAX_CONCURRENT_REQUESTS, maxConcurrentRequests);
        return this;
    }

    public ServerBuilder shutdownGracePeriod(Duration shutdownGracePeriod) {
        declared.settings.put(ServerSetting.SHUTDOWN_GRACE_PERIOD,
                Objects.requireNonNull(shutdownGracePeriod, "shutdownGracePeriod"));
        return this;
    }

    /**
     * Serves TLS on every listener, with certificates and keys from the given context. The built-in engine offers
     * HTTP/2 and HTTP/1.1 through ALPN. To reload certificates without restarting, give the context a key manager
     * that does.
     */
    public ServerBuilder tls(SSLContext tls) {
        this.tls = Objects.requireNonNull(tls, "tls");
        return this;
    }

    /** Selects the engine by name. By default the highest-priority engine on the classpath is used. */
    public ServerBuilder engine(String name) {
        declared.settings.put(ServerSetting.ENGINE, Objects.requireNonNull(name, "name"));
        declared.engineProvider = null;
        return this;
    }

    /** Uses the given engine instead of discovering one. */
    public ServerBuilder engine(ServerProvider provider) {
        declared.engineProvider = Objects.requireNonNull(provider, "provider");
        // A supplied engine counts under its name.
        declared.settings.put(ServerSetting.ENGINE, provider.name());
        return this;
    }

    /**
     * Resolves everything that was declared into one server, without creating it: the configuration, and a
     * {@linkplain AssemblyReport report} of what was bound, in what order at each point, and why. Nothing is
     * acquired, so this can be called for the report alone, and again for another server.
     *
     * @throws ServerAssemblyException if what was registered cannot be assembled into one server
     */
    public ResolvedServer resolve() {
        return resolve(PluginEnvironment.discovered(), true);
    }

    /**
     * As {@link #resolve()}, with the plugins of an explicit environment in place of those discovered on the
     * classpath: for tests, and for embedders. The report says that the environment was explicit.
     *
     * @throws ServerAssemblyException if what was registered cannot be assembled into one server
     */
    public ResolvedServer resolve(PluginEnvironment environment) {
        return resolve(Objects.requireNonNull(environment, "environment"), true);
    }

    private ResolvedServer resolve(PluginEnvironment environment, boolean needsEngine) {
        if (declared.services.isEmpty()) {
            throw new IllegalStateException("At least one service is required");
        }
        if (httpsEndpoint && tls == null) {
            throw new IllegalStateException("An https endpoint needs a TLS context: call tls(SSLContext)");
        }
        var listen = listeners.isEmpty()
                ? List.of(new InetSocketAddress(InetAddress.getLoopbackAddress(), 8080))
                : List.copyOf(listeners);
        // The resolution reads a copy: what is declared afterwards is another resolution's.
        var assembly = Assembler.resolve(declared.copy(), environment);
        var settings = assembly.settings();
        var slots = assembly.slots();
        var config = new ServerConfig(
                assembly.hosted(),
                assembly.order(),
                slots.sinks,
                slots.metricKeys,
                slots.metricsFactory,
                settings.get(ServerSetting.METRICS_CHILD_GRACE),
                slots.authenticators,
                settings.get(ServerSetting.AUTHENTICATION_DISABLED),
                slots.authorizer,
                slots.protocols,
                listen,
                settings.get(ServerSetting.MAX_REQUEST_BODY_BYTES),
                settings.get(ServerSetting.MAX_HEADER_BYTES),
                settings.get(ServerSetting.IDLE_TIMEOUT),
                settings.get(ServerSetting.HEADER_READ_TIMEOUT),
                settings.get(ServerSetting.REQUEST_TIMEOUT),
                settings.get(ServerSetting.MAX_CONNECTIONS),
                settings.get(ServerSetting.MAX_CONCURRENT_REQUESTS),
                settings.get(ServerSetting.SHUTDOWN_GRACE_PERIOD),
                tls,
                assembly.lifecycles(),
                assembly.report());
        var engine = assembly.engine();
        if (needsEngine && engine.provider() == null) {
            throw new ServerAssemblyException("Cannot build server: " + engine.missing());
        }
        return new ResolvedServer() {
            @Override
            public AssemblyReport report() {
                return assembly.report();
            }

            @Override
            public ServerConfig config() {
                return config;
            }

            @Override
            public Server build() {
                // The engine is the one that was resolved and reported: nothing is discovered again.
                return engine.provider().create(config);
            }
        };
    }

    /**
     * The configuration, for an engine or an in-process pipeline that is created without {@link #build}. It is
     * what {@link #resolve()} gives, except that it does not need an engine on the classpath: nothing made from
     * it uses one.
     *
     * @throws ServerAssemblyException if what was registered cannot be assembled into one server
     */
    public ServerConfig toConfig() {
        return resolve(PluginEnvironment.discovered(), false).config();
    }

    /**
     * Builds the server.
     *
     * @throws ServerAssemblyException if what was registered cannot be assembled into one server
     */
    public Server build() {
        return resolve().build();
    }

    private static long positive(long value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }
}
