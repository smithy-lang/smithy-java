$version: "2.0"

namespace smithy.java.codegen.server.test

use aws.protocols#restJson1
use smithy.test.auth#testAuthScheme
use smithy.waiters#waitable

@paginated(
    inputToken: "inputToken",
    pageSize: "maxItems"
)
@restJson1
@testAuthScheme
@httpApiKeyAuth(name: "X-Api-Key", in: "header")
service TestService {
    version: "today"
    operations: [
        Echo
        PaginatedOperation
    ]
}

@http(method: "PUT", uri: "/echo")
@waitable(
    EchoMatches: {
        documentation: "Waits until the echoed string matches the input string."
        minDelay: 1
        maxDelay: 2
        acceptors: [
            {
                state: "failure"
                matcher: {
                    output: { path: "string", expected: "broken", comparator: "stringEquals" }
                }
            }
            {
                state: "failure"
                matcher: {
                    output: { path: "string", expected: "stopped", comparator: "stringEquals" }
                }
            }
            {
                state: "success"
                matcher: {
                    inputOutput: { path: "input.string == output.string", expected: "true", comparator: "booleanEquals" }
                }
            }
        ]
    }
)
operation Echo {
    input := {
        string: String
    }
    output := {
        string: String
    }
    errors: [
        MyErrorA
        MyErrorB
    ]
}

@error("client")
@httpError(401)
structure MyErrorA {
    @required
    message: String
}

@error("server")
@httpError(501)
structure MyErrorB {
    @required
    message: String
}

/// Tests the generation and compilation of pagination method.
/// NOTE: No actual implementation is provided in test server.
@http(method: "GET", uri: "/list", code: 200)
@paginated(
    inputToken: "inputToken",
    outputToken: "outputToken",
    items: "results",
    pageSize: "maxItems"
)
operation PaginatedOperation {
    input := {
        @httpQuery("maxItems")
        maxItems: Integer
        @httpQuery("input")
        inputToken: String
    }
    output := {
        results: ResultsList
        outputToken: String
    }
}

@private
list ResultsList {
    member: String
}
