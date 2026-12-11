plugins {
    id("phoneagent.kotlin.jvm")
    id("phoneagent.coverage")
    id("phoneagent.session-format")
    id("phoneagent.session-replay")
    // FakeChatModel and the other test doubles that app tests use too (src/testFixtures).
    id("phoneagent.test-fixtures")
    // Applied per module, not in the convention: :core persists the session log and profiles, :app
    // its model settings file.
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    // Part of core's public API (JsonObject in contracts, StateFlow in ports).
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)
    // Protocol adapters (core.model.*); versions are fixed here so adapter work packages share them.
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)
    // ChatGPT sign-in (core.model.chatgpt): verifies ID tokens; JWK sets are fetched by our own client.
    implementation(libs.nimbus.jose.jwt)
    // The test fixtures hand app tests adapters on a socket factory of theirs (SocketAdapters.kt).
    testFixturesImplementation(libs.okhttp)

    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver3)
    testImplementation(libs.okhttp.mockwebserver3.junit5)
    testImplementation(libs.konsist)
}
