
plugins {
    `java-library`
    id("software.amazon.smithy.gradle.smithy-base")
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
    api("software.amazon.smithy.java:core:$smithyJavaVersion")
    api("software.amazon.smithy.java:framework-errors:$smithyJavaVersion")

    testImplementation("org.hamcrest:hamcrest:3.0")
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.assertj:assertj-core:3.27.7")
}

afterEvaluate {
    val typesPath = smithy.getPluginProjectionPath(smithy.sourceProjection.get(), "java-codegen").get()
    sourceSets {
        main {
            java {
                srcDir("$typesPath/java")
            }
            resources {
                srcDir("$typesPath/resources")
            }
        }
    }
}

tasks {
    val smithyBuild by getting
    compileJava {
        dependsOn(smithyBuild)
    }
    processResources {
        dependsOn(smithyBuild)
    }
    withType<Test> {
        useJUnitPlatform()
    }
}

repositories {
    mavenLocal()
    mavenCentral()
}
