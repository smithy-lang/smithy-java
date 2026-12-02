plugins {
    id("smithy-java.module-conventions")
    id("smithy-java.protocol-testing-conventions")
}

description = "This module provides the AWS RestJson1 support for servers."

extra["displayName"] = "Smithy :: Java :: AWS :: Server :: REST JSON"
extra["moduleName"] = "software.amazon.smithy.java.aws.server.restjson"

dependencies {
    api(project(":server:server-api"))
    api(project(":http:http-api"))
    api(libs.smithy.aws.traits)
    implementation(project(":server:server-core"))
    implementation(project(":context"))
    implementation(project(":core"))
    implementation(project(":codecs:json-codec", configuration = "shadow"))
    implementation(project(":http:http-binding"))
    implementation(project(":aws:aws-event-streams"))

    itImplementation(project(":server:server-api"))
    itImplementation(project(":server:server-http"))
    itImplementation(project(":aws:client:aws-client-restjson"))
    // Event streams are tested over both protocols with the shapes generated for this module's tests.
    itImplementation(project(":server:server-rpcv2-cbor"))
    itImplementation(project(":client:client-rpcv2-cbor"))
    itImplementation(project(":client:client-core"))
    itImplementation(project(":http:http-client"))
    // The buffer tests and the allocation probe (package buffers) look at both codecs and both engines.
    itImplementation(project(":codecs:cbor-codec"))
    itImplementation(project(":server:server-netty"))
    itImplementation(project(":server:server-core"))
    // Protocol test dependencies
    testImplementation(libs.smithy.aws.protocol.tests)
}

protocolTestRuns {
    run("native") { systemProperty("smithy-java.json-provider", "smithy") }
    run("jackson") { systemProperty("smithy-java.json-provider", "jackson") }
    run("codegen") {
        systemProperty("smithy-java.json-provider", "smithy")
        systemProperty("smithy-java.runtime-codegen", "enabled")
    }
}

val generator = "software.amazon.smithy.java.protocoltests.generators.ProtocolTestGenerator"
addGenerateSrcsTask(generator, "restJson1", "aws.protocoltests.restjson#RestJson", "server")
