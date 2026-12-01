plugins {
    id("phoneagent.kotlin.jvm")
    id("phoneagent.coverage")
    id("phoneagent.eval")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(project(":core"))
    implementation(libs.snakeyaml.engine)
    testImplementation(libs.konsist)
}
