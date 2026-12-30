plugins {
    id("smithy-java.module-conventions")
}

description = "This module writes unit-of-work metrics in the Amazon CloudWatch embedded metric format"

extra["displayName"] = "Smithy :: Java :: Metrics :: EMF"
extra["moduleName"] = "software.amazon.smithy.java.metrics.emf"

dependencies {
    api(project(":metrics"))

    testImplementation(libs.json.schema.validator)
}
