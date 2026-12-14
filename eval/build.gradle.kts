plugins {
    id("phoneagent.kotlin.jvm")
    id("phoneagent.coverage")
    id("phoneagent.eval")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(project(":core"))
    // The MCP client (eval.mcp); the same version core's model adapters use.
    implementation(libs.okhttp)
    implementation(libs.snakeyaml.engine)
    testImplementation(libs.konsist)
    testImplementation(libs.kotlinx.coroutines.test)
    // The MCP server's failures the real ToolServer never sends.
    testImplementation(libs.okhttp.mockwebserver3)
    // FakeChatModel and ScriptedScreen: the computer's model and the phone's screen in JVM tests.
    testImplementation(testFixtures(project(":core")))
}
