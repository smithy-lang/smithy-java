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
| `server-api` | What generated code and applications use: `Service`, `OperationHandler`, `RequestContext`, `Server`, `ServerInterceptor`, authentication and observer interfaces. |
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

For access logs, metrics and tracing, register a `RequestObserver`: it gets one record per request with the
outcome and per-phase timings.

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
