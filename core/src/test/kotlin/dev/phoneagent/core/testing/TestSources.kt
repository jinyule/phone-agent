package dev.phoneagent.core.testing

import java.nio.file.Files
import java.nio.file.Path

/**
 * Every Kotlin file of core's test code, for tests that check what the test code does: the tests
 * (`src/test/kotlin`) and the test fixtures (`src/testFixtures/kotlin`). Paths are relative to the
 * `:core` project directory, where the tests run. A root that is not there, or under which no
 * Kotlin file is found, fails ([kotlinFilesUnder]), so a check cannot pass on no files.
 */
fun testKotlinFiles(): List<Path> =
    kotlinFilesUnder(listOf(Path.of("src/test/kotlin"), Path.of("src/testFixtures/kotlin")))

/**
 * The `.kt` files under each of [roots], regular files only (a directory named `X.kt` is not one);
 * each root must be a directory with at least one, or this fails naming it. A link to a regular
 * file counts by the link's own name, and the path given is the link's. A link to a directory is
 * not walked into, nor is a root that is one: that root fails as having no Kotlin file. A broken
 * link does not count.
 */
internal fun kotlinFilesUnder(roots: List<Path>): List<Path> =
    roots.flatMap { root ->
        check(Files.isDirectory(root)) { "no $root under ${Path.of("").toAbsolutePath()}" }
        val files =
            Files.walk(root).use { files ->
                files.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.toList()
            }
        check(files.isNotEmpty()) { "no Kotlin file under ${root.toAbsolutePath()}" }
        files
    }
