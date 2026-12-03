$version: "2.0"

namespace smithy.java.codegen.server.only.test

/// A trait of the test's own that declares a server feature.
@trait(selector: ":is(service, resource, operation)")
@smithy.java.server#feature(id: "smithy.java.codegen.test#rateLimit")
structure rateLimit {
    @required
    requestsPerSecond: Integer

    burst: Integer

    tags: TagList

    big: BigInteger

    precise: BigDecimal

    extra: Document
}

list TagList {
    member: String
}

/// A trait that the featureTraits setting maps to a feature.
@trait(selector: ":is(service, resource, operation)")
structure audited {}

@rateLimit(requestsPerSecond: 200)
@audited
service TestService {
    version: "today"
    operations: [
        GetBeer
        Echo,
        GetError
        // Names that collide with identifiers the generated builder uses internally.
        EchoHandler
        Missing
        Unimplemented
    ]
}

operation EchoHandler {
    input := {
        value: EchoPayload
    }
    output := {
        value: EchoPayload
    }
}

operation Missing {
    input := {
        value: EchoPayload
    }
    output := {
        value: EchoPayload
    }
}

operation Unimplemented {
    input := {
        value: EchoPayload
    }
    output := {
        value: EchoPayload
    }
}

operation GetBeer {
    input: GetBeerInput
    output: GetBeerOutput
}

@rateLimit(
    requestsPerSecond: 20
    burst: 5
    tags: ["a\"b", "c"]
    big: 9223372036854775808
    precise: 0.1234567890123456789012345
    extra: {
        items: [null, 1]
        mode: null
    }
)
operation Echo {
    input: EchoInput
    output: EchoOutput
}

operation GetError {
    input := {
        @required
        exceptionClass: String,
        @required
        message: String
    },
    errors: [BeerNotFoundException, InvalidBeerIdException, BeerTooLargeException]
}

structure EchoInput {
    value: EchoPayload
}

structure EchoOutput {
    value: EchoPayload
}

structure EchoPayload {
    string: String
    @required
    @default(0)
    echoCount: Integer
}

structure Beer {
    name: String
    id: Long
}

list BeerList {
    member: Beer
}

structure GetBeerInput {
    @required
    id: Long
}

structure GetBeerOutput {
    @required
    value: BeerList
}

@error("client")
@httpError(403)
structure BeerNotFoundException {
    @required
    message: String
}

@error("client")
@httpError(403)
structure InvalidBeerIdException {
    @required
    message: String
}


@error("server")
@httpError(503)
structure BeerTooLargeException {
    @required
    message: String
}