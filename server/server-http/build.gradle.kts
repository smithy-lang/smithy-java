plugins {
    id("smithy-java.module-conventions")
}

description = "Smithy Java server engine: HTTP/1.1 on virtual threads with blocking I/O"

extra["displayName"] = "Smithy :: Java :: Server :: HTTP"
extra["moduleName"] = "software.amazon.smithy.java.server.http"

dependencies {
    api(project(":server:server-core"))
    implementation(project(":logging"))
    implementation(project(":io"))
    // Epoll sockets shared with the HTTP client. Used on Linux; elsewhere the engine uses JDK sockets.
    implementation(project(":http:http-epoll"))
    // HPACK for HTTP/2, shared with the HTTP client.
    implementation(project(":http:http-hpack"))

    testImplementation(project(":http:http-hpack"))
}
