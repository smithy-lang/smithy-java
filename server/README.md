# Smithy Java server

> [!WARNING]
> The server modules are in developer preview. APIs may change.

A service is a generated interface, a builder, and plain blocking handler code.

```java
// Implement the generated interface...
final class Cafe implements CoffeeShop {
    @Override
    public GetMenuOutput getMenu(GetMenuInput input, RequestContext context) {
        return GetMenuOutput.builder().items(MENU).build();
    }

    @Override
    public CreateOrderOutput createOrder(CreateOrderInput input, RequestContext context) {
        // Handlers run on a virtual thread, so they may block.
        return CreateOrderOutput.builder().id(orders.save(input)).build();
    }
}

Server server = Server.builder()
        .addService(CoffeeShop.create(new Cafe()))
        .listen(8080)
        .build();
server.start();
```

Or bind one handler per operation. `build()` lists the operations that have none:

```java
Service service = CoffeeShop.builder()
        .getMenu((input, context) -> GetMenuOutput.builder().items(MENU).build())
        .unimplemented("CreateOrder")
        .build();
```

Modeled errors are thrown. Anything else a handler throws reaches the caller as an internal failure with no
detail.

## Modules

| Module | What it is |
|---|---|
| `server-api` | What generated code and applications use: `Service`, `OperationHandler`, `RequestContext`, `Server`, `ServerInterceptor`, authentication interfaces, and `RequestContext.metrics()`. |
| `server-core` | The request pipeline, the `ServerExchange` seam between the pipeline and an engine, the `ServerProtocol` SPI and an in-process transport. |
| `server-http` | The built-in engine (`smithy`): HTTP/1.1 and HTTP/2, with or without TLS, with blocking I/O on virtual threads. The default. On Linux it uses epoll sockets shared with the HTTP client (`http-epoll`); elsewhere, JDK sockets. |
| `server-netty` | The same pipeline on Netty (`netty`). Select it with `Server.builder().engine("netty")`. |
| `server-rpcv2-cbor`, `server-rpcv2-json`, `aws-server-restjson` | Protocols. |
| `server-proxy` | A service that forwards calls to another endpoint. |

## Protocols

A service is served over the protocols its model declares (`@rpcv2Cbor`, `@restJson1`, ...) for which an
implementation is on the classpath. A protocol on the classpath that the model does not name is not used unless
it is enabled with `additionalProtocols(...)`. One set of handlers serves every protocol; the protocol is chosen
per request, in a fixed order that does not depend on the classpath.

## Event streams

An operation whose input or output has an event stream member is served over restJson1 and the RPC v2 protocols.
The handler gets the input stream as a reader and returns an output stream it, or a thread it starts, writes to:

```java
(input, context) -> {
    EventStream<Reply> replies = EventStream.newWriter();
    Thread.startVirtualThread(() -> {
        try (var writer = replies.asWriter()) {
            for (var event : input.getStream().asReader()) {
                writer.write(answer(event));
            }
        }
    });
    return Output.builder().stream(replies).build();
}
```

The response lasts until the writer is closed. Over HTTP/2 on the built-in engine the two directions are open at
once, so an event can answer the one before it. Over HTTP/1.1 most clients send the whole request before they read
the response, and the Netty engine reads the whole request before it calls the handler: there, events are read
first and answered afterwards. Once the response has ended, the input stream reads nothing more.

## Interceptors

`ServerInterceptor` has `read*` hooks that observe, `modify*` hooks that return a replacement, and `interceptCall`,
which wraps the handler. A hook that no interceptor overrides costs nothing per request.

```java
Server.builder()
        .addService(service)
        .interceptors(new RequestLogger())
        .addInterceptor(new AdminOnly(), InterceptorScope.forOperations("DeleteEverything"))
```

The hooks, in order: `readBeforeExecution`, `modifyBeforeRouting`, *routing*, `readAfterRouting`,
`readBeforeAuthentication`, *authentication*, `readAfterAuthentication`, `readBeforeDeserialization`,
*deserialization*, `readAfterDeserialization`, `modifyBeforeValidation`, *validation*, `readAfterValidation`,
`readBeforeAuthorization`, *authorization*, `readAfterAuthorization`, `interceptCall`, `readAfterInvocation`,
`modifyBeforeSerialization`, `readBeforeSerialization`, *serialization*, `readAfterSerialization`,
`modifyBeforeTransmit`, `readBeforeTransmit`, *transmit*, `readAfterTransmit`, `readAfterExecution`.
See `ServerInterceptor` for what each may do and how errors move through them.

These 19 hooks and the call wrapper are the 20 **points** of the pipeline (`Point`). An interceptor takes part in
the points whose hook its class overrides, and in `INTERCEPT_CALL` if `interceptCalls()` is true. At every point
interceptors run in one order for the whole server, also after the handler: nothing is reversed. At
`INTERCEPT_CALL` the first is the outermost.

Everything below is decided when the server is built. A request reads the same flat arrays whatever was used to
arrange them, and costs what it costs with the same interceptors registered in that order by hand.

### Passing values between interceptors

`RequestContext.attributes()` is a typed map for the request. An interceptor sets a value under a `Context.Key`,
and a later interceptor or the handler gets it with the same key. A key is an object, not a name: only code that
has the key object can use it, and two keys with one name are different keys.

```java
static final Context.Key<String> TRACE = Context.key("trace");

hook.context().attributes().put(TRACE, traceId);          // in one interceptor
String traceId = context.attributes().get(TRACE);         // in another, or in the handler
```

To publish a value that others may read and must not set, keep the key private and give out its read-only key.
There is no method that takes a `ReadKey` and writes, so this is checked by the compiler. A read through it is
the same read after one more field load.

```java
public final class TenantPlugin implements ServerPlugin {
    private static final Context.Key<String> TENANT_KEY = Context.key("tenant");
    public static final Context.ReadKey<String> TENANT = TENANT_KEY.readOnly();
    ...
    hook.context().attributes().put(TENANT_KEY, tenant);
}

String tenant = context.attributes().get(TenantPlugin.TENANT);   // any other plugin, or the handler
```

The attributes of a request are written one key at a time: copying another context into them
(`other.copyTo(context.attributes())`) throws `UnsupportedOperationException`, because a copy would set values
without their keys. Copying them out (`Context.modifiableCopy(context.attributes())`) works. Store immutable
values: whoever can read a mutable value can change it.

### Scope

A scope chooses the operations an interceptor runs for. `InterceptorScope` sees the operation; `OperationScope`
also sees the service that hosts it, for a server with several services:

