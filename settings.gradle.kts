pluginManagement {
    includeBuild("build-logic")
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Each plugin marker comes only from the repository whose copy gradle/verification-metadata.xml
        // records. The plugin portal serves its own, shorter marker pom for plugins also published to
        // Maven Central: same dependency, other bytes. Without these filters, a marker that Central
        // answers "not found" for (404, 403) is taken from the portal and fails verification.
        // The filters list plugin ids; the marker of plugin <id> is the module <id>:<id>.gradle.plugin.
        exclusiveContent {
            forRepository { mavenCentral() }
            filter {
                listOf(
                    "com.diffplug.spotless",
                    "dev.detekt",
                    "org.jetbrains.kotlin.jvm",
                    "org.jetbrains.kotlin.plugin.compose",
                    "org.jetbrains.kotlin.plugin.serialization",
                    "org.jetbrains.kotlinx.kover",
                ).forEach { id -> includeModule(id, "$id.gradle.plugin") }
            }
        }
        // Published to the plugin portal only.
        exclusiveContent {
            forRepository { gradlePluginPortal() }
            filter {
                listOf("org.gradle.toolchains.foojay-resolver-convention")
                    .forEach { id -> includeModule(id, "$id.gradle.plugin") }
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    // Resolves the daemon JDK declared in gradle/gradle-daemon-jvm.properties.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "phone-agent"

include(":core")
include(":privileged")
include(":app")
include(":eval")
