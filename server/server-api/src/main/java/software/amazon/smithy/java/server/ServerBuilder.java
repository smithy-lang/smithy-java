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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.Set;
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
import software.amazon.smithy.java.server.plugins.InterceptorBinding;
import software.amazon.smithy.java.server.plugins.OperationScope;
import software.amazon.smithy.java.server.plugins.ResolvedServer;
import software.amazon.smithy.java.server.plugins.ServerAssemblyException;
import software.amazon.smithy.java.server.plugins.ServerPlugin;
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
    /** How many declarations the builder has taken: the position of the last one, from 1. */
    private int declarations;
    private final List<Assembler.Hand> interceptors = new ArrayList<>();
    private final List<Assembler.PluginDecl> plugins = new ArrayList<>();
    private final List<Assembler.Waiver> waivers = new ArrayList<>();
    private final List<MetricsSink> metricsSinks = new ArrayList<>();
    private final List<Assembler.Offer<MetricsWriterFactory>> metricsFactories = new ArrayList<>();
    private final List<MetricKey> metricKeys = new ArrayList<>();
    private final List<Assembler.Offer<Authenticator>> authenticators = new ArrayList<>();
    private boolean authenticationDisabled;
    private final List<Assembler.Offer<Authorizer>> authorizers = new ArrayList<>();
    private final Set<ShapeId> additionalProtocols = new LinkedHashSet<>();
    private final List<InetSocketAddress> listeners = new ArrayList<>();
    private long maxRequestBodyBytes = 8L * 1024 * 1024;
    private int maxHeaderBytes = 16 * 1024;
    private Duration idleTimeout = Duration.ofSeconds(60);
    private Duration headerReadTimeout = Duration.ofSeconds(30);
    private Duration requestTimeout;
    private int maxConnections = 100_000;
    private int maxConcurrentRequests;
    private Duration shutdownGracePeriod = Duration.ofSeconds(10);
    private SSLContext tls;
    private boolean httpsEndpoint;
    private String engine;
    private ServerProvider provider;

    ServerBuilder() {}

    public ServerBuilder addService(Service service) {
        services.add(Objects.requireNonNull(service, "service"));
        declarations++;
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
        plugins.add(new Assembler.PluginDecl(++declarations, Objects.requireNonNull(plugin, "plugin")));
        return this;
    }

    /**
     * Removes one ordering rule that a plugin or a placement declared, by the rule's id, as the report prints it:
     * for when two libraries ship rules that contradict each other. It removes that rule and nothing else. The
     * id holds the rule's whole definition, so a waiver does not match a rule that has changed, and a waiver that
     * matches no declared rule fails when the server is built. The report shows the waiver with its reason.
     */
    public ServerBuilder waiveRule(String ruleId, String reason) {
        waivers.add(new Assembler.Waiver(waivers.size() + 1,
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
        int position = ++declarations;
        interceptors.add(new Assembler.Hand(position,
                name,
                "ServerBuilder.addInterceptor (declaration " + position + ")",
                interceptor,
                binding.close()));
        return this;
    }

    /**
     * Adds a sink for metrics. Every request then has a {@link software.amazon.smithy.java.metrics.MetricsRecord},
     * reachable through {@link RequestContext#metrics()}, which the server and the application write to and which
     * is handed to each sink when the request ends. Records the application makes with {@code newChild()} go to
     * the same sinks. Access logs, metrics and tracing are built on this.
     *
     * <p>Without a sink, and without a {@link #metricsFactory metrics factory}, nothing is measured or recorded.
     */
    public ServerBuilder addMetricsSink(MetricsSink sink) {
        metricsSinks.add(Objects.requireNonNull(sink, "sink"));
        declarations++;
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
            metricKeys.add(Objects.requireNonNull(key, "key"));
        }
        return this;
    }

    /**
     * Makes each request's metrics go where the factory sends them, in place of a
     * {@link software.amazon.smithy.java.metrics.MetricsRecord} handed to sinks: the server opens a unit of work
     * with the factory when a request starts, the application writes to it through
     * {@link RequestContext#metrics()} as the request runs, the server adds its own entries when the request is
     * over, and then closes it. This is how a service whose metrics are another library's makes the request's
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
        metricsFactories.add(new Assembler.Offer<>(++declarations, "metricsFactory", factory));
        return this;
    }

    /**
     * Adds the authenticator of an auth scheme. A scheme has one authenticator: giving the same one again changes
     * nothing, and a second, different one for the same scheme fails when the server is built.
     */
    public ServerBuilder addAuthenticator(Authenticator authenticator) {
        Objects.requireNonNull(authenticator, "authenticator");
        authenticators.add(new Assembler.Offer<>(++declarations, "addAuthenticator", authenticator));
        return this;
    }

    /**
     * Lets operations run without authentication even when the model gives them auth schemes. Without this,
     * {@link #build} fails if an operation requires a scheme that has no authenticator.
     */
    public ServerBuilder disableAuthentication() {
        this.authenticationDisabled = true;
        return this;
    }

    /**
     * Sets the authorizer. A server has one: giving the same one again changes nothing, and a second, different
     * one fails when the server is built. {@code null} means none, and cannot take back one that was given.
     */
    public ServerBuilder authorizer(Authorizer authorizer) {
        authorizers.add(new Assembler.Offer<>(++declarations, "authorizer", authorizer));
        return this;
    }

    /**
     * Enables protocols on every service in addition to the ones its protocol traits name. A protocol
     * implementation on the classpath is never enabled just by being there.
     */
    public ServerBuilder additionalProtocols(ShapeId... protocols) {
        additionalProtocols.addAll(List.of(protocols));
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
        this.maxRequestBodyBytes = positive(maxRequestBodyBytes, "maxRequestBodyBytes");
        return this;
    }

    public ServerBuilder maxHeaderBytes(int maxHeaderBytes) {
        this.maxHeaderBytes = (int) positive(maxHeaderBytes, "maxHeaderBytes");
        return this;
    }

    public ServerBuilder idleTimeout(Duration idleTimeout) {
        this.idleTimeout = Objects.requireNonNull(idleTimeout, "idleTimeout");
        return this;
    }

    public ServerBuilder headerReadTimeout(Duration headerReadTimeout) {
        this.headerReadTimeout = Objects.requireNonNull(headerReadTimeout, "headerReadTimeout");
        return this;
    }

    /** Gives every request a deadline, visible through {@link RequestContext#remainingTime()}. */
    public ServerBuilder requestTimeout(Duration requestTimeout) {
        this.requestTimeout = requestTimeout;
        return this;
    }

    public ServerBuilder maxConnections(int maxConnections) {
        this.maxConnections = (int) positive(maxConnections, "maxConnections");
        return this;
    }

    /** Rejects requests as throttled when this many are already in flight. 0, the default, means no limit. */
    public ServerBuilder maxConcurrentRequests(int maxConcurrentRequests) {
        if (maxConcurrentRequests < 0) {
            throw new IllegalArgumentException("maxConcurrentRequests must not be negative");
        }
        this.maxConcurrentRequests = maxConcurrentRequests;
        return this;
    }

    public ServerBuilder shutdownGracePeriod(Duration shutdownGracePeriod) {
        this.shutdownGracePeriod = Objects.requireNonNull(shutdownGracePeriod, "shutdownGracePeriod");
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
        this.engine = Objects.requireNonNull(name, "name");
        return this;
    }

    /** Uses the given engine instead of discovering one. */
    public ServerBuilder engine(ServerProvider provider) {
        this.provider = Objects.requireNonNull(provider, "provider");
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
        if (services.isEmpty()) {
            throw new IllegalStateException("At least one service is required");
        }
        if (httpsEndpoint && tls == null) {
            throw new IllegalStateException("An https endpoint needs a TLS context: call tls(SSLContext)");
        }
        var metricsFactory = Assembler
                .single("metrics-factory", "metrics factory", "metrics factories", "", "A server", metricsFactories);
        if (metricsFactory != null && !metricsSinks.isEmpty()) {
            throw new IllegalStateException("A server has metrics sinks or a metrics factory, not both: call "
                    + "addMetricsSink(...) or metricsFactory(...)");
        }
        var listen = listeners.isEmpty()
                ? List.of(new InetSocketAddress(InetAddress.getLoopbackAddress(), 8080))
                : listeners;
        var authorizer = Assembler.single("authorizer", "authorizer", "authorizers", "", "A server", authorizers);
        Map<ShapeId, List<Assembler.Offer<Authenticator>>> byScheme = new LinkedHashMap<>();
        for (var offer : authenticators) {
            byScheme.computeIfAbsent(offer.value().schemeId(), scheme -> new ArrayList<>()).add(offer);
        }
        var schemeAuthenticators = new ArrayList<Authenticator>();
        for (var scheme : byScheme.entrySet()) {
            schemeAuthenticators.add(Assembler.single("authenticator",
                    "authenticator",
                    "authenticators",
                    " for scheme " + scheme.getKey(),
                    "A scheme",
                    scheme.getValue()));
        }
        var hosted = List.copyOf(services);
        var assembly = Assembler.resolve(hosted, List.copyOf(interceptors), List.copyOf(plugins), List.copyOf(waivers));
        var config = new ServerConfig(
                hosted,
                assembly.order(),
                metricsSinks,
                metricKeys,
                metricsFactory,
                schemeAuthenticators,
                authenticationDisabled,
                authorizer,
                additionalProtocols,
                listen,
                maxRequestBodyBytes,
                maxHeaderBytes,
                idleTimeout,
                headerReadTimeout,
                requestTimeout,
                maxConnections,
                maxConcurrentRequests,
                shutdownGracePeriod,
                tls);
        // What build() uses is what was given when the server was resolved.
        var engineName = engine;
        var engineProvider = provider;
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
                return (engineProvider != null ? engineProvider : findProvider(engineName)).create(config);
            }
        };
    }

    /**
     * The configuration built so far, for engines that are created without {@link #build}.
     *
     * @throws ServerAssemblyException if what was registered cannot be assembled into one server
     */
    public ServerConfig toConfig() {
        return resolve().config();
    }

    /**
     * Builds the server.
     *
     * @throws ServerAssemblyException if what was registered cannot be assembled into one server
     */
    public Server build() {
        return resolve().build();
    }

    private static ServerProvider findProvider(String name) {
        ServerProvider selected = null;
        var names = new ArrayList<String>();
        for (var candidate : ServiceLoader.load(ServerProvider.class, ServerProvider.class.getClassLoader())) {
            names.add(candidate.name());
            if (name != null) {
                if (candidate.name().equals(name)) {
                    return candidate;
                }
            } else if (selected == null || candidate.priority() > selected.priority()) {
                selected = candidate;
            }
        }
        if (selected == null) {
            throw new IllegalStateException(name == null
                    ? "No server engine found on the classpath. Add a dependency such as server-http or server-netty."
                    : "No server engine named '" + name + "'. Found: " + names);
        }
        return selected;
    }

    private static long positive(long value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }
}
