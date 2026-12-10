plugins {
    `java-library`
    application
    id("software.amazon.smithy.gradle.smithy-base")
    id("smithy-java.jmh-conventions")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

dependencies {
    val smithyJavaVersion: String by project
    val smithyVersion: String by project

    // The model uses IDL 2.1 inline collections, which need Smithy 1.75.0 or later to load.
    // Released Smithy Java (1.9.1 and earlier) brings an older Smithy, so pin the CLI until
    // a Smithy Java release built on Smithy 1.75.0 or later is available.
    smithyCli("software.amazon.smithy:smithy-cli:$smithyVersion")
    smithyBuild("software.amazon.smithy.java:codegen-plugin:$smithyJavaVersion")
    smithyBuild("software.amazon.smithy.java:client-core:$smithyJavaVersion")
    implementation("software.amazon.smithy.java:client-core:$smithyJavaVersion")
    api("software.amazon.smithy.java:aws-client-restjson:$smithyJavaVersion")

    // JMH benchmark dependencies
    jmhImplementation("software.amazon.smithy.java:client-mock-plugin:$smithyJavaVersion")
    jmhImplementation("software.amazon.smithy.java:cbor-codec:$smithyJavaVersion")

    // Test dependencies
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation(libs.assertj.core)
}

application {
    mainClass = "software.amazon.smithy.java.example.ClientExample"
}

// Add generated Java sources to the main sourceset
afterEvaluate {
    val clientPath = smithy.getPluginProjectionPath(smithy.sourceProjection.get(), "java-codegen").get()
    sourceSets {
        main {
            java {
                srcDir("$clientPath/java")
            }
        }
        create("it") {
            compileClasspath += main.get().output + configurations["testRuntimeClasspath"] + configurations["testCompileClasspath"]
            runtimeClasspath += output + compileClasspath + test.get().runtimeClasspath + test.get().output
        }
    }
}

tasks {
    val smithyBuild by getting
    compileJava {
        dependsOn(smithyBuild)
    }

    val integ by registering(Test::class) {
        useJUnitPlatform()
        testClassesDirs = sourceSets["it"].output.classesDirs
        classpath = sourceSets["it"].runtimeClasspath
    }
}

jmh {
    warmupIterations = 4
}

repositories {
    mavenLocal()
    mavenCentral()
}
