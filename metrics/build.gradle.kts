plugins {
    id("smithy-java.module-conventions")
    id("smithy-java.jmh-conventions")
    `java-test-fixtures`
}

description = "This module provides the unit-of-work metrics API"

extra["displayName"] = "Smithy :: Java :: Metrics"
extra["moduleName"] = "software.amazon.smithy.java.metrics"

dependencies {
    // The benchmarks write through the bridge the tests use.
    jmh(testFixtures(project(":metrics")))
}

// Test fixtures are build-internal. Keep them out of the published "java" component so no
// -test-fixtures artifact ships with the module.
(components["java"] as AdhocComponentWithVariants).apply {
    withVariantsFromConfiguration(configurations["testFixturesApiElements"]) { skip() }
    withVariantsFromConfiguration(configurations["testFixturesRuntimeElements"]) { skip() }
}
