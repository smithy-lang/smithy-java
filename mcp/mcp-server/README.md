## mcp-server

> [!WARNING]
> This is a developer-preview module and may contain bugs. No guarantee is made about API stability.
> This module is not recommended for production use.

Provides Model Context Protocol (MCP) server support for Smithy Java, enabling MCP server generation from Smithy models.

## Creating a standard input/output server

Generated Smithy services can be exposed directly:

```java
var mcpServer = StdioMcpServer.builder()
        .stdio()
        .name("employee-server")
        .version("1.0.0")
        .addService("employees", employeeService)
        .build();

mcpServer.start();
mcpServer.awaitCompletion();
```

For applications that need to share execution across transports, construct the
transport-independent engine separately:

```java
var engine = McpEngine.builder()
        .name("employee-server")
        .addService("employees", employeeService)
        .build();

var stdioServer = StdioMcpServer.builder()
        .stdio()
        .engine(engine)
        .build();
```

Builder-managed services and a prebuilt engine are mutually exclusive.

## Architecture and extension points

The implementation is split into a blocking, transport-independent `McpEngine`,
typed sealed `McpCall` and `McpOutcome` hierarchies, declarative per-version
protocol profiles, an immutable-snapshot source aggregator, and transport adapters:

- `StdioMcpServer` exposes an engine over newline-delimited JSON-RPC and executes
  requests on virtual threads.
- `McpHttpHandler` adapts decoded Streamable HTTP requests.
- `HttpMcpClient` and `StdioMcpClient` are blocking remote clients intended to
  run naturally on virtual threads.
- `McpExtensionMethod` adds typed custom methods without modifying the built-in
  protocol dispatch.
- `ExtensionMcpProtocol` is the open branch of the sealed `McpProtocol`
  hierarchy for externally implemented protocol versions.

Unsupported operations default to JSON-RPC method-not-found responses. A new
built-in protocol revision is added as one immutable method/feature declaration,
and the exhaustive version switch makes an incomplete registration fail at compile
time.

## Adding a protocol

Implement `ExtensionMcpProtocol` and override only the behavior that differs from
the defaults:

```java
public final class FutureProtocol implements ExtensionMcpProtocol {
    private static final McpProtocolId ID = McpProtocolId.of("2099-01-01");

    @Override
    public McpProtocolId id() {
        return ID;
    }

    @Override
    public Set<McpMethod.Standard> supportedMethods() {
        return Set.of(
                McpMethod.Standard.INITIALIZE,
                McpMethod.Standard.PING,
                McpMethod.Standard.TOOLS_LIST,
                McpMethod.Standard.TOOLS_CALL);
    }

    @Override
    public McpProtocolFeatures features() {
        return new McpProtocolFeatures(true, true, false, false, false);
    }

    @Override
    public int initializationPriority() {
        return 100;
    }
}
```

`initializationPriority` is considered only for stateful protocols that support
`initialize`. Higher priorities are preferred when a client requests an unknown
or stateless version. Equal highest priorities fail engine construction rather
than making fallback depend on registration order.

Register it directly:

```java
var engine = McpEngine.builder()
        .addProtocol(new FutureProtocol())
        .build();
```

Or publish it through Java's service-provider mechanism:

```java
public final class FutureProtocolProvider implements McpProtocolProvider {
    @Override
    public Collection<? extends ExtensionMcpProtocol> protocols() {
        return List.of(new FutureProtocol());
    }
}
```

Register the provider class in:

```text
META-INF/services/software.amazon.smithy.java.mcp.server.McpProtocolProvider
```

Built-in protocols, discovered providers, and builder registrations share one
immutable registry. Duplicate identifiers fail engine construction. This ensures
that upgrading to a release that implements a previously external protocol does
not silently change behavior. Use `overrideProtocol` only when replacement is
intentional:

```java
var engine = McpEngine.builder()
        .overrideProtocol(new FutureProtocol())
        .build();
```

`discoverProtocols(false)` disables service-provider discovery. Programmatically
registered protocols remain enabled.

## Remote pagination

Remote tool and prompt listings are lazy. `McpRemoteClient.listTools()` and
`listPrompts()` return an `McpPage` containing the current items and an optional
continuation. Fetching the continuation performs exactly one additional upstream
request:

```java
var page = remoteClient.listTools();
process(page.items());

while (page.nextPage().isPresent()) {
    page = page.nextPage().orElseThrow().fetch();
    process(page.items());
}
```

