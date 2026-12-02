plugins {
    id("smithy-java.module-conventions")
    id("smithy-java.protocol-testing-conventions")
    id("smithy-java.jmh-conventions")
}

description = "This module provides the RpcV2 CBOR support for servers."

extra["displayName"] = "Smithy :: Java :: Server :: RPCv2 CBOR"
extra["moduleName"] = "software.amazon.smithy.java.server.rpcv2cbor"

dependencies {
    api(project(":server:server-rpcv2"))
    api(libs.smithy.protocol.traits)
    implementation(project(":codecs:cbor-codec"))

    itImplementation(project(":server:server-api"))
    itImplementation(project(":server:server-http"))
    itImplementation(project(":client:client-rpcv2-cbor"))
    itImplementation(testFixtures(project(":codecs:cbor-codec")))
    // The response lease tests look for the response's buffer in the codecs' pool.
    itImplementation(project(":codecs:codec-commons"))
    itImplementation(project(":codecs:cbor-codec"))
    // A copy of the shape of Acme's metrics types, for a server whose metrics are written through to one.
    itImplementation(testFixtures(project(":metrics")))

    // The benchmarks use the service generated for the protocol tests.
    jmh(sourceSets["it"].output)
    jmh(project(":server:server-api"))
    jmh(project(":server:server-core"))
    jmh(project(":codecs:cbor-codec"))
    // BodyBufferBenchmark uses the codecs' array pool.
    jmh(project(":codecs:codec-commons"))
    jmh(testFixtures(project(":metrics")))

    // Protocol test dependencies
    testImplementation(libs.smithy.aws.protocol.tests)
    testImplementation(libs.smithy.protocol.tests)
}

val generator = "software.amazon.smithy.java.protocoltests.generators.ProtocolTestGenerator"
addGenerateSrcsTask(generator, "rpcv2Cbor", "smithy.protocoltests.rpcv2Cbor#RpcV2Protocol", "server")
