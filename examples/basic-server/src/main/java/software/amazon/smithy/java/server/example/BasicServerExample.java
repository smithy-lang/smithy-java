/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.example;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.metrics.CountKey;
import software.amazon.smithy.java.server.RequestContext;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.ServerBuilder;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.example.model.AddBeerInput;
import software.amazon.smithy.java.server.example.model.AddBeerOutput;
import software.amazon.smithy.java.server.example.model.Beer;
import software.amazon.smithy.java.server.example.model.GetBeerInput;
import software.amazon.smithy.java.server.example.model.GetBeerOutput;
import software.amazon.smithy.java.server.example.service.BeerService;
import software.amazon.smithy.java.server.interceptors.InputHook;
import software.amazon.smithy.java.server.interceptors.NextCall;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.java.server.plugins.Band;
import software.amazon.smithy.java.server.plugins.Point;
import software.amazon.smithy.java.server.plugins.ResolvedServer;

/**
 * A small service, start to finish: the two ways to implement it, an interceptor, a plugin, a feature enabled on
 * the builder, a feature the model declares, a policy, a plugin that starts and stops with the server, and metrics.
 *
 * <p>Run it with {@code ./gradlew :examples:basic-server:run} and call it:
 *
 * <pre>
 * curl -X POST localhost:8080/add-beer -H 'content-type: application/json' -d '{"beer": {"name": "Stout", "quantity": 6}}'
 * curl -X POST localhost:8080/get-beer -H 'content-type: application/json' -d '{"id": 1}'
 * </pre>
 */
public final class BasicServerExample {

    /** A metric of the application's own, declared once. It lands in the same record as the server's. */
    static final CountKey BEERS_ADDED = CountKey.of("BeersAdded");

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        // resolve() works out where every interceptor goes without starting anything, and reports it: what is
        // bound at each point, in what order, and whether a band, a rule or the order of declaration decided.
        // build() on the builder is resolve().build().
        ResolvedServer resolved = server().resolve();
        System.out.println(resolved.report());

        Server server = resolved.build();
        server.start();
        System.out.println("Listening on " + server.localAddresses());
        try {
            Thread.currentThread().join();
        } catch (InterruptedException e) {
            server.shutdown().get();
        }
    }

    /**
     * The server's declarations. {@code PluginOrderTest} resolves the same builder to check the order.
     *
     * <p>Not everything this server runs is declared here. The model declares the audit, and the service was
     * generated for the policy {@code example.standard}, which requires a plugin of its own (see ExamplePolicy).
     * The report that {@code main} prints shows all of it.
     */
    static ServerBuilder server() {
        return Server.builder()
                .endpoints(URI.create("http://localhost:8080"))
                .addService(implementedAsOneClass())
                // An interceptor with a name and a place: outermost around the handler.
                .addInterceptor("slow-call-warning",
                        new SlowCallWarning(),
                        placement -> placement.at(Point.INTERCEPT_CALL, Band.EARLY))
                // A plugin added by hand: it contributes interceptors and says where they go. Its rule puts it
                // outside the audit, which is not on this builder at all: the model declares it, with the
                // @audited trait on AddBeer, and its plugin is found on the classpath (see AuditPlugin).
                .addPlugin(new TimingPlugin())
                // A feature: the application names what it wants and gives its settings, and the plugin that
                // provides it is found on the classpath (see AccessLogPlugin). Every request is one record of
                // what the server measured and what the handler added, and the access log is a sink for it.
                .enable(AccessLogPlugin.ACCESS_LOG, new AccessLogPlugin.Settings(true));
    }

    // ---------------------------------------------------------------- two ways to implement a service

    /**
     * The service as one class. {@link BeerService} has a method per operation, so this does not compile until
     * every operation is implemented, and adding an operation to the model breaks the build here.
     */
    static Service implementedAsOneClass() {
        return BeerService.create(new Fridge());
    }

    /**
     * The same service, one handler per operation, in any order. A lambda, a method reference or an
     * {@code OperationHandler} all fit. An operation without a handler fails {@code build()} with its name.
     */
    static Service implementedAsHandlers() {
        var fridge = new Fridge();
        return BeerService.builder()
                .getBeer(fridge::getBeer)
                .addBeer((input, context) -> fridge.addBeer(input, context))
                .build();
    }

    /** Handlers are plain blocking code: each request runs on its own virtual thread. */
    static final class Fridge implements BeerService {
        private final Map<Long, Beer> beers = new ConcurrentHashMap<>();
        private final AtomicLong ids = new AtomicLong();

        @Override
        public AddBeerOutput addBeer(AddBeerInput input, RequestContext context) {
            long id = ids.incrementAndGet();
            beers.put(id, input.getBeer());
            context.metrics().addCount(BEERS_ADDED, 1);
            return AddBeerOutput.builder().id(id).build();
        }

        @Override
        public GetBeerOutput getBeer(GetBeerInput input, RequestContext context) {
            return GetBeerOutput.builder().beer(beers.get(input.getId())).build();
        }
    }

    // ---------------------------------------------------------------- an interceptor

    /** Wraps the handler of every operation. Other hooks observe or replace the request at each step. */
    static final class SlowCallWarning implements ServerInterceptor {
        @Override
        public boolean interceptCalls() {
            return true;
        }

        @Override
        public <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
                InputHook<I, O, ?> hook,
                NextCall<I, O> next
        ) {
            long start = System.nanoTime();
            try {
                return next.proceed(hook.input());
            } finally {
                long millis = (System.nanoTime() - start) / 1_000_000;
                if (millis > 100) {
                    System.err.println(hook.operation().schema().id().getName() + " took " + millis + " ms");
                }
            }
        }
    }

    private BasicServerExample() {}
}