This makes aggregation explicit for direct client users. When a remote client is
attached to an MCP engine, the engine translates each continuation into an opaque
downstream `nextCursor`. It does not eagerly drain the remote listing. Descriptors
from pages already requested are retained for tool and prompt dispatch, while a
fresh listing still starts from the cached first page. This favors availability
over immediate removal: if an upstream deletes an item from a later page, the
previously advertised descriptor can remain dispatchable until pagination reaches
and reconciles that page again.

`ToolFilter` is enforced for both `tools/list` and `tools/call`; a tool hidden
from discovery cannot be invoked by name through the same engine.

The engine forwards the active protocol to remote listings. Stateless requests
include their required `_meta` fields on every page, so modern-only upstream
servers do not depend on a legacy initialization handshake. If a remote does not
support stateless discovery, the engine initializes that remote independently
using the proxy server's identity and the highest-priority compatible stateful
protocol.

## Forwarding remote server requests

A remote MCP server can itself send an id-bearing request back to the client
during an exchange (for example `elicitation/create`, asked while a tool call is
in flight). When this engine aggregates remotes behind `StdioMcpServer`, it
forwards such a request out to the outer client and relays the answer, scoped
to the exact outer session whose call is in flight: a `tools/call` or
`prompts/get` binds that one session's sender and advertised capabilities for
the duration of the forwarded exchange, so a shared `McpEngine` serving several
outer connections (or an engine with both a stdio and an HTTP transport bound)
never routes one session's server request, or its answer, through another's.
Forwarding is further gated two ways before it ever reaches that session:

- Only a capability the outer session actually advertised during its own
  `initialize` call is honored (`elicitation/create` requires `elicitation`,
  and so on); stdio advertises what its client sent, a one-shot HTTP
  request/response never advertises anything, since it cannot deliver an
  unsolicited request back to that client at all.
- Only a remote whose transport can actually relay a server-initiated request
  is ever told the outer session's capabilities in the first place.
  `HttpMcpClient` parses one out of its SSE stream and can; `StdioMcpClient`
  has no such mechanism and is never advertised elicitation, sampling, or
  roots, since the subprocess would have no way to honor a request it would
  then send.

A request for an unadvertised or unrelayable capability fails closed with a
JSON-RPC error instead of hanging. The outer client's answer is posted back to
the remote over the same Streamable HTTP endpoint, MCP session, protocol
version, and signer or auth scheme captured when that exchange's SSE stream
opened, not whatever the client's session happens to be when the answer
arrives: a concurrent exchange that recovers or renegotiates the shared
client's session while this one is still waiting cannot redirect its response
POST. `StdioMcpServerBuilder.serverRequestTimeout` bounds how long a forwarded
request waits for that answer (default 5 minutes); an outer client that never
responds, disconnects, or shuts down fails the pending request closed instead
of leaving the remote waiting indefinitely.

## HTTP parameter headers

Annotate a Smithy input member with `smithy.ai#mcpHeader` to mirror that value in
an `Mcp-Param-*` HTTP header. The trait must be retained as a Java runtime trait
when generating the service:

```json
{
  "runtimeTraits": [
    "smithy.ai#mcpHeader"
  ]
}
```

The MCP integration and conformance build include this setting. Projects invoking
Smithy Java code generation directly must add it to their codegen settings.

## Cache hints

Stateless cacheable results default to `ttlMs: 0` and `cacheScope: "private"`.
Configure a different default or override individual methods with an immutable
cache policy:

```java
var cachePolicy = McpCachePolicy.builder()
        .hint(
                McpMethod.Standard.TOOLS_LIST,
                new McpCacheHint(30_000, McpCacheScope.PUBLIC))
        .build();

var engine = McpEngine.builder()
        .cachePolicy(cachePolicy)
        .build();
```

Use `McpInterceptor` to observe or replace immutable calls and outcomes. To
reject a call with a client-visible JSON-RPC error, throw `McpProtocolException`
from an interceptor hook. Other runtime exceptions are logged and returned as a
sanitized `-32603 Internal error`.

Custom method implementations use `McpExtensionMethod<P>` and are registered
with `McpEngine.Builder.addExtension`. Its outbound `encode` operation defaults
to `UnsupportedOperationException`, so inbound-only extensions implement only
decoding and execution.

The module supports protocol revisions through `2026-07-28`. Run the official
Model Context Protocol conformance scenarios with:

```console
./gradlew :mcp:mcp-server:conformance
```

The conformance task requires Node.js and invokes the pinned
`@modelcontextprotocol/conformance` package.