```java
.addInterceptor(new AdminAudit(), OperationScope.service(ShapeId.from("example#Admin")))
.addInterceptor(new Idempotency(), OperationScope.whereTrait(IdempotentTrait.class))
.addInterceptor(new OrderRules(), OperationScope.operations(ShapeId.from("example#CreateOrder")))
```

**A scoped interceptor runs only for requests routed to its operations.** Two kinds of hook run without an
operation, and a scoped interceptor takes part in them only if its placement says so:

- `readBeforeExecution` and `modifyBeforeRouting` run for every request, before its operation is known. A scoped
  interceptor that overrides one of them **fails the build** unless it says `alsoBeforeRouting()`, which means
  every request: it then sees the start of requests whose later hooks it is not part of.
- The response and completion hooks (`readAfterSerialization` to `readAfterExecution`) of a request that was never
  routed (no protocol claimed it, or it named no operation) run for a scoped interceptor only if it says
  `alsoUnrouted()`.

```java
.addInterceptor("admin-audit", new AdminAudit(),
        b -> b.scope(OperationScope.service(ADMIN)).alsoBeforeRouting().alsoUnrouted())
```

An interceptor is scoped by being given a scope other than `InterceptorScope.ALL` or `OperationScope.ALL`, even
one that happens to select every operation. A class that overrides an early hook only to do nothing still
overrides it.

### Placement: bands and rules

Without a placement, interceptors and plugins run at every point in the order they were added to the builder.
`addInterceptor(name, interceptor, placement)` gives an interceptor a name and says where it goes. It is ordered
separately at each point it takes part in, so one object can be early at one point and late at another:

```java
Server.builder()
        .addService(service)
        .addInterceptor("report", new Report(),                       // the contribution app/report
                b -> b.at(Point.READ_AFTER_EXECUTION, Band.LATE))
        .addInterceptor("trace", new TraceScope(tracer), b -> b
                .at(Point.READ_BEFORE_EXECUTION, Band.EARLY)
                .at(Point.READ_AFTER_EXECUTION, Rule.afterIfPresent(Target.plugin("example.audit"))))
        .addInterceptor("digest", new Digest(),
                b -> b.after(Target.plugin("example.compression")))   // at every point where both take part
```

Inside a point the order is decided by three things, in this order:

1. **Bands.** `Band.EARLY`, `NORMAL` (the default), `LATE` are hard partitions: everything early runs before
   everything normal, which runs before everything late. A band says where an interceptor belongs without naming
   anyone. `LATE` is not a promise to be last: two late interceptors are ordered like any two.
2. **Rules.** `Rule.before(target)` and `Rule.after(target)`: the interceptor runs somewhere before (after) every
   contribution of the target at that point; it is not adjacency. `Target.plugin(id)` is every contribution of a
   plugin, `Target.contribution("example.audit/capture")` exactly one; interceptors registered by hand are
   contributions of the plugin `app` (`app/report`, or `app/interceptor-N` for the N-th declaration on the
   builder when no name was given). The strict forms fail the build if the target has nothing at the point, so
   that a misspelled id is not ignored; `beforeIfPresent` and `afterIfPresent` are dropped instead, and the report
   lists them. `b.before(target)` and its siblings on the binding declare the rule at every point where both
   take part.
3. **The tie key.** What bands and rules leave open is decided by the position of the declaration on the builder
   (`addService`, `addInterceptor`, `addPlugin`, `addAuthenticator`, `authorizer`, `metricsFactory` and
   `addMetricsSink` each take one position), then by the order a plugin declared its contributions in. The
   classpath never decides anything. The sort takes the first interceptor whose rules are satisfied, so a rule
   can move a third one: declared A, B, C with "C before A" runs B, C, A.

Every rule is required. What cannot hold fails the build, with a message that names the contributions and the
rules:

```text
Cannot build server: ordering cycle at READ_AFTER_AUTHENTICATION (band NORMAL)
  example.audit/capture before example.tenant/context
      rule plugin:example.audit/capture:READ_AFTER_AUTHENTICATION:before:example.tenant
  example.tenant/context before example.audit/capture
      rule plugin:example.tenant/context:READ_AFTER_AUTHENTICATION:before:example.audit
  These rules cannot all hold in one order. The order the plugins were declared in is only a
  tie-break and cannot settle it. Remove one of the plugins, or waive one rule by its id
  with ServerBuilder.waiveRule(id, reason).
```

A rule against a band (an early interceptor that must run after a normal one) is an error too, and so is naming a
point the interceptor does not take part in. When two libraries ship rules that contradict each other,
`waiveRule(ruleId, reason)` removes one rule by the id the message and the report print. The id holds the rule's
whole definition, so a waiver does not match a rule that has changed, and a waiver that matches nothing fails
the build.

### Plugins

A `ServerPlugin` is a named unit that contributes interceptors with their placements, so that an application adds
one line and the plugin says where its parts go:

```java
public final class AuditPlugin implements ServerPlugin {
    private static final PluginDescriptor DESCRIPTOR = PluginDescriptor.builder("example.audit").build();

    @Override public PluginDescriptor descriptor() { return DESCRIPTOR; }

    @Override public void assemble(PluginContext context, Contributions out) {
        out.interceptor("capture", new AuditCapture())                 // the contribution example.audit/capture
                .at(Point.READ_AFTER_AUTHENTICATION, Band.EARLY);
        out.interceptor("write", new AuditWrite()).band(Band.LATE);
    }
}

Server.builder().addService(service).addPlugin(new AuditPlugin())
```

