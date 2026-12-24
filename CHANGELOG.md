# Change Log

## Unreleased

### Features

* Changed dynamic clients to evaluate an `endpointBdd` trait directly
  instead of compiling it to bytecode first. Creating the endpoint resolver
  is about 120 times faster (2 µs instead of 245 µs for S3), and resolving
  endpoints is as fast as before. Added
  `RulesEngineBuilder.createResolver(EndpointBddTrait)` to create such a
  resolver.
  ([#1496](https://github.com/smithy-lang/smithy-java/pull/1496))
* Dynamic clients that evaluate an `endpointBdd` trait no longer set
  `RulesEngineSettings.BYTECODE`, and a `BddTraceSink` does not trace
  them. If a condition or result in the trait
  calls a function that no rules engine extension registers, the first
  resolution that reaches it fails with `RulesEvaluationError`. Previously
  this failed when the client was built.
  ([#1496](https://github.com/smithy-lang/smithy-java/pull/1496))
* Changed rules that compare against an empty string literal to compile to
  the faster `SUBSTRING_EQ` and `STRING_EQUALS_REG_CONST` instructions. The
  bytecode for such rules changes, but resolution results do not.
  ([#1496](https://github.com/smithy-lang/smithy-java/pull/1496))
* Changed `uriEncode` in the rules engine to return its input unchanged
  when nothing needs encoding.
  ([#1499](https://github.com/smithy-lang/smithy-java/pull/1499))
* Changed `aws.parseArn` to cut each ARN field out once instead of
  splitting the resource twice. Results are unchanged.
  ([#1499](https://github.com/smithy-lang/smithy-java/pull/1499))
* Changed the rules engine to test substring conditions inline in the
  BDD walk, check host labels and unreserved path values a word at a time,
  and join a URL template's checked parts directly. Results are unchanged.
  ([#1499](https://github.com/smithy-lang/smithy-java/pull/1499))
* Changed the rules engine to walk the BDD through linked node objects,
  created the first time each edge is followed, instead of indexing into
  the node table. Resolution is about 5% faster for `endpointBdd` traits
  and for bytecode; results are unchanged.
  ([#1499](https://github.com/smithy-lang/smithy-java/pull/1499))
* Changed the rules engine to avoid lambdas, and to lower expressions with
  an enum switch instead of a type-pattern switch, on the path of a
  program's first resolution: each lambda and type-pattern switch
  generates a class the first time it runs. The first resolution in a
  fresh JVM is about
  12% faster from precompiled bytecode and 10% faster from an
  `endpointBdd` trait.
  ([#1499](https://github.com/smithy-lang/smithy-java/pull/1499))

* Added named credential sources (`SourceIdentityProvider`),
  `IdentityChain.createForProfile` for selecting a profile explicitly,
  `ChainAssemblyException`, and `IdentityResolver.isInvalidationSupported()`
  to the modular credential chain.
  ([#1490](https://github.com/smithy-lang/smithy-java/pull/1490))

### Bug Fixes

* Fixed endpoint resolution failing with "Host must be lowercase" when a
  rule puts uppercase input, such as a resource ID taken from an ARN, into
  the endpoint host. Uppercase ASCII letters in endpoint hosts are now
  lowercased. This fixes Kinesis queue endpoints.
* Fixed endpoint URLs where one literal ends the host and starts the path,
  like `https://{Label}.example.com/path`, putting the whole URL in the host
  and failing with "Invalid character in host".
* Fixed generated clients to keep the endpoint rules context traits
  (`contextParam`, `staticContextParams` and `operationContextParams`) on
  their schemas when the service has endpoint rules, so they resolve the same
  endpoint parameters as a dynamic client.
  ([#1517](https://github.com/smithy-lang/smithy-java/pull/1517))
* Fixed the modular credential chain to use a profile's `role_arn` instead
  of the same profile's static or session keys. A `role_arn` with
  `web_identity_token_file` now uses web identity. If STS isn't installed,
  the chain now reports the missing `aws-credentials-sts` module instead
  of signing with the keys.
  ([#1490](https://github.com/smithy-lang/smithy-java/pull/1490))
* Fixed invalid assume-role source paths (cycles, missing source profiles,
  and self-references without keys) to fail when the client is built
  instead of on the first request. They now throw
  `ChainAssemblyException`, which extends `IllegalStateException`.
  ([#1490](https://github.com/smithy-lang/smithy-java/pull/1490))
* Fixed assume-role `source_profile` references to profiles that use
  `credential_process`, which previously failed.
  ([#1490](https://github.com/smithy-lang/smithy-java/pull/1490))
* Fixed expired-credential handling to follow the Credential Refresh and
  Retry SEPs. An `ExpiredToken` or `ExpiredTokenException` error that the
  operation doesn't model now invalidates the credentials and retries the
  request with refreshed ones. Previously the request was never retried.
  Modeled errors with these codes, and `InvalidToken` errors, no longer
  trigger invalidation.
  ([#1490](https://github.com/smithy-lang/smithy-java/pull/1490))
* Removed the `aws-credentials-imds` dependency from
  `aws-credentials-sts`. Applications that rely on EC2 instance metadata
  credentials, including `credential_source = Ec2InstanceMetadata`, must
  now depend on `aws-credentials-imds` directly.
  ([#1490](https://github.com/smithy-lang/smithy-java/pull/1490))
* Fixed a `NullPointerException` when serializing a document read from
  CBOR that has a null map value. The MCP server hit this for any tool
  whose RpcV2 CBOR output had a null inside a document member.
  ([#1503](https://github.com/smithy-lang/smithy-java/pull/1503))
* Fixed identity resolver lookup to always use the last registered
  matching resolver. An exact identity-type match no longer wins over a
  later resolver for a subtype, so a request override such as
  `IdentityResolver.of(credentials)` is no longer ignored in favor of the
  client's default credential chain.
  ([#1516](https://github.com/smithy-lang/smithy-java/pull/1516))
* Fixed a `NullPointerException` when a `DynamicClient` detects the AWS
  Query or EC2 Query protocol from the model. Protocol detection now
  passes the service shape's `version`, like generated clients do.
  ([#1514](https://github.com/smithy-lang/smithy-java/pull/1514))
* Fixed client interceptor error handling to follow the SRA. An error
  from a hook, identity resolution, endpoint resolution or signing in an
  attempt now runs `modifyBeforeAttemptCompletion` and `readAfterAttempt`,
  lets the retry strategy decide whether to retry, and then runs
  `modifyBeforeCompletion` and `readAfterExecution`. An error before the
  retry loop now runs `modifyBeforeCompletion` and `readAfterExecution`.
  Hook errors after a response is received are no longer wrapped in
  `TransportException`.
  ([#1502](https://github.com/smithy-lang/smithy-java/pull/1502))
* Changed errors from `ClientProtocol.deserializeResponse` to reach the
  caller as returned by the completion hooks, without a `TransportException`
  wrap. A malformed response payload can now surface as a
  `SerializationException`, so callers can tell a decoding failure from a
  transport failure. Code that caught `TransportException` for these errors
  must catch the new type.
  ([#1502](https://github.com/smithy-lang/smithy-java/pull/1502))
* Fixed a failure to acquire the initial retry token to run
  `modifyBeforeCompletion` and `readAfterExecution` once.
  ([#1502](https://github.com/smithy-lang/smithy-java/pull/1502))
* Fixed calls with an input event stream to not retry once the event stream
  writer has started activation. Before, a retry failed with an
  `IllegalStateException` from the writer that replaced the original error.
  Failures before activation are still retried.
  ([#1502](https://github.com/smithy-lang/smithy-java/pull/1502))
* Fixed retries to start from the request the failed attempt started with.
  Before, a retry reused the request as changed by that attempt's signing
  and `modifyBeforeTransmit`. Each attempt now starts from an unmodifiable
  request (copy-on-write, through `MessageExchange.unmodifiableRequest`),
  so a hook, signer or protocol step that changes the request in place no
  longer changes the request the retry starts from. For example, a retry
  against an endpoint with a path no longer sends the path twice.
  ([#1502](https://github.com/smithy-lang/smithy-java/pull/1502))
* A failure in an interceptor before deserialization now gives completion
  hooks the latest response and closes any abandoned response bodies before a
  retry or return. An already consumed, non-replayable request body blocks a
  retry and preserves the original failure.
  ([#1502](https://github.com/smithy-lang/smithy-java/pull/1502))
* Read interceptor hooks now invoke every registered interceptor even if one
  throws. The last exception is propagated, and earlier exceptions are
  suppressed or logged when suppression is disabled.
  ([#1502](https://github.com/smithy-lang/smithy-java/pull/1502))
* Fixed `Document` equality to be symmetric. Core, JSON, CBOR, and dynamic
  documents now all compare type and value and ignore schemas, and equal
  documents have the same hash code. Core documents with different
  schemas but the same type and value are now equal.
  ([#1506](https://github.com/smithy-lang/smithy-java/pull/1506))
* Fixed `close()` on the CBOR deserializer throwing "Unexpected CBOR
  content at end of object" after every successful read. It now succeeds
  when the root value is fully consumed and throws only when content
  remains.
  ([#1520](https://github.com/smithy-lang/smithy-java/pull/1520))
* The CBOR codec's `deserializeShape` now rejects payloads that have
  content after the root value, such as a second CBOR item. Previously the
  extra bytes were ignored.
  ([#1520](https://github.com/smithy-lang/smithy-java/pull/1520))

## 1.9.1 (11/18/2026)
> [!IMPORTANT]
> All client modules are considered stable.  Some modules, including
> server, CLI, and MCP, are still in developer-preview and may contain
> bugs.  No guarantee is made about their API stability. Unstable
> modules are marked with a warning in their `README.md` and with the
> `@SmithyUnstableApi` annotation in their `package-info.java`.

### Bug Fixes

* Fixed a bug in `ToStringSerializer.writeFloat`, which appended the value
 directly and rendered @sensitive floats in toString().
  ([#1459](https://github.com/smithy-lang/smithy-java/pull/1459))

## 1.9.0 (11/17/2026)
> [!IMPORTANT]
> All client modules are considered stable.  Some modules, including
> server, CLI, and MCP, are still in developer-preview and may contain
> bugs.  No guarantee is made about their API stability. Unstable
> modules are marked with a warning in their `README.md` and with the
> `@SmithyUnstableApi` annotation in their `package-info.java`.

### Features

* Added SigV4a signing for HTTP requests and event streams, with
  configurable signing region sets and auth scheme discovery for generated
  clients
  ([#1424](https://github.com/smithy-lang/smithy-java/pull/1424))

### Bug Fixes

* Fixed schemas for recursive unions being generated as structures, which
  caused code that dispatches on the schema type, such as validation, to
  treat them as structures. Validation of these unions now requires exactly
  one member to be set
  ([#1431](https://github.com/smithy-lang/smithy-java/pull/1431))
* Fixed codecs throwing exceptions such as `NullPointerException` or
  `IllegalArgumentException` instead of `SerializationException` when
  deserializing invalid input, such as a union with no members or multiple
  members set
  ([#1418](https://github.com/smithy-lang/smithy-java/pull/1418))
* Fixed generated waiters being emitted in a nondeterministic order
  ([#1428](https://github.com/smithy-lang/smithy-java/pull/1428))
* Fixed a regression from 1.7.0 where the HTTP payload serializer ignored the
  schema passed in when serializing a structure payload
  ([#1426](https://github.com/smithy-lang/smithy-java/pull/1426))

### Improvements

* Added a reference to the `bom` module to every published module so that
  Gradle aligns the versions of Smithy Java modules that come from clients
  built with different Smithy Java versions
  ([#1425](https://github.com/smithy-lang/smithy-java/pull/1425))
* Limited deserialized big integers and big decimal significands to 1,000
  digits and rejected conversions that exceed safe bounds, to prevent
  excessive CPU and memory use on untrusted input. Big decimals now use
  scientific notation when plain output would exceed 1,000 digits
  ([#1442](https://github.com/smithy-lang/smithy-java/pull/1442))
* Reduced the size of generated code by sharing operation, enum, and
  deserializer logic across shapes. For EC2, the generated JAR shrank from
  23.35 MB to 15.97 MB with 4,598 fewer classes. Added
  `ApiService.getOperation(ShapeId)` to look up an operation by shape ID
  ([#1430](https://github.com/smithy-lang/smithy-java/pull/1430))

## 1.8.0 (10/20/2026)
> [!IMPORTANT]
> All client modules are considered stable.  Some modules, including
> server, CLI, and MCP, are still in developer-preview and may contain
> bugs.  No guarantee is made about their API stability. Unstable
> modules are marked with a warning in their `README.md` and with the
> `@SmithyUnstableApi` annotation in their `package-info.java`.

### Features

* Added an opt-in `protocolVersions` option to `McpEngine.Builder` and
  `StdioMcpServerBuilder` to restrict the MCP protocol versions a server
  negotiates and advertises.
  ([#1385](https://github.com/smithy-lang/smithy-java/pull/1385))
* Added opt-in runtime generation of JSON codecs and HTTP binding serializers
  on JDK 25, with wire output unchanged and fallback to the interpreted serde
  unless strict mode is selected.
  ([#1353](https://github.com/smithy-lang/smithy-java/pull/1353), [#1358](https://github.com/smithy-lang/smithy-java/pull/1358))

### Bug Fixes

* Fixed the MCP HTTP client failing to initialize a remote server that
  answers a notification with a response body, such as `{}`. Notification
  response bodies are now ignored.
  ([#1413](https://github.com/smithy-lang/smithy-java/pull/1413))
* Fixed `DynamicClient` throwing a `ClassCastException` when an untyped
  number in a document did not match the modeled numeric type. Numbers are
  now coerced to the modeled type.
  ([#1419](https://github.com/smithy-lang/smithy-java/pull/1419))
* Fixed the MCP server forwarding remote `tools/call` and `prompts/get`
  requests in the caller's protocol version instead of the version negotiated
  with the remote server.
  ([#1386](https://github.com/smithy-lang/smithy-java/pull/1386))
* Fixed identity resolver lookup ignoring user-supplied static identities,
  such as credentials passed to `IdentityResolver.of(...)`, which caused the
  default credential chain to be used instead.
  ([#1392](https://github.com/smithy-lang/smithy-java/pull/1392))
* Fixed HTTP payload deserialization consuming the body buffer twice.
  ([#1391](https://github.com/smithy-lang/smithy-java/pull/1391))
* Fixed the MCP server dropping the variant of typed `oneOf` documents when
  applying defaults. Epoch-seconds timestamps no longer accept numeric
  strings.
  ([#1378](https://github.com/smithy-lang/smithy-java/pull/1378))
* Fixed generated `Schemas` classes exceeding the JVM 64KB method size limit
  for large models.
  ([#1382](https://github.com/smithy-lang/smithy-java/pull/1382))

### Improvements

* Improved event stream serialization and deserialization performance by
  precomputing header and payload member bindings per schema.
  ([#1380](https://github.com/smithy-lang/smithy-java/pull/1380))
* Improved endpoint resolution performance by 50-56% for representative S3
  cases by compiling endpoint rules into node trees, optimizing URI templates
  and host label validation, and reducing allocations.
  ([#1417](https://github.com/smithy-lang/smithy-java/pull/1417))
* Reduced serialization allocations by pooling output buffers. Pooled request
  bodies are released after all retry attempts complete, and reading a
  released body now throws an exception.
  ([#1410](https://github.com/smithy-lang/smithy-java/pull/1410))
* Improved client request pipeline performance, including SigV4 signing,
  auth scheme property merging, HTTP header updates, retry token bucket
  lookups, debug logging, user agent handling, interceptor dispatch, and
  schema member target resolution.
  ([#1409](https://github.com/smithy-lang/smithy-java/pull/1409),
  [#1408](https://github.com/smithy-lang/smithy-java/pull/1408),
  [#1406](https://github.com/smithy-lang/smithy-java/pull/1406),
  [#1405](https://github.com/smithy-lang/smithy-java/pull/1405),
  [#1404](https://github.com/smithy-lang/smithy-java/pull/1404),
  [#1403](https://github.com/smithy-lang/smithy-java/pull/1403),
  [#1402](https://github.com/smithy-lang/smithy-java/pull/1402),
  [#1401](https://github.com/smithy-lang/smithy-java/pull/1401),
  [#1400](https://github.com/smithy-lang/smithy-java/pull/1400))
* Improved ASCII string encoding and decoding performance in the CBOR, JSON,
  and XML codecs.
  ([#1393](https://github.com/smithy-lang/smithy-java/pull/1393))
* Improved JSON double deserialization performance by fusing number scanning
  and decimal conversion.
  ([#1389](https://github.com/smithy-lang/smithy-java/pull/1389))
* Improved float and double serialization performance by using zmij for
  formatting.
  ([#1387](https://github.com/smithy-lang/smithy-java/pull/1387))

## 1.7.0 (9/30/2026)
> [!IMPORTANT]
> All client modules are considered stable.  Some modules, including
> server, CLI, and MCP, are still in developer-preview and may contain
> bugs.  No guarantee is made about their API stability. Unstable
> modules are marked with a warning in their `README.md` and with the
> `@SmithyUnstableApi` annotation in their `package-info.java`.

### Features

* Added support for `oneOf` defaults when a discriminator is missing, along
  with a validator for the default target.
  ([#1376](https://github.com/smithy-lang/smithy-java/pull/1376))
* Made the Smithy serde provider the default for the XML and JSON codecs,
  removing the need for extra configuration to opt into it.
  ([#1372](https://github.com/smithy-lang/smithy-java/pull/1372))
* Added modern MCP protocol conformance to the MCP server, including
  protocol version negotiation and conformance test coverage.
  ([#1341](https://github.com/smithy-lang/smithy-java/pull/1341))

### Bug Fixes

* Fixed the MCP server returning stale tools and prompts after a
  `list_changed` notification.
  ([#1377](https://github.com/smithy-lang/smithy-java/pull/1377))
* Fixed the member name cache producing incorrect results when serializing a
  document wrapping a structure.
  ([#1372](https://github.com/smithy-lang/smithy-java/pull/1372))
* Fixed several identity and authentication resolution issues, skipping
  endpoint auth schemes incompatible with the resolved auth scheme, removing
  duplicate auth schemes, and checking the resolver before reading auth
  properties.
  ([#1370](https://github.com/smithy-lang/smithy-java/pull/1370))
* Fixed the MCP server failing to list tools when a `oneOf` document appeared
  as an operation input or output root, which previously threw a
  `ClassCastException` or silently dropped the `oneOf` variants depending on
  schema build order.
  ([#1345](https://github.com/smithy-lang/smithy-java/pull/1345))
* Fixed generated structure serializers emitting members in declaration order
  instead of schema order.
  ([#1344](https://github.com/smithy-lang/smithy-java/pull/1344))

### Improvements

* Improved base64 encoding performance by reusing a scratch buffer instead of
  allocating per call.
  ([#1363](https://github.com/smithy-lang/smithy-java/pull/1363))
* Improved generated map serialization by using `Map.forEach` to avoid
  per-entry view allocations.
  ([#1362](https://github.com/smithy-lang/smithy-java/pull/1362))
* Improved HTTP header value normalization performance.
  ([#1351](https://github.com/smithy-lang/smithy-java/pull/1351))
* Improved AWS Query string encoding performance.
  ([#1350](https://github.com/smithy-lang/smithy-java/pull/1350))
* Improved base64 encoding performance for exact-length arrays.
  ([#1349](https://github.com/smithy-lang/smithy-java/pull/1349))

## 1.6.1 (9/2/2026)
> [!IMPORTANT]
> All client modules are considered stable.  Some modules, including
> server, CLI, and MCP, are still in developer-preview and may contain
> bugs.  No guarantee is made about their API stability. Unstable
> modules are marked with a warning in their `README.md` and with the
> `@SmithyUnstableApi` annotation in their `package-info.java`.

### Features

* Added a configurable per-request timeout to the MCP stdio proxy.
  ([#1336](https://github.com/smithy-lang/smithy-java/pull/1336))

### Bug Fixes

* Fixed AWS Query and EC2 Query serialization issues affecting long Unicode
  strings, arbitrary-length `BigInteger` values, nested collection indexes,
  and pooled serializer reuse.
  ([#1343](https://github.com/smithy-lang/smithy-java/pull/1343))
* Fixed GZIP request compression appending unused buffer capacity as trailing
  zero bytes.
  ([#1342](https://github.com/smithy-lang/smithy-java/pull/1342))
* Fixed MCP `tools/list` and `prompts/list` pagination and made tool, prompt,
  and proxy registries thread-safe to prevent `tools/list_changed` refresh
  deadlocks.
  ([#1336](https://github.com/smithy-lang/smithy-java/pull/1336))
* Fixed unknown MCP JSON-RPC methods returning an empty response instead of a
  `-32601` method-not-found error.
  ([#1338](https://github.com/smithy-lang/smithy-java/pull/1338))

### Improvements

* Improved Query serialization performance for mixed Unicode strings and
  oversized buffers.
  ([#1343](https://github.com/smithy-lang/smithy-java/pull/1343))
* Improved MCP registry safety by returning immutable proxy snapshots and
  preserving deterministic tool and prompt insertion order.
  ([#1336](https://github.com/smithy-lang/smithy-java/pull/1336))

## 1.6.0 (8/25/2026)
> [!IMPORTANT]
> All client modules are considered stable.  Some modules, including
> server, CLI, and MCP, are still in developer-preview and may contain
> bugs.  No guarantee is made about their API stability. Unstable
> modules are marked with a warning in their `README.md` and with the
> `@SmithyUnstableApi` annotation in their `package-info.java`.

### Features

* Added event stream support to the dynamic client, allowing event-stream
  operations to be invoked without code generation.
  ([#1328](https://github.com/smithy-lang/smithy-java/pull/1328))
* Updated the dynamic client to resolve authentication per operation, honoring
  `@auth` overrides, `@auth([])`, and `@optionalAuth` so that auth resolution
  matches a code-generated client.
  ([#1328](https://github.com/smithy-lang/smithy-java/pull/1328))

### Bug Fixes

* Fixed XML `isNull()` misclassifying structure list members as null.
  ([#1330](https://github.com/smithy-lang/smithy-java/pull/1330))
* Fixed a bug where the validator for unions produced an incorrect path.
  ([#1314](https://github.com/smithy-lang/smithy-java/pull/1314))

### Improvements

* Improved XML string serialization by writing from compact Latin-1 storage.
  ([#1327](https://github.com/smithy-lang/smithy-java/pull/1327))
* Improved CBOR text serialization by writing from compact Latin-1 storage.
  ([#1326](https://github.com/smithy-lang/smithy-java/pull/1326))
* Improved JSON string serialization by writing compact strings in a single
  validate-and-copy pass without requiring JVM flags.
  ([#1324](https://github.com/smithy-lang/smithy-java/pull/1324))
* Improved JSON deserialization performance, including faster in-order field
  name matching, faster JSON string scanning, reading whole-number doubles
  without the floating-point parser, and parsing ten-digit epoch seconds with a
  single word compare.
  ([#1323](https://github.com/smithy-lang/smithy-java/pull/1323),
  [#1322](https://github.com/smithy-lang/smithy-java/pull/1322),
  [#1321](https://github.com/smithy-lang/smithy-java/pull/1321),
  [#1320](https://github.com/smithy-lang/smithy-java/pull/1320))
* Improved generated builder performance by inlining presence tracking.
  ([#1319](https://github.com/smithy-lang/smithy-java/pull/1319))
* Improved JSON string serialization by reserving the exact encoded size and
  escaping special characters in field names.
  ([#1318](https://github.com/smithy-lang/smithy-java/pull/1318),
  [#1317](https://github.com/smithy-lang/smithy-java/pull/1317))

### Documentation

* Updated the closure types example to demonstrate combined, types-only, and
  no-types generation modes.
  ([#1311](https://github.com/smithy-lang/smithy-java/pull/1311))

## 1.5.1 (8/7/2026)
> [!IMPORTANT]
> All client modules are considered stable.  Some modules, including
> server, CLI, and MCP, are still in developer-preview and may contain
> bugs.  No guarantee is made about their API stability. Unstable
> modules are marked with a warning in their `README.md` and with the
> `@SmithyUnstableApi` annotation in their `package-info.java`.

### Bug Fixes

* Reverted the MCP `tools/list` and `prompts/list` pagination change.
  ([#1312](https://github.com/smithy-lang/smithy-java/pull/1312))

## 1.5.0 (8/6/2026)

### Features

* Added config settings to customize the input and output suffixes
  ([#1309](https://github.com/smithy-lang/smithy-java/pull/1309))
* Updated credential chains to adhere to the refresh SEP
  ([#1302](https://github.com/smithy-lang/smithy-java/pull/1302))
* Added `ShapeTranscoder` for transcoding a shape directly into another shape.
  ([#1299](https://github.com/smithy-lang/smithy-java/pull/1299))
* Added a modular AWS credential chain with pluggable provider discovery.
  ([#1172](https://github.com/smithy-lang/smithy-java/pull/1172))
* Added a lenient root node mode for `XmlCodec`.
  ([#1246](https://github.com/smithy-lang/smithy-java/pull/1246))
* Updated timestamp deserialization for dynamic to be more protocol agnostic.
  ([#1258](https://github.com/smithy-lang/smithy-java/pull/1258))
* Added the ability to trace a BDD evaluation and gave the rules engine
  the ability to set the input params to a context key.
  ([#1259](https://github.com/smithy-lang/smithy-java/pull/1259))
* Added an S3 plugin that removes the bucket from the path of an operation
  if the operation gets the path from the rules engine.
  ([#1259](https://github.com/smithy-lang/smithy-java/pull/1259))
* Added the retry token to the execution context to make it available to
  interceptors. ([#1263](https://github.com/smithy-lang/smithy-java/pull/1263))
* Added the ability for integrations to customize things like default settings
  and default plugins before `interceptors()` runs.
  ([#1264](https://github.com/smithy-lang/smithy-java/pull/1264))
* Added support for closure-based code generation.
  ([#1260](https://github.com/smithy-lang/smithy-java/pull/1260))
* Added virtual thread friendly, blocking, Smithy HTTP client that supports
  HTTP 1.1 and HTTP 2 bidirectional streaming.
  ([#1278](https://github.com/smithy-lang/smithy-java/pull/1278))

### Bug Fixes

* Fixed MCP `tools/list` and `prompts/list` pagination to follow `nextCursor`.
  ([#1308](https://github.com/smithy-lang/smithy-java/pull/1308))
* Updated RPC protocol events to always serialize an empty payload with a
  content-type for events with no payload members.
  ([#1245](https://github.com/smithy-lang/smithy-java/pull/1245))
* Fixed a bug where CBOR floats and doubles were rejecting integer-encoded
  values. ([#1247](https://github.com/smithy-lang/smithy-java/pull/1247))
* Fixed a bug where outer collection indices were being clobbered in
  nested collections in `awsQuery`.
  ([#1248](https://github.com/smithy-lang/smithy-java/pull/1248))
* Fixed a bug where types introduced by codegen integrations were being
  skipped for generation in some cases.
  ([#1256](https://github.com/smithy-lang/smithy-java/pull/1256))
* Updated serialization to throw when attempting to serialize a null
  value in a dense collection.
  ([#1261](https://github.com/smithy-lang/smithy-java/pull/1261))
* Updated auth to explicitly deny authorization and transfer-encoding headers
  from appearing in a canonical string to sign in case a mutable request is
  reused after signing. Authorization is needed to exclude it from the signature
  when resigned, and transfer-encoding is another addition to keep transient
  headers out of the signed request.
  ([#1268](https://github.com/smithy-lang/smithy-java/pull/1268))
* Fixed a bug where waiter delay was sometimes lower than `minDelayMillis`.
  ([#1269](https://github.com/smithy-lang/smithy-java/pull/1269))
* Updated `awsJson` type deser to strip namespaces so make exception 
  deserialization function properly.
  ([#1273](https://github.com/smithy-lang/smithy-java/pull/1273))
* Fixed deserialization of string httpPayload when the response is readonly
  buffer. ([#1289](https://github.com/smithy-lang/smithy-java/pull/1289))
* Fixed deserialising string/blob payloads when transferred with chunked
  encoding. ([#1292](https://github.com/smithy-lang/smithy-java/pull/1292))
* Fixed jitter to exclude zero, ensuring a non-zero backoff delay.
  ([#1300](https://github.com/smithy-lang/smithy-java/pull/1300))

### Improvements

* Introduced an optimized, StAX-free XML Codec implementation, currently gated 
  behind `Builder.useNative(true)` or `-Dsmithy-java.xml-provider=smithy`
  ([#1231](https://github.com/smithy-lang/smithy-java/pull/1231)).
* Improved HTTP serializer by avoiding eager allocations for HTTP payloads.
  ([#1238](https://github.com/smithy-lang/smithy-java/pull/1238))
* Reduced the number of allocations needed for dynamic schemas, particularly
  for union-dense payloads (e.g. DynamoDB AttributeValue) and string/enum lists.
  ([#1255](https://github.com/smithy-lang/smithy-java/pull/1255))
* Improved performance when serializing API headers.
  ([#1272](https://github.com/smithy-lang/smithy-java/pull/1272))
* Added a copy-on-write context to avoid copies.
  ([#1271](https://github.com/smithy-lang/smithy-java/pull/1271))
* Improved JSON codec parsing performance.
  ([#1270](https://github.com/smithy-lang/smithy-java/pull/1270))

## 1.4.0 (6/10/2026)
> [!IMPORTANT]
> All client modules are considered stable.  Some modules, including
> server, CLI, and MCP, are still in developer-preview and may contain
> bugs.  No guarantee is made about their API stability. Unstable
> modules are marked with a warning in their `README.md` and with the
> `@SmithyUnstableApi` annotation in their `package-info.java`.

### Features

- Added support for getter sections in union codegen, allowing codegen integrations to customize the generated union value getters. ([#1229](https://github.com/smithy-lang/smithy-java/pull/1229))
- Added call interceptors that can intercept and control the full lifecycle of a client call, enabling middleware-style behaviors such as caching and hedging. Interceptors can also override the operation input. ([#1218](https://github.com/smithy-lang/smithy-java/pull/1218))
- Added a `discard()` method to `DataStream` to drain unconsumed streams when needed. ([#1224](https://github.com/smithy-lang/smithy-java/pull/1224))
- Added `x-amz-content-sha256` handling for S3 and S3 Express requests. ([#1217](https://github.com/smithy-lang/smithy-java/pull/1217))

### Bug Fixes

- Fixed several `DynamicClient` serialization and deserialization issues, including comparing document-typed values by content, serializing renamed input/output shapes under their original wire name, and preserving null entries in `@sparse` maps and lists. ([#1233](https://github.com/smithy-lang/smithy-java/pull/1233))
- Fixed `PathSerializer` to support non-string types in HTTP label bindings. ([#1232](https://github.com/smithy-lang/smithy-java/pull/1232))
- Added a maximum depth limit to CBOR deserialization to guard against stack exhaustion from deeply nested input. ([#1226](https://github.com/smithy-lang/smithy-java/pull/1226))

### Improvements

- Optimized the `writeTo` implementation for multi-buffer data streams. ([#1224](https://github.com/smithy-lang/smithy-java/pull/1224))
- Reduced allocations during SigV4 request signing by switching to in-place buffer encoding on the signing hot path. ([#1217](https://github.com/smithy-lang/smithy-java/pull/1217))

## 1.3.0 (5/26/2026)
> [!IMPORTANT]
> All client modules are considered stable.  Some modules, including
> server, CLI, and MCP, are still in developer-preview and may contain
> bugs.  No guarantee is made about their API stability. Unstable
> modules are marked with a warning in their `README.md` and with the
> `@SmithyUnstableApi` annotation in their `package-info.java`.

### Features

- Improved Java HTTP client integration. ([#1206](https://github.com/smithy-lang/smithy-java/pull/1206))

### Bug Fixes

- Fixed NPE in JsonCodec.deserializeShape that suppresses deserialization errors. ([#1203](https://github.com/smithy-lang/smithy-java/pull/1203))
- Moved version SPI into dedicated module to avoid classpath conflicts. ([#1213](https://github.com/smithy-lang/smithy-java/pull/1213))

## 1.2.0 (5/20/2026)

### Features
- Added custom constraints validation support for shapes. ([#1171](https://github.com/smithy-lang/smithy-java/pull/1171))
- Added `McpServerInterceptor` with scoped hooks for MCP servers. ([#1174](https://github.com/smithy-lang/smithy-java/pull/1174))
- Added `AuthScheme` and `IdentityResolver` support to `HttpMcpProxy`. ([#1169](https://github.com/smithy-lang/smithy-java/pull/1169))
- Inferred MCP `ToolAnnotations` from `@readonly` and `@idempotent` traits. ([#1157](https://github.com/smithy-lang/smithy-java/pull/1157))
- Added support for Smithy RPC v2 JSON protocol. ([#1092](https://github.com/smithy-lang/smithy-java/pull/1092))
- Added support for EC2 Query protocol. ([#1160](https://github.com/smithy-lang/smithy-java/pull/1160))
- Implemented standard and adaptive retry strategies. ([#1149](https://github.com/smithy-lang/smithy-java/pull/1149))
- Added a mechanism to avoid mixing versions for a client. ([#1167](https://github.com/smithy-lang/smithy-java/pull/1167))
- Added service schema to `ProtocolSettings` for service-level traits. ([#1166](https://github.com/smithy-lang/smithy-java/pull/1166))
- Added AWS and EC2 Query schema extensions. ([#1187](https://github.com/smithy-lang/smithy-java/pull/1187))

### Bug Fixes
- Fixed `DateTimeException` in CBOR timestamp deserialization. ([#1183](https://github.com/smithy-lang/smithy-java/pull/1183))
- Used deferred writes to avoid interpreting dollar sign as format. ([#1191](https://github.com/smithy-lang/smithy-java/pull/1191))
- Fixed query protocols to ignore the body if the output schema has the unit type trait. ([#1173](https://github.com/smithy-lang/smithy-java/pull/1173))
- Fixed javadoc formatting. ([#1168](https://github.com/smithy-lang/smithy-java/pull/1168))
- Added setting `integrationSettings` to `CodegenDirector` when codegen is being executed. ([#1151](https://github.com/smithy-lang/smithy-java/pull/1151))
- Added explicit dependency on `framework-errors` in codegen-plugin. ([#1153](https://github.com/smithy-lang/smithy-java/pull/1153))

### Improvements
- Optimized HTTP bindings ([#1194](https://github.com/smithy-lang/smithy-java/pull/1194), [#1192](https://github.com/smithy-lang/smithy-java/pull/1192), [#1190](https://github.com/smithy-lang/smithy-java/pull/1190))
- Optimized CBOR codec. ([#1183](https://github.com/smithy-lang/smithy-java/pull/1183))
- Optimized query and URI encoding/validation. ([#1190](https://github.com/smithy-lang/smithy-java/pull/1190))
- Cached struct payload check for HTTP bindings. ([#1189](https://github.com/smithy-lang/smithy-java/pull/1189))
- Optimized JSON codec. ([#1148](https://github.com/smithy-lang/smithy-java/pull/1148))
- Improved JDK HTTP client transport performance. ([#1163](https://github.com/smithy-lang/smithy-java/pull/1163))
- Optimized HTTP binding and XML overhead. ([#1182](https://github.com/smithy-lang/smithy-java/pull/1182))
- Pooled HTTP codec path and cached empty-body output. ([#1182](https://github.com/smithy-lang/smithy-java/pull/1182))
- Improved codegen performance. ([#1177](https://github.com/smithy-lang/smithy-java/pull/1177))

### Other
- Marked `CborSchemaExtensions` as internal. ([#1183](https://github.com/smithy-lang/smithy-java/pull/1183))

## 1.1.0 (4/8/2026)
> [!IMPORTANT]
> All client modules are considered stable.  Some modules, including
> server, CLI, and MCP, are still in developer-preview and may contain
> bugs.  No guarantee is made about their API stability. Unstable
> modules are marked with a warning in their `README.md` and with the
> `@SmithyUnstableApi` annotation in their `package-info.java`.

### Features
- Made input/output structs implement `Closeable` when they have streaming members. ([#1138](https://github.com/smithy-lang/smithy-java/pull/1138))
- Added new opcodes to endpoints VM ([#1141](https://github.com/smithy-lang/smithy-java/pull/1141))

### Bug Fixes
- Fixed content-type serialization for lists. ([#1144](https://github.com/smithy-lang/smithy-java/pull/1144))
- Fixed placeholder character escaping in trait values. ([#1139](https://github.com/smithy-lang/smithy-java/pull/1139))
- Fixed hashcode variable name clash. ([#1133](https://github.com/smithy-lang/smithy-java/pull/1133))

### Improvements
- Optimized ARN handling with a lazy map. ([#1132](https://github.com/smithy-lang/smithy-java/pull/1132))
- Optimized endpoint resolution with benchmarks. ([#1135](https://github.com/smithy-lang/smithy-java/pull/1135))
- Optimized equals for faster short-circuiting. ([#1136](https://github.com/smithy-lang/smithy-java/pull/1136))
- Optimized the handling of URLs for the rules engine ([#1143](https://github.com/smithy-lang/smithy-java/pull/1143))

### Other
- Consumed AWS API models from Maven instead of checking out from git. ([#1140](https://github.com/smithy-lang/smithy-java/pull/1140))
- Published a BOM (Bill of Materials) for dependency management. ([#1137](https://github.com/smithy-lang/smithy-java/pull/1137))

## 1.0.0 (04/2/2026)
> [!IMPORTANT]
> This is the first GA release of Smithy Java. All client modules are now considered stable.
> Some modules, including server, CLI, and MCP, are still in developer-preview and may contain bugs.
> No guarantee is made about their API stability. Unstable modules are marked with a warning in their
> `README.md` and with the `@SmithyUnstableApi` annotation in their `package-info.java`.

### Features
- Added JSpecify nullness annotation support.
- Added endpoint rules engine with BDD codegen, fused opcodes, and peephole optimizations. ([#1035](https://github.com/smithy-lang/smithy-java/pull/1035))
- Added support for AWS Query protocol in the client.
- Added support for request compression. ([#968](https://github.com/smithy-lang/smithy-java/pull/968))
- Added checksum support in requests. ([#911](https://github.com/smithy-lang/smithy-java/pull/911))
- Added event streams support to AWS JSON protocols. ([#1076](https://github.com/smithy-lang/smithy-java/pull/1076))
- Added event stream implementation for RPCv2. ([#849](https://github.com/smithy-lang/smithy-java/pull/849))
- Added support for `@eventHeader` and `@eventPayload` for RPC protocols. ([#864](https://github.com/smithy-lang/smithy-java/pull/864))
- Added event stream signing support. ([#1054](https://github.com/smithy-lang/smithy-java/pull/1054))
- Implemented new event streams API. ([#1035](https://github.com/smithy-lang/smithy-java/pull/1035))
- Added an OpenTelemetry based plugin to publish operation metrics. ([#1030](https://github.com/smithy-lang/smithy-java/pull/1030))
- Added support for native remote MCP servers. ([#943](https://github.com/smithy-lang/smithy-java/pull/943))
- Added MCP ping request support. ([#1016](https://github.com/smithy-lang/smithy-java/pull/1016))
- Added MCP proxy server support for prompts.
- Added MCP metrics observer support to McpServerBuilder.
- Added support for SSE + streaming with MCP notifications.
- Added structured content to MCP tool responses when possible.
- Added output schema to MCP tools/list.
- Added protocol version to MCP initialize response.
- Added workingDirectory to StdioProxy.
- Added error response parsing for restXml. ([#922](https://github.com/smithy-lang/smithy-java/pull/922))
- Added support for BigDecimal Documents in CBOR.
- Added map input for dynamic client.
- Added `DataStream.writeTo()` and IO utilities.
- Added `isAvailable` to check if DataStream has not been consumed.
- Added close to DataStream to allow closing resources.
- Added generic types to JMESPath predicates. ([#1067](https://github.com/smithy-lang/smithy-java/pull/1067))
- Added utility to fill shapes with random values.
- Added fuzz testing framework.
- Added document discriminator sanitizer for JSON protocols. ([#932](https://github.com/smithy-lang/smithy-java/pull/932))
- Added plugin phases, auto-plugins, and hierarchy for codegen.
- Added ability to register default plugins in codegen.
- Added new code sections to support deserialization overrides.
- Added plugin test runner. ([#855](https://github.com/smithy-lang/smithy-java/pull/855))
- Added compile method for EndpointRuleSet in RulesEngineBuilder.
- Added singletons for AwsCredentialsResolver implementations. ([#1059](https://github.com/smithy-lang/smithy-java/pull/1059))
- Added strategy for writing error types to headers.
- Added ModifiableHttpHeaders method to overwrite HTTP header values.
- Generated input shape with additionalInput member for operations with Unit input.
- Added model bundle version to decide whether to wrap input or not.
- Added additionalInfo to BundleMetadata.
- Allowed event processors to compose. ([#1095](https://github.com/smithy-lang/smithy-java/pull/1095))
- Allowed lists to be marked as httpPayload.
- Added KEYS synchronization.
- Added HttpTransportConfig for transport settings.

### Bug Fixes
- Fixed equals for float and double values. ([#1129](https://github.com/smithy-lang/smithy-java/pull/1129))
- Fixed CBOR deserializer crash on empty input for no-input operations. ([#1103](https://github.com/smithy-lang/smithy-java/pull/1103))
- Fixed protocol initialization for AwsRestJson1Protocol. ([#1023](https://github.com/smithy-lang/smithy-java/pull/1023))
- Fixed incorrect codegen for HttpApiKeyAuthTrait.
- Fixed encoding/decoding of errors and exception events. ([#1055](https://github.com/smithy-lang/smithy-java/pull/1055))
- Fixed SchemaIndex collision for Unit inputs/outputs.
- Fixed handling of timestamps inside oneOf unions.
- Fixed handling of event payload members of blob and string type. ([#1064](https://github.com/smithy-lang/smithy-java/pull/1064))
- Fixed bug of adding a null element to the list when list is empty or null.
- Fixed Sigv4 multivalued query key ordering and double path encoding. ([#984](https://github.com/smithy-lang/smithy-java/pull/984))
- Fixed query params with more than one value per key. ([#973](https://github.com/smithy-lang/smithy-java/pull/973))
- Fixed double encoding URIs for signing. ([#972](https://github.com/smithy-lang/smithy-java/pull/972))
- Fixed httpQuery related protocol tests. ([#945](https://github.com/smithy-lang/smithy-java/pull/945))
- Fixed httpHeader and httpPrefixHeaders protocol tests. ([#914](https://github.com/smithy-lang/smithy-java/pull/914))
- Fixed QueryCustomizedError protocol test.
- Fixed type conversion issues in MCP.
- Fixed naming conflict between class name and Schema field when structure name is all capitals.
- Fixed name conflicts resolving. ([#902](https://github.com/smithy-lang/smithy-java/pull/902))
- Fixed builder setters to use the correct boxed or primitive type.
- Fixed javadoc link. ([#987](https://github.com/smithy-lang/smithy-java/pull/987))
- Fixed URI concat issue with HttpClientProtocol.
- Fixed bytecode loading and creation.
- Fixed O(N!) allocations for recursive union variants.
- Fixed content-type for http-payload when already in headers.
- Fixed skipping OperationGenerator in types-only codegen mode.
- Fixed gradle to generate javadoc and sources jar for publishing. ([#854](https://github.com/smithy-lang/smithy-java/pull/854))
- Fixed delay publishing the initial event until fully wired. ([#865](https://github.com/smithy-lang/smithy-java/pull/865))
- Fixed null protocol version handling in MCP requests.
- Fixed proxy initialization failures no longer silently swallowed.
- Correctly handled BigInteger and BigDecimal defaults.
- Correctly adapted oneOf unions nested in oneOfUnions.
- Properly supported lists of Documents. ([#869](https://github.com/smithy-lang/smithy-java/pull/869))

### Improvements
- Optimized hashCode computation. ([#1130](https://github.com/smithy-lang/smithy-java/pull/1130))
- Cleaned up query/percent parsing and encoding utilities.
- Removed indirection and overhead from interceptors ([#1127](https://github.com/smithy-lang/smithy-java/pull/1127))
- Optimized header name matching using generated buckets and identity checks.
- Optimized equals and hashCode of SmithyUri.
- Optimized request/response pipeline handling.
- Replaced request/response builders with modifiable copies.
- Switched to faster and cheaper array-backed headers.
- Optimized Context implementation with chunked array storage.
- Optimized SchemaConverter and MCP Schema conversion.
- Optimized string validation.
- Optimized endpoints VM with fused opcodes, `ite`, negative indexing, and `SPLIT` opcode.
- Optimized timestamp handling with minor improvements.
- Avoided unnecessary UTF-8 decoding and byte[] allocations when flushing MCP structs.
- Avoided boxing for primitive Documents and fixed equals for various Documents.
- Used SmithyUri instead of URI for performance.
- Improved HttpHeaders to only allocate names when needed.
- Added upper bound on container pre-allocation during deserialization.
- Prevented allocating large arrays based on BigInteger lengths.
- Added stricter verifications while reading lists in Json Codec.
- Added better header and value validation.
- Improved client content-type deserialization handling.
- Converted Jackson exceptions to SerializationException.
- Used JmespathRuntime for JMESPath evaluation.
- Used proper classloader for loading services. ([#958](https://github.com/smithy-lang/smithy-java/pull/958))
- Used symbols instead of hardcoded strings. ([#1072](https://github.com/smithy-lang/smithy-java/pull/1072))
- Used sealed interfaces for enums and records for unions.
- Oriented DataStream around InputStream.
- Made Client implement Closeable.
- Made ClientTransport extend Closeable.
- Made rules engine independent of client.
- Moved to blocking client, towards virtual threads.
- Increased default MCP HTTP proxy timeout from 60s to 5 minutes.
- Upgraded to Jackson 3.0.3.

### Breaking Changes
- Removed request/response builders in favor of modifiable copies.
- Removed `useExternalTypes` option (unused).
- Removed unused utility methods.
- Removed tracing API. ([#1068](https://github.com/smithy-lang/smithy-java/pull/1068))
- Removed ExternalSymbols.
- Removed MCP CLI functionality.
- Removed MCP bundles module.
- Removed unused ExecutorService from call context.
- Removed map* methods from Hooks and replaced with cast.
- Removed default from JsonArraySchema.
- Removed unused jline dependency.
- Split codegen-plugins back into codegen-core and removed client-api. ([#1091](https://github.com/smithy-lang/smithy-java/pull/1091))
- Moved from plugin-based codegen to mode-based codegen for types, client, and server.
- Moved endpoints to upper level.
- Separated java and resources into different folders. ([#1078](https://github.com/smithy-lang/smithy-java/pull/1078))
- Surface area review of client packages. ([#1086](https://github.com/smithy-lang/smithy-java/pull/1086))
- Surface area review of CLI package API. ([#1085](https://github.com/smithy-lang/smithy-java/pull/1085))
- Made errorSchemas non-default in the interface.
- Made union members implicitly type-cast in getValue.
- Made additionalProperties a Document.

## 0.0.3 (08/21/2025)
> [!WARNING]
> This is a developer-preview release and may contain bugs. **No** guarantee is made about API stability.
> This release is not recommended for production use!
### Features
- Added Model Context Protocol (MCP) CLI to manage MCP Servers.
- Added Model Context Protocol (MCP) server generation from Smithy models with AWS service bundles and generic bundles.
- Added @prompts trait to provide contextual guidance for LLMs when using Smithy services.
- Added @tool_assistant and @install_tool prompts for enhanced AI integration.
- Added CORS headers support for Netty server request handler.
- Added Document support and BigDecimal/BigInteger support for RPCv2 CBOR protocol.
- Added pretty printing support for JSON serialization.
- Added client-config command to configure client configurations.
- Added request-level override capabilities and call config interceptor support.
- Added JMESPath to_number function.
- Added dynamic tool loading and search tools support.
- Added StdIo MCP proxy and process I/O proxy functionality.
- Added support for customizing smithy mcp home directory.

### Bug Fixes
- Fixed empty prefix headers tests.
- Changed generated getters to have 'get' prefix.
- Fixed smithy-call issues.
- Fixed Registry selection and injection.
- Fixed missing newline in generated code.
- Fixed cross-branch pollution bug in SchemaConverter recursion detection.
- Fixed incorrect bitmask exposed by DeferredMemberSchema.
- Fixed service file merging for mcp-schemas.
- Fixed message in generated exceptions when message field has different casing.
- Fixed bounds check when non-exact bytebuffer is passed.
- Fixed ResourceGenerator to handle resources with more than 10 properties.
- Fixed JSON Documents equals implementation.
- Fixed CSV header parsing to not include quotes.
- Fixed AWS model bundle operation filtering logic.
- Fixed integration tests and flaky test issues.
- Fixed README to have correct example names for lambda example.

### Improvements
- Made JAR builds reproducible.
- Updated to build with JDK21 while targeting JDK17.
- Added Graal metadata generation for native CLI builds.
- Added version provider SPI and exit code telemetry.

## 0.0.2 (04/07/2025)
> [!WARNING]
> This is a developer-preview release and may contain bugs. **No** guarantee is made about API stability.
> This release is not recommended for production use!
### Features
- Added generation of root-level service-specific exceptions for clients and servers.
- Added usage examples.
- Added custom exceptions for ClientTransport.
- Added lambda endpoint functionality with updated naming.
- Consolidated Schemas into a single class.
- Updated namespace and module naming.
- Improved document serialization of wrapped structures.
- Added support for service-schema access from client-side.
- Added support for generating MCP and MCP-proxy servers


## 0.0.1 (02/06/2025)
> [!WARNING]
> This is a developer-preview release and may contain bugs. **No** guarantee is made about API stability.
> This release is not recommended for production use!
### Features
- Implemented Client, Server and Type codegen plugins.
- Added Client event streaming support.
- Added Client Auth support - sigv4, bearer auth, http basic auth.
- Added JSON protocol support - restJson1, awsJson.
- Added RPCV2 CBOR protocol support.
- Implemented Dynamic client that can load a Smithy model to call a service.
- Added Smithy Lambda Endpoint wrapper to run generated server stubs in AWS Lambda.
