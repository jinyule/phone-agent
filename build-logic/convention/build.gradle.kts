plugins {
    `kotlin-dsl`
}

dependencies {
    compileOnly(libs.android.gradlePlugin)
    compileOnly(libs.kotlin.gradlePlugin)
    compileOnly(libs.detekt.gradlePlugin)
    compileOnly(libs.kover.gradlePlugin)
    compileOnly(libs.spotless.gradlePlugin)

    testImplementation(gradleTestKit())
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    // SettingsWritersTest compares the settings writers with detekt's list of them.
    val detektConfig = "../../config/detekt/detekt.yml"
    inputs.file(detektConfig).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("phoneagent.detektConfig", detektConfig)
    // VerifyCiRunsChecksTaskTest and YamlBlocksTest read the CI workflow.
    val ciWorkflow = "../../.github/workflows/ci.yml"
    inputs.file(ciWorkflow).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("phoneagent.ciWorkflow", ciWorkflow)
}

gradlePlugin {
    plugins {
        register("root") {
            id = "phoneagent.root"
            implementationClass = "dev.phoneagent.buildlogic.RootConventionPlugin"
        }
        register("kotlinJvm") {
            id = "phoneagent.kotlin.jvm"
            implementationClass = "dev.phoneagent.buildlogic.KotlinJvmConventionPlugin"
        }
        register("androidApplication") {
            id = "phoneagent.android.application"
            implementationClass = "dev.phoneagent.buildlogic.AndroidApplicationConventionPlugin"
        }
        register("androidLibrary") {
            id = "phoneagent.android.library"
            implementationClass = "dev.phoneagent.buildlogic.AndroidLibraryConventionPlugin"
        }
        register("quality") {
            id = "phoneagent.quality"
            implementationClass = "dev.phoneagent.buildlogic.QualityConventionPlugin"
        }
        register("moduleBoundaries") {
            id = "phoneagent.module-boundaries"
            implementationClass = "dev.phoneagent.buildlogic.ModuleBoundariesPlugin"
        }
        register("coverage") {
            id = "phoneagent.coverage"
            implementationClass = "dev.phoneagent.buildlogic.CoverageConventionPlugin"
        }
        register("eval") {
            id = "phoneagent.eval"
            implementationClass = "dev.phoneagent.buildlogic.EvalConventionPlugin"
        }
        register("sessionFormat") {
            id = "phoneagent.session-format"
            implementationClass = "dev.phoneagent.buildlogic.SessionFormatConventionPlugin"
        }
        register("sessionReplay") {
            id = "phoneagent.session-replay"
            implementationClass = "dev.phoneagent.buildlogic.SessionReplayConventionPlugin"
        }
        register("testFixtures") {
            id = "phoneagent.test-fixtures"
            implementationClass = "dev.phoneagent.buildlogic.TestFixturesConventionPlugin"
        }
        register("privilegedProtocol") {
            id = "phoneagent.privileged.protocol"
            implementationClass = "dev.phoneagent.buildlogic.PrivilegedProtocolConventionPlugin"
        }
    }
}
