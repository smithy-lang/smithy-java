### dynamic-client
Provides a dynamic client that can be used without code generation. 

The dynamic client can load Smithy models at runtime, convert them to a schema-based client, 
and call a service using `Document` types as input and output. 

### Example usage 
```java 
// (1) Load up a model
var model = Model.assembler()
    .addImport("/path/to/model.json")
    .assemble()
    .unwrap();

// (2) Which service to call
var shapeId = ShapeId.from("com.example#CoffeeShop");

// (3) make the client and manually wire up the protocol, transport, etc.
var client = DynamicClient.builder()
    .service(shapeId)
    .model(model)
    .protocol(new RestJsonClientProtocol(shapeId))
    .transport(new JavaHttpClientTransport())
    .endpointResolver(EndpointResolver.staticEndpoint("https://api.cafe.example.com"))
    .build();

// (4) Input is defined using a document that mirrors what you'd see in the Smithy model.
var input = Document.createFromObject(Map.of("coffeeType", "COLD_BREW"));

// (5) "call" is used to send the input to an operation by name, and it returns a document too.
var result = client.call("CreateOrder", input).get();

System.out.println(result);
```

### Waiters and paginators
Waiters modeled with the `smithy.waiters#waitable` trait and operations modeled with the `paginated` trait can be
used by name:

```java
// Wait for a modeled waiter, converting the input to the operation's input structure
var result = client.waiter("OrderReady").waitFor(Map.of("id", "1234"), Duration.ofMinutes(5));
System.out.println(result.expectOutput());

// Paginate an operation. Service-level paginated settings are merged with the operation's.
for (var page : client.paginate("ListOrders", Map.of("status", "OPEN"))) {
    System.out.println(page.getMember("orders"));
}
```

### Protocol selection
If no protocol is set, the client picks one from the protocol traits applied to the service that have an
implementation on the classpath. When more than one is available, the protocols in the protocol priority list come
first, in list order, followed by the other protocols ordered by shape ID. The choice never depends on the order
protocol implementations are discovered.

The dynamic client has no protocol priority list of its own, so without one the protocols are only ordered by shape
ID. Plugins can supply a list: when `aws-client-core` is on the classpath, `AwsProtocolPriorityPlugin` supplies the
order AWS SDKs use for services with the `aws.api#service` trait. A list set with `protocolPriority` takes precedence
over a list supplied by a plugin:

```java
var client = DynamicClient.builder()
    .model(model)
    .protocolPriority(List.of(ShapeId.from("aws.protocols#restJson1")))
    .build();
```

The default order may change between releases. To always use a specific protocol, set it explicitly with `protocol`,
which takes precedence over any priority list.
