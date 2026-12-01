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


## Metrics

Every request is one unit of work with one `MetricsRecord`. The server writes what it measured into it, the
handler and the interceptors write into the same record through `RequestContext.metrics()`, and when the request
ends the record goes to the sinks registered on the builder. Access logs, metrics and tracing are sinks.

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
try (var call = metrics.newChild()) {                         // a unit of work of its own, delivered on its own
    call.addProperty("Dependency", "Payments");               // a name works wherever a key does
    payments.charge(input);
}
```

A key (`CountKey`, `TimeKey`, `LevelKey`, `PropertyKey`) is the name of a metric as a constant that also fixes
its kind and its unit. Writing with a key and writing with its name reach the same entry, so the two can be
mixed, and a sink reads either way. Prefer keys: the name is spelled once, a second unit for the same metric
fails when the class that declares it loads instead of on some request, and the record finds the entry without
hashing or comparing a string. Keys are never freed, so a name that is made from data (one per customer) is
written by name.

```java
MetricsSink accessLog = record -> {
    if (record.parent() != null || record.find(ServerMetrics.TIME) == null) {
        return;                                               // a child, or a request the pipeline gave up on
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
```

A sink reads single entries by key or by name, as above, or all of them with `record.forEach(visitor)` or
`record.metrics()`; that is all a bridge to another metrics system has to do. The visitor is given names:
the server's entries first, then the registered keys, then everything else in the order it was first written.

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
`Operation` and `Protocol` once it is routed, so a sink given a child can find them on `record.root()` while the
request is still running.

Things to know:

- **Without a sink nothing is measured.** `context.metrics()` is then `MetricsRecord.disabled()`, on which every
  call returns at once, so code that records needs no check. The arguments of a call are still computed; guard an
  expensive one with `metrics.isEnabled()`.
- **The record is on loan.** The server closes it, after the response has been sent and `readAfterExecution` has
  run; an interceptor can still add to it in `readAfterExecution`. Calling `close()` on it does nothing.
- **Any thread may write to it** until it is closed. Later writes are dropped, without an error.
- **Reserved names.** A property written under one of the server's names is overwritten when the request ends. A
  count or a time adds to the server's, which is then wrong. A count in another unit than the server's is
  refused with an `IllegalArgumentException` where it is written.
- **Event streams.** The record stays open for as long as the response lasts: it closes when the output stream
  has ended and the exchange is over, so a thread that writes events may record as it goes. The life of the
  stream is in `TransmitTime`, not `HandlerTime`. A thread that carries on after the response has ended takes a
  record of its own with `context.metrics().newChild()` while the request is running, and closes it when it is
  done. (`InProcessExchange` hands a streamed response over unread, so there the record closes at that point.)
- **A sink gets a request's record on the request's thread**, after the exchange has ended. It gets a child on
  whichever thread closes the child, whenever that is, which can be while the request is still running. A sink
  that throws is logged and does not affect the request or the other sinks.
- **`Time` is the exchange**, from its start to its termination. It does not include `readAfterExecution`;
  `record.duration()`, from the record's opening to its closing, does.
- **An abandoned record.** If something fails outside the pipeline's error handling, the request's record is
  still delivered, with the property `Abandoned` and without outcome, status or times; if it failed before it
  had a request id, without that too.
- **Not recorded:** the caller's identity, headers and the query string (add what you may log from an
  interceptor), and requests the engine refuses before they reach the pipeline, such as an unparseable request
  line or headers over the limit.

The API is the `metrics` module, which depends on nothing but the JDK.

## Authentication

Operations whose model gives them an auth scheme are authenticated before their input is parsed. Register an
`Authenticator` per scheme with `addAuthenticator(...)`. If an operation requires a scheme that has no
authenticator, `build()` fails; call `disableAuthentication()` to serve such a service without authentication.

## Limits and timeouts

On by default: 16 KB for the request line and headers, 8 MB for a buffered request body, a 60 second idle
timeout, a 30 second read timeout for a request that has started to arrive, and a cap on open connections. All
are settings on `Server.builder()`. Shutdown stops accepting, lets requests in flight finish within
`shutdownGracePeriod`, then closes what is left.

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

This runs the whole pipeline, including protocol serde and interceptors, on the calling thread.
