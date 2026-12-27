plugins {
    id("phoneagent.android.application")
    // The model settings file (model-settings.json) is kotlinx JSON of core's own types.
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.phoneagent.app"
    defaultConfig {
        applicationId = "dev.phoneagent"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // One table of regex-read text, run on the JVM (unit tests) and on a device (ICU): PlatformTextTable.
    sourceSets {
        getByName("test").kotlin.directories.add("src/platformTest/kotlin")
        getByName("androidTest").kotlin.directories.add("src/platformTest/kotlin")
        // The local stand-in for OpenAI's sign-in service (LocalIssuer), for unit tests and a real browser on a device.
        getByName("test").kotlin.directories.add("src/signInTest/kotlin")
        getByName("androidTest").kotlin.directories.add("src/signInTest/kotlin")
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":privileged"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    // Custom Tabs for ChatGPT sign-in and the usage page (BrowserPages).
    implementation(libs.androidx.browser)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    constraints {
        implementation(libs.androidx.lifecycle.runtime) {
            because("lifecycle 2.9.x ships lint checks that AGP 9.5 lint rejects (ObsoleteLintCustomCheck)")
        }
    }

    testImplementation(testFixtures(project(":core")))
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver3)
    testImplementation(libs.konsist)

    // On-device checks of the accessibility ScreenPort (run with `am instrument`, see AndroidScreenDeviceTest).
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.junit4)
    // Signing in to ChatGPT against a local service (ChatGptSignInDeviceTest).
    androidTestImplementation(testFixtures(project(":core")))
    androidTestImplementation(libs.okhttp.mockwebserver3)
}
