## server-netty

> [!WARNING]
> This is a developer-preview module and may contain bugs. No guarantee is made about API stability.
> This module is not recommended for production use.

Netty-based engine for the Smithy Java server: the same request pipeline as the default engine, with Netty event
loops owning sockets and HTTP/1.1 framing. Select it with `Server.builder().engine("netty")`. See the
[server README](../README.md).
