plugins {
    id("smithy-java.module-conventions")
}

description = "This module provides the public Server API"

extra["displayName"] = "Smithy :: Java :: Server :: API"
extra["moduleName"] = "software.amazon.smithy.java.server.api"

dependencies {
    api(project(":core"))
    api(project(":context"))
    api(project(":metrics"))
    api(project(":auth-api"))
    implementation(project(":logging"))
}
