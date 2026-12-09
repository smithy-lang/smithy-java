plugins {
    id("smithy-java.module-conventions")
}

description = "This module provides AWS-Specific client functionality"

extra["displayName"] = "Smithy :: Java :: AWS :: Client :: Core"
extra["moduleName"] = "software.amazon.smithy.java.aws.client.core"

dependencies {
    api(project(":client:client-core"))
    api(project(":aws:aws-auth-api"))
    api(project(":auth-api"))
    implementation(project(":aws:aws-credential-chain"))
    implementation(libs.smithy.aws.traits)

    testImplementation(project(":client:dynamic-client"))
    testImplementation(project(":aws:client:aws-client-awsjson"))
    testImplementation(project(":aws:client:aws-client-restjson"))
    testImplementation(project(":client:client-rpcv2-cbor"))
    testImplementation(project(":client:client-mock-plugin"))
}

tasks {
    test {
        // Values used to test system property identity resolver
        systemProperties["aws.accessKeyId"] = "property_access_key"
        systemProperties["aws.secretAccessKey"] = "property_secret_key"
        systemProperties["aws.sessionToken"] = "property_token"

        // Values used to test environment Identity resolver
        environment("AWS_ACCESS_KEY_ID", "env_access_key")
        environment("AWS_SECRET_ACCESS_KEY", "env_secret_key")
        environment("AWS_SESSION_TOKEN", "env_token")
    }
}
