## client-waiters
Provides the core runtime functionality for [Waiters](https://smithy.io/2.0/additional-specs/waiters.html#waiters). 

Waiters are a client-side abstraction used to poll a resource until a desired state is reached, 
or until it is determined that the resource will never enter into the desired state.

### Usage
A Waiter can be manually created using:
```java
// Create a waiter with a single failure acceptor
var waiter = Waiter.builder(client::getFoosSync)
    .failure(Matcher.output(o -> o.status().equals("FAILED")))
    .build();
// Wait for up to 2 seconds for waiter to complete
waiter.wait(input, Duration.ofSeconds(2));

// Or get the result of the wait, including the output of the final poll
WaiterResult<GetFoosOutput> result = waiter.waitFor(input, Duration.ofSeconds(2));
GetFoosOutput output = result.expectOutput();

// Options override the waiter's backoff strategy and override config for a single wait
waiter.waitFor(input, WaitOptions.builder().maxWaitTime(Duration.ofMinutes(1)).build());
```

`WaiterResult.output()` is `null` when the waiter succeeded because an acceptor matched an error, such as a
`NotFound` error for a waiter that waits for a resource to be deleted.

Waiters can also be code generated for your client based on the presence of the `smithy.waiters#waitable` trait.
To code generate waiters see: [waiter-integration](../../codegen/integrations/waiters-codegen)