A plugin never touches the builder: it declares, and the server orders what all plugins and the application
declared together. `assemble` runs each time a server is resolved and must construct what it contributes anew, so
that two servers built from one builder share nothing of the plugin's. A plugin is active because the
application added it (`addPlugin`), declared a feature it provides, or because an active plugin requires it; a
plugin that is merely on the classpath does nothing. [Plugins and features](#plugins-and-features) has the rest.

### Seeing what was decided

`ServerBuilder.resolve()` resolves the declarations without creating the server and returns the configuration
(`config()`), the server (`build()`), and a report. It acquires nothing, so a test can call it for the report
alone:

```java
var resolved = Server.builder().addService(service).addPlugin(new AuditPlugin()).addPlugin(new TracePlugin()).resolve();
AssemblyReport report = resolved.report();

report.order(Point.READ_AFTER_EXECUTION);       // each entry: id, band, the call that declared it, and why it
                                                // follows the entry before it
report.whyBefore("example.audit/write", "example.trace/scope", Point.READ_AFTER_EXECUTION);
                                                // "rule plugin:example.trace/scope:READ_AFTER_EXECUTION:after?:example.audit",
                                                // "band: ... is in NORMAL and ... is in LATE", or "tie-break: declared 2nd and 3rd"
report.participation("example.audit/capture");  // the requests it takes part in
report.rules();                                 // each declared rule: applied where, dropped why, or waived
report.policy();                                // the id stated and by what, the policy in effect and each of
                                                // its statements with what it did, policies present without authority
report.plugins();                               // each active plugin instance and everything that activated it
report.features();                              // each declared feature, its provider and why, its settings
report.slots();                                 // who owns the authorizer and the rest, why, and which offers lost
report.settings(); report.engine();             // each setting's value and where it came from; the engine
report.lifecycleOrder();                        // what starts with the server, in order
report.digest();                                // equal declarations give an equal digest, on any machine
System.out.println(report);                     // all of it as text
```

The report tells a forced order (a band or a rule) from a tie-break and never presents a tie-break as a rule. A
test can pin the decisions of a whole server by asserting the digest or comparing the text with a recorded file.
`toConfig()` is `resolve().config()` and `build()` is `resolve().build()`.


## Plugins and features

### What a plugin contributes

Besides interceptors, a plugin can contribute the things `ServerBuilder` has methods for, from `assemble`:

```java
@Override public void assemble(PluginContext context, Contributions out) {
    out.interceptor("throttle", new Throttle(limits)).at(Point.READ_AFTER_AUTHENTICATION, Band.EARLY);
    out.metricKeys(THROTTLED);                       // a fixed place in every request's record
    out.metricsSink("emf", new EmfSink());           // sinks add up, application's and plugins' alike
    out.authenticator("keys", new ApiKeys());        // the owner of its scheme
    out.authorizer("rbac", new Rbac()).optional();   // an offer for the one authorizer
    out.additionalProtocols(Rpcv2CborTrait.ID);
}
```

Every contribution has a local id, unique within the plugin, and the full id `<plugin id>/<local id>`.

The descriptor is constant metadata, known before any plugin assembles:

```java
PluginDescriptor.builder("example.audit")
        .requires("example.tenant")                                   // activates that plugin too
        .conflictsWith("example.legacy-audit")                        // both active fails the build
        .settingDefault(ServerSetting.REQUEST_TIMEOUT, Duration.ofSeconds(30))
        .settingRequirement(ServerSetting.AUTHENTICATION_DISABLED, disabled -> !disabled,
                "example.audit needs authentication: do not call disableAuthentication().")
        .build();
```

`requires` activates and says nothing about order; a rule orders and activates nothing. An interceptor that reads
what another one stored says so with `requiresWherever(target, point)`: wherever it runs at that point, something
of the target must run there too, or the build fails and lists the operations that are not covered.

### One owner: the authorizer, the metrics factory, an authenticator

A server has one authorizer, at most one metrics factory, and one authenticator per auth scheme (`Slot`). Plugins
*offer*; the owner is chosen like this, and the order of plugins never chooses:

1. the application's own value (`authorizer(...)`, `metricsFactory(...)`, `addAuthenticator(...)`), or the offer it
   selected with `select(Slot.AUTHORIZER, "example.rbac/authorizer")`;
2. otherwise the only offer. Several offers with nothing to choose between them fail the build and list them.

An offer that loses is dropped, and reported, if the plugin marked it `optional()`; otherwise the build fails,
because a plugin that needs to be the authorizer must not be left half working:

```text
Cannot build server: 2 plugins each need to be the authorizer
  example.rbac/authorizer   offered by plugin example.rbac (ServerBuilder.addPlugin (declaration 2)); must own
  example.tenant-acl/authorizer   offered by plugin example.tenant-acl (ServerBuilder.addPlugin (declaration 3)); must own
  A server has one authorizer and neither offer is optional, so no choice makes this valid. Remove one plugin.
```

No composite authorizer is made: two plugins that both want to veto use `readBeforeAuthorization`. A metrics
factory together with any metrics sink, whoever contributed them, fails the build and names both.

### Settings and the engine

Every scalar setting of the builder has a typed key (`ServerSetting.REQUEST_TIMEOUT`, `MAX_REQUEST_BODY_BYTES`,
`AUTHENTICATION_DISABLED`, ...). Its value is the first of: what the application set on the builder; a plugin's
`settingDefault`; the server's default. Two plugins with different defaults for one setting fail the build unless
the application decides. A plugin reads the final value with `context.setting(...)`: every setting is final
before any plugin assembles.

The engine is resolved once, when the server is resolved, and `build()` uses that one. `engine("netty")` names
it, `engine(provider)` supplies it; otherwise the engine with the highest priority on the classpath is used.
**Two engines with the name asked for, or two that share the highest priority, fail the build** and are listed:
the order of the classpath never chooses one. `resolve()` and `build()` need an engine; `toConfig()`, which is for
in-process pipelines, does not. A plugin never chooses the engine.

### Features

A **feature** is what an application asks for by name: an id and the type of its settings, in a small library
that the application and the plugins that provide it share.

```java
public record AccessLogSettings(Format format, boolean includeQuery) {}

public static final Feature<AccessLogSettings> ACCESS_LOG = Feature.of(
        "example.features#accessLog", AccessLogSettings.class, new AccessLogSettings(Format.TEXT, false));
```

A plugin says which features it provides, and is listed in
`META-INF/services/software.amazon.smithy.java.server.plugins.ServerPlugin` so that the server can find it:

```java
PluginDescriptor.builder("example.json-access-log").provides(ACCESS_LOG).build();

@Override public void assemble(PluginContext context, Contributions out) {
    out.interceptor("write", new AccessLogInterceptor(context.settings(ACCESS_LOG)));
}
```

The application declares the feature, and never names the plugin:

```java
Server.builder()
        .addService(shop)
        .enable(ACCESS_LOG, new AccessLogSettings(Format.JSON, false))    // for the whole server
        .enable(TRACING)                                                  // with the feature's defaults
        .enable("admin", AUDIT, auditSettings, OperationScope.service(ADMIN))   // a named instance, for some operations
        .provider(TRACING, "example.otel-tracing")                        // only if two plugins provide it
```

- The provider of a feature is the plugin the application chose with `provider(...)`, else the only available
  plugin that provides it. **None is an error** that lists the plugins that were found; **several is an error**
  that lists them and shows the `provider(...)` call. Nothing about the order of the classpath decides.
- A feature is enabled for the whole server once. A named instance has its own settings and scope; everything it
  contributes is inside the scope (it is scoped, as in [Scope](#scope)), and its contributions are
  `example.audit[admin]/...`. It can run beside the plugin's instance for the whole server. A named instance
  cannot contribute the authorizer, a metrics factory, an authenticator or a sink: those act on the whole server.
- A plugin that provides two features and was activated by one of them asks `context.declares(feature)` and
  contributes for what was declared. `addPlugin(plugin)` declares every feature the plugin provides.
- A descriptor can also require a feature (`requires(TRACING)`): its provider is activated for the whole server.
- In a rule, `Target.providerOf(TRACING)` is whatever plugin provides the feature, if it is declared.
- Where the tie key decides, what the application declared comes first, in its order; plugins that are active only
  because another requires them come after, by plugin id.

### Features declared by the model

A feature can also be declared where the service is described: by a trait on the service, on a resource or on an
operation. `Server.builder().addService(shop).build()` is then enough.

The trait's definition says which feature it declares, and the feature's contract names the trait and turns its
value into settings:

```smithy
@trait(selector: ":is(service, resource, operation)")
@smithy.java.server#feature(id: "example.features#rateLimit")
structure rateLimit { @required requestsPerSecond: Integer, burst: Integer }

@rateLimit(requestsPerSecond: 200)
service CoffeeShop { operations: [GetMenu, CreateOrder] }

@rateLimit(requestsPerSecond: 20, burst: 5)
operation CreateOrder {}
```

```java
public static final Feature<RateLimitSettings> RATE_LIMIT = Feature
        .builder("example.features#rateLimit", RateLimitSettings.class, new RateLimitSettings(100, 100))
        .modelTrait(ShapeId.from("example#rateLimit"), RateLimitSettings::fromTrait)   // from a Document
        .build();
```

Code generation writes the declarations into the generated service (`Service.modelFeatures()`), with each trait's
value and the operations it applies to, so what the model asks for does not depend on what is on the classpath
when the server runs. Only the plugin that provides the feature is looked up there, and **a missing one fails the
build**; it is not skipped. A trait is tied to a feature at code generation in one of three ways: the meta-trait
`smithy.java.server#feature` on the trait's definition (its Smithy definition ships with `server-api`); the code
generator's setting `"featureTraits": {"other.ns#audited": "example.features#audit"}` for a trait whose
definition is somebody else's; or a code generation integration (`JavaCodegenIntegration.serverFeatureTraits()`).
One trait mapped to two features fails code generation. `smithy.api#cors` is not a feature: CORS is built into
the pipeline.

- **The closest declaration wins** for each operation: the trait on the operation, else on the resource it is
  bound to and that resource's parents, else on the service. Each shape that carries the trait becomes one named
  instance of the provider, scoped to its operations, with the trait's value as settings:
  `example.rate-limit[model:example.features#rateLimit@example#CoffeeShop:example#CreateOrder]`. A service that
  does not carry the trait, and requests that are never routed, do not meet it.
- **The builder supersedes the model.** `enable(RATE_LIMIT, settings)` for the whole server, or `addPlugin` of the
  provider, replaces every declaration of that feature by the models, and the report lists what was replaced. A
  named instance on the builder runs beside the model's.
- **Opting out.** `disableModelFeature(RATE_LIMIT)`, or with a service id for one service, or with the feature's
  id as a string when no plugin that knows the feature is present. An opt-out that matches nothing fails the
  build.
- A plugin's requirement of the same feature for the whole server supersedes a declaration with equal settings,
  and fails the build for one with other settings: the application then decides on the builder.
- A feature whose plugin must act on the whole server (it contributes the authorizer, say) says
  `modelServerWide()` in its contract: the trait then belongs on services only, every hosted service must carry
  it with equal settings, and it is declared for the provider's instance for the whole server.
- The settings are made by the feature's function and the settings type's constructor; a value they refuse fails
  the build with the shape and the trait. A whole number that fits an `int` arrives as an integer document.
- A model's declaration is placed, where the tie key decides, at the position of its service's `addService`.
- A `Service` that wraps another passes `modelFeatures()` on, keeping the operations it keeps (`FilteredService`
  does). A service assembled by hand declares the same with `ServiceBuilder.modelFeature(...)`.

`report.modelFeatures()` says for each declaration whether it is bound and to which instance, superseded and by
what, opted out and by which call, or ineffective because it applies to no operation.

### Policy

A **policy** is what a distribution (a company's platform, a product line) decides for every server built with
it: plugins that are always bound and where they go, who owns what a server has one of, which plugin provides a
feature, what is forbidden, and settings that are defaulted or locked. It ships in the distribution's own
library as a `ServerPolicyProvider`, listed in
`META-INF/services/software.amazon.smithy.java.server.plugins.ServerPolicyProvider`:

```java
public final class ExamplePolicyProvider implements ServerPolicyProvider {
    @Override public String id() { return "example.standard"; }

    @Override public ServerPolicy policy(PolicyContext context) {
        return ServerPolicy.builder("example.standard", "3")
                .require("example.trace")                          // must be available, or the build fails
                .bindIfAvailable("example.leak-detection")         // bound when its jar is there
                .require(Features.ACCESS_LOG)                      // the feature's provider
                .enclose(Point.READ_BEFORE_EXECUTION, Point.READ_AFTER_EXECUTION,
                        "example.trace/scope", "example.leak-detection/scope")   // first at the start, last at the end
                .pinFirst(Point.INTERCEPT_CALL, "example.trace/activity")
                .slot(Slot.METRICS_FACTORY, "example.metrics/unit")
                .provider(Features.TRACING, "example.otel-tracing")
                .lock(ServerSetting.AUTHENTICATION_DISABLED, false)
                .settingDefault(ServerSetting.REQUEST_TIMEOUT, Duration.ofSeconds(30))
                .forbid("example.debug-endpoints")
                .forbidModelOptOut()
                .forbidWaivers("example.trace")
                .build();
    }
}
```

**A policy governs a server only because the server states its id.** Being on the classpath gives a policy no
authority: any number of policies with different ids may be present, and only the one the server states is asked
for its policy. The id is stated in three places, which must all agree:

| Where | How |
|---|---|
| The generated service | The code generator's setting `"policy": "example.standard"` in `smithy-build.json`, or a code generation integration (`JavaCodegenIntegration.serverPolicy()`), so that a distribution's build states it for every service. The service returns it from `Service.policyId()`, and a wrapping service passes it on |
| The builder | `Server.builder().policy("example.standard")` |
| The deployment | `-Dsmithy.java.server.policy=example.standard` |

- An id is stated and the policy with that id is present: it is in effect. Other policies that are present are
  listed in the report as "present, not in effect".
- An id is stated and no policy with that id is present: the build fails. A stated policy cannot be left out.
- Two different ids are stated (two services generated for different policies, say): the build fails. They are
  two servers.
- No id is stated: no policy is in effect, whatever is present. The report says "none stated" and lists what is
  present.
- Two providers with one id: the build fails, whether or not that id is stated.

Nothing states that a server has no policy, and nothing on the builder removes a policy or what it requires. An
application's declaration that contradicts a statement fails the build and names the statement:

```text
Cannot build server: setting authenticationDisabled is locked by the policy, and the application gave another value
  policy example.standard: lock(authenticationDisabled, false)
  the application: authenticationDisabled = true
  Remove the application's value.
```

What the statements do:

- `require(pluginId)`, `require(feature)`, `bindIfAvailable(pluginId)` bind a plugin for the whole server. Where
  the tie key decides, what only the policy added comes after what the application declared, in the policy's
  order; a plugin the application also declares keeps its place. A required plugin that contributes nothing that
  takes effect fails the build.
- `pinFirst` and `pinLast` put contributions before `EARLY` and after `LATE` at a point, in the stated order,
  where no plugin's band reaches; `enclose(start, end, a, b)` is `pinFirst(start, a, b)` and
  `pinLast(end, b, a)`. `band(...)` overrides a contribution's band, and `rule(...)` adds a rule that the
  application cannot waive. Every contribution a placement names must take part at the point, so a misspelled
  name fails the build; a contribution of a plugin that is bound only if available, and is not, is skipped and
  reported. A plugin's rule that would reach into the prefix or out of the suffix is a rule against a band.
- `slot(...)` names the owner of a slot; the application's own value for it is then an error.
  `provider(feature, id)` is a lock, `providerDefault` applies when the application did not choose.
- A setting's value is the first of: the policy's `lock`; the application's value; the policy's
  `settingDefault`; a plugin's default; the server's default. The same for a feature's settings with
  `lock(feature, settings)` and `settingsDefault(feature, settings)`; a lock applies to every instance, named and
  model-declared ones included.
- `forbid(pluginId)`: no instance of the plugin may exist, however it was activated. `forbid(featureId)`: the
  feature may not be declared by any route.
- `forbidModelOptOut()` refuses `disableModelFeature`; `forbidWaivers(...)` refuses `waiveRule`.
- `exemption(what, reason)` records something the provider left out on purpose; the report shows it.

A policy is not a security boundary against code in the same process. What it promises is that what it requires
cannot be removed through the builder, and that it is in the report, with its provider's class and jar.

To test without the real policy, or with another, a test names the environment:
`resolve(PluginEnvironment.isolated(plugins, policyProviders))`. The environment supplies providers; it cannot
state an id or take one away, so a service generated for `example.standard` needs a provider with that id there
too, the real one or a stand-in.

### Start and stop

A plugin that owns something (a connection pool, a background thread, another library's lifecycle) contributes a
`ServerLifecycle`. `assemble` acquires nothing: the plugin constructs the lifecycle there, anew each time, and an
interceptor that needs what it acquires holds a field that `start()` sets.

```java
@Override public void assemble(PluginContext context, Contributions out) {
    var pool = new ConnectionPool(context.settings(POOL));      // holds nothing yet
    out.lifecycle("connections", pool);                         // start() connects, stop() closes
    out.lifecycle("warm-up", new CacheWarmUp(pool)).startAfter("example.pool/connections");
    out.interceptor("lease", new LeaseInterceptor(pool));
}
```

- **Start is all or nothing.** `server.start()` starts the lifecycles, in the order of their `startAfter`
  declarations and otherwise of the tie key, and then binds the listeners. If a lifecycle fails to start, those
  that had started are stopped in reverse order and the server has not started. If a listener cannot be bound,
  every listener that was bound is closed first, and then the lifecycles are stopped: nothing accepts requests
  over stopped plugin resources. Both engines close the listeners they did bind when another cannot be bound.
  The first failure is thrown with later ones attached. A server starts once.
- **Stop comes after the engine has shut down.** `shutdown()` stops accepting, lets requests in flight finish
  within `shutdownGracePeriod`, closes what is left, and then stops the lifecycles in the reverse of their start
  order. Every stop is attempted, and failures complete the shutdown's future exceptionally after all of them.
- **What a plugin puts on the request path must be safe against `stop()` at any moment.** By the time
  lifecycles stop every request has normally been answered. But the engines wait for connections, not for the
  last line of request code: the work a request does after its response (completion hooks, the end of its
  metrics) and a handler that outlived the grace period can still be running when `stop()` is called, or begin
  after it. The server does not count requests to rule that out. So a call into a plugin that is stopping or
  stopped completes or fails with an exception and corrupts nothing; and a metrics factory may still be asked to
  open a unit of work, and a writer it returned is still closed exactly once.
- `startAfter(id)` names a lifecycle contribution by its full id; it activates nothing, a name that is not
  contributed fails the build, and `startAfterIfPresent` tolerates its absence. A cycle fails the build.
- **A resolved configuration backs one server.** `build()`, an engine provider and `InProcessServer` each claim
  the configuration they are given, and a second claim is refused: resolve the builder again for another server.
  A lifecycle object is started by one server at a time, so a plugin that hands out the same object twice is
  refused when the second server starts.
- `server.assembly()` gives a running server's report. When it starts, the server logs one line with its policy
  and the digest of its assembly (and a warning if policies are present and none is stated), and the whole
  report at debug.

A test supplies the plugins instead of discovering them: `builder.resolve(PluginEnvironment.isolated(plugins))`.
The report then says the environment was explicit.

## Metrics

Every request is one unit of work. The handler and the interceptors write to it through
`RequestContext.metrics()`, a `MetricsWriter`; the server writes what it measured to the same unit. Where it
goes is the server's configuration:

- **Sinks** (`addMetricsSink`). The unit of work is a `MetricsRecord`, which keeps what is written to it and
  goes to the sinks when the request has ended and no child of it is open. Access logs, metrics and tracing are sinks. This is most of this
  section.
- **A factory** (`metricsFactory`). The unit of work is whatever the factory opens, and everything is written
  straight through to it: the way to make a request's metrics another library's own object. See
  [Writing to another metrics library](#writing-to-another-metrics-library).
- **Neither.** Nothing is measured.

```java
// The application's metrics, each declared once.
static final CountKey ITEMS = CountKey.of("ItemsOrdered");
static final TimeKey INVENTORY = TimeKey.of("InventoryTime");
static final PropertyKey TIER = PropertyKey.of("CustomerTier");

// A handler, or an interceptor through hook.context():
var metrics = context.metrics();
metrics.addCount(ITEMS, input.items().size());                // counts add up
metrics.addProperty(TIER, tier);                              // the last value wins
try (var timer = metrics.startTimer(INVENTORY)) {             // times add up
    inventory.reserve(input.items());
}
try (var call = metrics.newChild()) {                         // a second writer for the request's own unit
    call.addCount("PaymentCalls", 1);                         // a name works wherever a key does
    payments.charge(input);
}
```

A key (`CountKey`, `TimeKey`, `LevelKey`, `PropertyKey`) is the name of a metric as a constant that also fixes
its kind and its unit. Writing with a key and writing with its name reach the same entry, so the two can be
mixed, and a sink reads either way. Prefer keys: the name is spelled once, a second unit for the same metric
fails when the class that declares it loads instead of on some request, and the record finds the entry without
hashing or comparing a string. Keys are never freed, so a name that is made from data (one per customer) is
written by name.

A writer cannot be read. A handler or an interceptor that wants to read what the request's record holds so
far asks for the record: `context.metrics().unwrap(MetricsRecord.class)`.

```java
MetricsSink accessLog = record -> {
    if (record.parent() != null || record.find(ServerMetrics.TIME) == null) {
        return;                                               // not a request, or one the pipeline gave up on
    }
    log.info("{} {} {} {} {} {}us {}",
            record.property(ServerMetrics.REMOTE_ADDRESS),
            record.property(ServerMetrics.HTTP_METHOD),
            record.property(ServerMetrics.PATH),
            record.property(ServerMetrics.STATUS_CODE),
            record.property(ServerMetrics.OUTCOME),
            record.timeNanos(ServerMetrics.TIME) / 1000,
            record.property(ServerMetrics.REQUEST_ID));
};
Server.builder()
        .addService(service)
        .addMetricsSink(accessLog)
        .addMetricKeys(ITEMS, INVENTORY, TIER)                // optional, see below
        .build();
```

A sink reads single entries by key or by name, as above, or all of them with `record.forEach(visitor)` or
`record.metrics()`. The visitor is given names: the server's entries first, then the registered keys, then
everything else in the order it was first written. These read the record's default group, which is everything
unless the application made a child with a group. A bridge to another metrics system also walks
`record.groups()` and reads each with `record.forEach(group, visitor)`, keeping the group's name and
attributes: a visitor is not told the group, so the bridge gives each group a visitor that knows it.

`addMetricKeys` is only for speed. Every request's record has a place set aside for each of the server's own
metrics; a registered key gets one too, so writing it is a store and the record does not have to grow to hold
it (a request that writes three metrics of its own allocates about 230 bytes less). A key that is not
registered works the same way. Each registered key costs 4 to 9 bytes in every request's record, written or
not, so register the ones most requests write.

What the server writes. `ServerMetrics` has a key for each (`ServerMetrics.OPERATION.name()` is `"Operation"`),
and the names are reserved for the server:

| Kind | Names |
|---|---|
| Properties | `RequestId`, `Service`, `Operation`, `Protocol`, `HttpMethod`, `Path`, `RemoteAddress`, `StatusCode`, `Outcome` (`Success`, `ClientError`, `ServerFault` or `FrameworkFailure`, from the error's model and not from the status code), `ErrorType` |
| Counts, 0 or 1 | `Fault`, `Error`, `Failure`, `TransmitFailure` |
| Counts in bytes | `RequestBodyBytes`, `ResponseBodyBytes` |
| Times | `Time`, and the phases that add up to it: `RoutingTime`, `AuthenticationTime`, `DeserializationTime`, `HandlerTime`, `SerializationTime`, `TransmitTime` |

A phase is there if the request reached it, and a phase that failed lasts until it failed: a request refused by
the concurrency limit has no `HandlerTime`. `RequestId` is written when the request starts and `Service`,
`Operation` and `Protocol` once it is routed, so a sink given a record that the application started with
`newUnitOfWork()` can find them on `record.root()` while the request is still running.

Things to know:

- **Without a sink or a factory nothing is measured.** `context.metrics()` is then `MetricsWriter.disabled()`,
  on which every call returns at once, so code that records needs no check. The arguments of a call are still
  computed; guard an expensive one with `metrics.isEnabled()`.
- **The request's unit is on loan.** The server ends it, after the response has been sent and
  `readAfterExecution` has run; an interceptor can still add to it in `readAfterExecution`. Calling `close()`
  on it does nothing.
- **Any thread may write to it** until it has ended. Later writes are dropped, without an error.
- **Reserved names.** A property written under one of the server's names is overwritten when the request ends. A
  count or a time adds to the server's, which is then wrong. A count in another unit than the server's is
  refused with an `IllegalArgumentException` where it is written.
- **Children.** `context.metrics().newChild()` gives a second writer for the request's unit, with a close of
  its own, for a part of the work that is done elsewhere or ends at another time. What a child writes is the
  request's: a count added through a child adds to the request's count of that name, and a property replaces
  it. `newChild(group)` keeps the child's entries apart under a `MetricsGroup`; a sink reads them with
  `record.groups()` and `record.forEach(group, visitor)`. The request's unit is reported when the request has
  ended **and every child has been closed**, so close each child you make.
- **A child that is left open** holds the report back until the grace period is over: `metricsChildGrace` on
  the builder, 5 seconds by default; zero is not to wait. The grace period starts when the server closes the
  record, which is after the exchange has ended and `readAfterExecution` has run. When it is over the record
  is delivered as it is, with `record.isComplete()` false and `record.unclosedChildren()` saying how many were
  open, and the server logs a warning (one for all such records of ten seconds). The delivery is started
  then; a timer that is late or a sink that is slow adds to it. The warning carries the stack trace of where a
  child was made if that child was watched, see the next point.
- **A child that was dropped** without a close is also reported by itself, when the garbage collector finds it,
  which can be while the request or its event stream is still running. The same holds for a unit of work from
  `newUnitOfWork()` that nobody closed. The server logs a warning with the stack trace of where it was made, once
  an hour for each stack trace; `MetricsLeak.found()` counts all of them, also those
  that are not logged. The report does not change when the
  record is delivered. A sample is watched, 10 a second by default:
  `-Dsmithy.java.metrics.leakSampling=all` watches every one, which costs each a stack trace, and `0` none. A
  sink that overrides `leaked` and returns true replaces the server's warning. The request's own record is
  not watched: the server closes it on every path. This is for sinks; what a metrics factory's writers do is
  not watched.
- **Work with an end of its own** is not a child. `context.metrics().newUnitOfWork()` starts a unit of work of
  its own, at any time, also after the request has ended. The request does not wait for it. It follows the
  same rules as the request's: it is reported when it and its own children have been closed, with the same
  grace period. With sinks it is a record whose `parent()` is the request's.
- **Event streams.** The record stays open for as long as the response lasts: the server closes it when the
  output stream has ended and the exchange is over, so a thread that writes events may record as it goes, on
  the request's writer or on a child. The life of the stream is in `TransmitTime`, not `HandlerTime`. A thread
  that carries on after the response has ended starts a unit of work of its own with
  `context.metrics().newUnitOfWork()`, and closes it when it is done.
  (`InProcessExchange` hands a streamed response over unread, so there the record closes at that point.)
- **A sink gets a request's record after the exchange has ended**: on the request's thread if every child has
  been closed by then, which is every request that makes no child; otherwise on the thread that closes the
  last child; or, when the grace period runs out, on a virtual thread of its own. (With a grace period of
  zero, or if no deadline can be set, an incomplete record is delivered on the request's thread; and if the
  virtual thread cannot be started, on the metrics timer's thread.) So a sink may run on an application's
  thread, inside its `close()` of a child. The same rules hold for a unit of work started with
  `newUnitOfWork()`, whose owner is whoever started it. A sink that throws is logged and does not affect the request, the thread
  that closed the child, or the other sinks.
- **`readAfterExecution` runs before the server closes the record**, so through
  `context.metrics().unwrap(MetricsRecord.class)` an interceptor reads the record as it is then: what children
  have written so far is in it, and a child may still be writing. The access log, being a sink, is written
  when the record is delivered: an open child delays it until the child is closed or the grace period is
  over.
- **`Time` is the exchange**, from its start to its termination. It does not include `readAfterExecution`, nor
  the wait for a child; `record.duration()`, from the record's opening to its delivery, does.
- **An abandoned record.** If something fails outside the pipeline's error handling, the request's record is
  still delivered, with the property `Abandoned` and without outcome, status or times; if it failed before it
  had a request id, without that too.
- **Not recorded:** the caller's identity, headers and the query string (add what you may log from an
  interceptor), and requests the engine refuses before they reach the pipeline, such as an unparseable request
  line or headers over the limit.

### Writing to another metrics library

A service whose metrics belong to another library can make each request's unit of work that library's own
object. The server then keeps nothing itself: what the handler and the server write goes straight through,
and a library that wants the object itself is handed it.

```java
// One writer: eight methods over the library's object. No lock, no memory of having been closed.
final class LibraryWriter implements MetricsWriter {
    private final LibraryMetrics metrics;

    LibraryWriter(LibraryMetrics metrics) { this.metrics = metrics; }

    public void addCount(String name, double sum, MetricUnit unit, int samples) {
        metrics.count(name, sum, samples, libraryUnit(unit));
    }
    public void addTimeNanos(String name, long totalNanos, int samples) { metrics.time(name, totalNanos, samples); }
    public void addLevel(String name, double sum, MetricUnit unit, int samples) {
        metrics.level(name, sum, samples, libraryUnit(unit));
    }
    public void addProperty(String name, Object value) { metrics.property(name, value.toString()); }
    public MetricsWriter newChild() { return new LibraryWriter(metrics.child()); }
    public MetricsWriter newChild(MetricsGroup group) {
        return new LibraryWriter(metrics.child(group.name(), group.attributes()));    // both identify the group
    }
    public MetricsWriter newUnitOfWork() { return new LibraryWriter(library.newMetrics()); }
    public void close() { metrics.close(); }
    public <T> T unwrap(Class<T> type) { return type.isInstance(metrics) ? type.cast(metrics) : null; }
}

Server.builder()
        .addService(service)
        .metricsFactory(() -> new LibraryWriter(library.newMetrics()))
        .build();

// In a handler: write as always, or take the library's object for code that wants it.
context.metrics().addCount(ITEMS, input.items().size());
LibraryMetrics metrics = context.metrics().unwrap(LibraryMetrics.class);
```

`LibraryMetrics`, `library` and `libraryUnit(...)` stand for the other library's object, the library, and the
conversion of a `MetricUnit` to one of its units.

The server stands between the application and the factory's writer, so that each side can be promised
something whatever the other does:

- **To the application**, everything under "Things to know" that is not about records: the request's unit is
  on loan, any thread may write, late writes are dropped, event streams keep it open, a child is the
  application's to close, and a child that is left open is closed by the server once the grace period is over.
- **To the writer:** it is never called by two threads at once, never from inside one of its own calls, and
  never after its `close()`, which the server calls exactly once for every unit `open()` returned, whatever
  happens to the request. A child it returns from `newChild()` is treated the same way and is closed when the
  application closes it, or by the server when the grace period is over. `newUnitOfWork()` is never called on
  it: for a unit of work of its own the server calls the factory. A property value arrives as a `String` or a
  boxed primitive.
- **A factory or a writer that fails costs the request nothing but its metrics.** What it throws, to the
  server or to the application's own calls, is logged and goes no further: the first failure of a unit's
  calls, and separately a `close()` or an `Incomplete` mark that fails. So in this mode an argument a writer
  cannot take is a log line, not an exception in the handler. What the application's own code throws while an
  argument is prepared, a property value's `toString()` for one, is still the caller's.

What stays with the implementation: two requests, or a unit and its child, are written at the same time, so
whatever they share must be safe for that; a write must return promptly and must not call back into a writer
the server handed out; `open()` returns a new unit each time (or `MetricsWriter.disabled()` to leave a request
out); and what `unwrap` hands out is used on the library's own terms, outside all of the above.

What is different from a record:

- **The server writes its entries once, when the request is over**, after `readAfterExecution`. While the
  request runs the unit holds only what the application wrote: no `RequestId`, no `Operation`. A child that
  should carry the request's id is given it by the application (`child.addProperty("RequestId",
  context.requestId())`).
- **What becomes of two writes under one name is the library's rule.** The server writes last; where a
  property replaces, its value stands.
- **What a child is, is the writer's rule.** Make it the rule of a record, so that the same handler reports
  the same either way: a child writes to the request's own report, and the report is made when the request's
  unit and every child have been closed. A library in which a report waits for its contributors does this by
  itself.
- **The request's unit stays open while a child is open.** The server writes its entries when the request has
  ended, as always, but does not call `close()` on the request's unit until the last child has been closed.
  The application's own writes to the request's unit are dropped from the end of the request, as with a
  record.
- **A child that is left open** is ended by the server once the grace period is over (at once, with a grace
  period of zero). The server first tries to write the property `Incomplete` = `true`
  (`ServerMetrics.INCOMPLETE`) to the request's unit; then it ends the children that are still open, one
  after the other, and closes the request's unit. This is not one moment for all of them: a child takes
  writes until the server ends it, a call that is under way finishes, and a child's own `close()` may finish
  after the request's unit has been closed. The mark means that a child's unit had not finished closing when
  the server gave up waiting. With
  sinks a record says the same with `isComplete()`.
- **This reaches children made through the writer.** A contributor the application makes on the library's own
  object, the one `unwrap` gave it, never passes the server. If that is left open, the library does what it
  does; with one in which a report waits for its contributors, the report is not made.
- **`newChild()` on a unit that has ended gives the writer that records nothing**, and so it does once the
  grace period is over. `newUnitOfWork()` works at any time.
- **An abandoned unit** has the property `Abandoned` and what the application wrote, and no request id.
- **`unwrap(MetricsRecord.class)` is null**, unless a record is what the factory's writer has underneath.
- A server has sinks or a factory, not both: the builder refuses the two together. `addMetricKeys` means
  nothing to a factory.

The API is the `metrics` module, which depends on nothing but the JDK.

## Authentication

Operations whose model gives them an auth scheme are authenticated before their input is parsed. Register an
`Authenticator` per scheme with `addAuthenticator(...)`. If an operation requires a scheme that has no
authenticator, `build()` fails; call `disableAuthentication()` to serve such a service without authentication.

A scheme has one authenticator, and a server has one authorizer (`authorizer(...)`) and at most one metrics
factory (`metricsFactory(...)`). Giving the same object again changes nothing; **a second, different one fails
the build**, naming both calls. `authorizer(null)` means none; after an authorizer was given it is an error
too: nothing on the builder takes a value back.

```text
Cannot build server: 2 different authorizers were given
  app/authorizer-2   ServerBuilder.authorizer (declaration 2), com.example.RoleAuthorizer
  app/authorizer-5   ServerBuilder.authorizer (declaration 5), com.example.TenantAuthorizer
  A server has one authorizer, and a second call does not replace the first. Remove one of the calls.
```

## Limits and timeouts

On by default: 16 KB for the request line and headers, 8 MB for a buffered request body, a 60 second idle
timeout, a 30 second read timeout for a request that has started to arrive, and a cap on open connections. All
are settings on `Server.builder()`. Shutdown stops accepting, lets requests in flight finish within
`shutdownGracePeriod`, then closes what is left.

A buffered request body can be at most what one array holds, 2 GB less a few bytes, whatever
`maxRequestBodyBytes` is set to: a longer one is answered with 413. A streaming input on the built-in engine
has no such limit; the Netty engine buffers every body, so there the limit applies to all of them.

Before any of the body has arrived, a declared length justifies an array of at most 64 KB. Every array
beyond that is sized from what has been received: four times that, or the declared length as soon as that is
less than a quarter more, so less than five times what the peer has sent. That includes the first array when
more than 64 KB of the body arrived with the head. A body without a declared length doubles. This bounds the
array being filled; while it is regrown the one before it is alive too.

### Response buffers

A buffered response body of 1 KB or more may stay in the serializer's pooled buffer until the transport has
read it, instead of being copied into an array of its own first. Whether it does is decided from the size of
the operation's previous response, so the first large response of an operation is still copied. An
application cannot see the difference. An interceptor that is shown a buffered response
(`readAfterSerialization`, `modifyBeforeTransmit`, `readBeforeTransmit`, `readAfterTransmit`) is always given
an array that it may keep, and an operation with such an interceptor is not pooled at all. Streaming and
event-stream responses, `@httpPayload` members and responses serialized by the Jackson JSON provider are not
pooled either.

A `ServerExchange` implementation must read the buffer it is given before `respond` returns and keep nothing
of it, as the built-in engines and `InProcessExchange` do: the memory belongs to another request afterwards.

## The built-in engine

`tls(SSLContext)` turns on TLS. Over TLS, HTTP/2 or HTTP/1.1 is chosen by ALPN; without TLS, a connection that
opens with the HTTP/2 preface is HTTP/2 ("prior knowledge") and any other is HTTP/1.1. HTTP/2 streams each run on
their own virtual thread; the connection's thread only reads frames and never waits on a stream.

Each connection runs on its own virtual thread, which reads a request, runs the pipeline and the handler, and
writes the response, with no hand-off to another thread.

On Linux the engine registers each socket once with its own epoll poller threads, which unpark the connection's
thread directly. Elsewhere it uses JDK sockets, and blocked threads are woken by the JDK's poller. Two system
properties change this:

| Property | Default | Meaning |
|---|---|---|
| `smithy.java.server.http.transport` | `auto` | `jdk` forces JDK sockets; `epoll` fails at start if epoll is not available. |
| `smithy.java.server.http.epollShards` | `2` | Number of epoll poller threads. More did not raise throughput when measured, and made p99 worse. |

Timeouts are enforced by a sweeper once a second rather than by a timer per read, so they are accurate to about
a second.

## Testing without sockets

```java
ServerPipeline pipeline = ServerPipeline.create(Server.builder().addService(service).toConfig());
HttpResponse response = InProcessExchange.call(pipeline, httpRequest);
```

If the server's plugins contribute lifecycles, a pipeline on its own would never start them, and
`ServerPipeline.create` refuses the configuration. `InProcessServer` starts them, gives the pipeline, and stops
them when it is closed:

```java
try (InProcessServer server = InProcessServer.start(Server.builder().addService(service).toConfig())) {
    HttpResponse response = InProcessExchange.call(server.pipeline(), httpRequest);
}
```

`toConfig()` resolves what `build()` resolves: a feature the model declares needs its provider on the test's
classpath, and a service generated for a policy needs that policy, or a stand-in given in an explicit
environment (`resolve(PluginEnvironment.isolated(plugins, policyProviders)).config()`).

This runs the whole pipeline, including protocol serde and interceptors, on the calling thread. A request body
that is already in memory is handed to the handler as it is, so the caller must not change it afterwards; one
that is a stream is read up to the limit for a buffered body and one byte more, which is how a body over the
limit is found. A buffered response body is a copy of the caller's own; a streamed one is handed over unread.
