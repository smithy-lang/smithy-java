$version: "2"

namespace smithy.java.codegen.rules

use smithy.rules#clientContextParams
use smithy.rules#contextParam
use smithy.rules#endpointRuleSet
use smithy.rules#staticContextParams

@clientContextParams(
    Bucket: { type: "string", documentation: "bucket" }
)
@endpointRuleSet({
    version: "1.0"
    parameters: {
        Bucket: { type: "string", documentation: "bucket" }
        UseControl: { type: "boolean", documentation: "control" }
    }
    rules: [
        {
            type: "error"
            conditions: []
            error: "no endpoint"
        }
    ]
})
service RulesService {
    version: "2026-01-01"
    operations: [
        GetThing
    ]
}

@staticContextParams(
    UseControl: { value: true }
)
operation GetThing {
    input := {
        @contextParam(name: "Bucket")
        bucket: String
    }
}
