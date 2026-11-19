package dev.phoneagent.core.testing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class TestSourcesTest {
    @Test
    fun `each root gives its Kotlin files, and one without any fails naming it`(
        @TempDir temp: Path,
    ) {
        val kotlin = Files.createDirectories(temp.resolve("kotlin/a"))
        Files.writeString(kotlin.resolve("A.kt"), "")
        Files.writeString(kotlin.resolve("build.gradle.kts"), "")
        val scripts = Files.createDirectories(temp.resolve("scripts"))
        Files.writeString(scripts.resolve("only.kts"), "")

        assertEquals(listOf(kotlin.resolve("A.kt")), kotlinFilesUnder(listOf(temp.resolve("kotlin"))))
        val empty = assertThrows<IllegalStateException> { kotlinFilesUnder(listOf(temp.resolve("kotlin"), scripts)) }
        assertEquals("no Kotlin file under ${scripts.toAbsolutePath()}", empty.message)
        val missing = assertThrows<IllegalStateException> { kotlinFilesUnder(listOf(temp.resolve("gone"))) }
        assertTrue(missing.message!!.startsWith("no ${temp.resolve("gone")} under "), missing.message)
    }

    @Test
    fun `core's test code has Kotlin files in both roots`() {
        val files = testKotlinFiles().map { it.toString() }
        assertTrue(files.any { it.startsWith("src/test/kotlin/") }, "no test file")
        assertTrue(files.any { it.startsWith("src/testFixtures/kotlin/") }, "no fixture file")
    }
}
