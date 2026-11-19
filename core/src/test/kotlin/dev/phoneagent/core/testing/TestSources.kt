package dev.phoneagent.core.testing

import java.nio.file.Files
import java.nio.file.Path

/**
 * Every Kotlin file of core's test code, for tests that check what the test code does: the tests
 * (`src/test/kotlin`) and the test fixtures (`src/testFixtures/kotlin`). Paths are relative to the
 * `:core` project directory, where the tests run; a root that is not there fails, so a moved root
 * cannot make a check pass on no files.
 */
fun testKotlinFiles(): List<Path> =
    listOf(Path.of("src/test/kotlin"), Path.of("src/testFixtures/kotlin")).flatMap { root ->
        check(Files.isDirectory(root)) { "no $root under ${Path.of("").toAbsolutePath()}" }
        Files.walk(root).use { files -> files.filter { it.toString().endsWith(".kt") }.toList() }
    }
