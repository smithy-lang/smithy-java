$version: "2.0"

namespace smithy.java.server

/// Says that the trait it is applied to declares a server feature.
///
/// A service generated for a server carries, for each such trait on the service, on one of its
/// resources or on one of its operations, a declaration of the feature with the trait's value. A
/// server that hosts the service then binds the plugin that provides the feature.
@trait(selector: "[trait|trait]")
structure feature {
    /// The id of the feature, `<namespace>#<name>`, as the feature's contract states it.
    @required
    @pattern("^[A-Za-z_][A-Za-z0-9_.-]*#[A-Za-z_][A-Za-z0-9_.-]*$")
    id: String
}
