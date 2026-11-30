plugins {
    id("smithy-java.module-conventions")
}

description = "HPACK header compression (RFC 7541), shared by the HTTP client and server"

extra["displayName"] = "Smithy :: Java :: HTTP :: HPACK"
extra["moduleName"] = "software.amazon.smithy.java.http.hpack"

dependencies {
    api(project(":http:http-api"))
    implementation(libs.smithy.utils)

    // Netty is the reference decoder in the fuzz tests
    testImplementation("io.netty:netty-all:4.2.21.Final")
    // Jackson for HPACK test suite JSON parsing
    testImplementation("com.fasterxml.jackson.core:jackson-databind:2.22.4")
    // Jazzer for fuzz testing
    testImplementation(libs.jazzer.junit)
    testImplementation(libs.jazzer.api)
}
