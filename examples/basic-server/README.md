## Example: Basic Service
A small HTTP server built from a service model, with the things most servers add to one.

A Smithy model for a `BeerService` generates a `BeerService` interface with a method for each operation. The
example implements it, and serves it over the `restJson1` protocol. Around that it shows:

| What | Where |
|---|---|
| The service: an implementation of the generated interface, and the same from a handler per operation | `BasicServerExample` |
| An interceptor with a name and a place among the others | `BasicServerExample.SlowCallWarning` |
| A plugin that contributes an interceptor and a rule about where it goes | `TimingPlugin` |
| A feature the application enables by name, provided by a plugin found on the classpath, with a start and stop hook and a metrics sink | `AccessLogPlugin` |
| A feature the model declares with a trait of its own (`@audited` in `model/main.smithy`) | `AuditPlugin` |
| A policy that the generated service states by id (`"policy"` in `smithy-build.json`) and that requires a plugin | `ExamplePolicy`, `ServedByPlugin` |
| A value one plugin leaves in the request's attributes for others to read, which only it can set | `TimingPlugin.CALL_STARTED`, read in `AuditPlugin` |
| Metrics: a count the handler adds to the request's record, read by the access log | `Fridge.addBeer`, `AccessLogPlugin` |
| A test of what the server binds and in which order, without starting it | `PluginOrderTest` |

When it starts, the server prints its assembly report: what is bound at each point of a request, in what order,
and what decided that order.

### Usage
To use this example as a template, run the following command with the [Smithy CLI](https://smithy.io/2.0/guides/smithy-cli/index.html):

```console
smithy init -t basic-server --url https://github.com/smithy-lang/smithy-java
```

Or

```console
smithy init -t basic-server --url git@github.com:smithy-lang/smithy-java.git
```

To run the server, run the following from the root of the project:

```console
gradle run
```

This will start the server running on port `8080`.

You can use curl to make a call to the service. For example, you can add a beer as follows:

```console
curl -H "content-type: application/json" -d '{"beer":{"name": "wit", "quantity":2} }' -X POST localhost:8080/add-beer
```

And get the beer using:

```console
curl -H "content-type: application/json" -d '{"id": 1 }' -X POST localhost:8080/get-beer
```
