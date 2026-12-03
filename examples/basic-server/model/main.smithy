$version: "2"

namespace smithy.example

use aws.protocols#restJson1

/// A trait of this model's own. Its definition says which server feature it declares, so a service generated
/// from this model carries the declaration, and a server that hosts the service binds the plugin that provides
/// the feature (AuditPlugin) for the operations the trait is on. Nothing on the server's builder mentions it.
@trait(selector: ":is(service, resource, operation)")
@smithy.java.server#feature(id: "example.features#audit")
structure audited {
    /// What the audit record is about.
    @required
    subject: String
}

@restJson1
service BeerService {
    operations: [
        GetBeer
        AddBeer
    ]
}

@http(method: "POST", uri: "/get-beer")
operation GetBeer {
    input := {
        id: Long
    }
    output := {
        beer: Beer
    }
}

structure Beer {
    @length(min: 3)
    name: String

    quantity: Long
}

@audited(subject: "fridge")
@http(method: "POST", uri: "/add-beer")
operation AddBeer {
    input := {
        @required
        beer: Beer
    }

    output := {
        id: Long
    }
}
