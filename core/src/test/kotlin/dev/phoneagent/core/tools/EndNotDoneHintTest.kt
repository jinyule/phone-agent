package dev.phoneagent.core.tools

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * `end_not_done` takes a required `summary`. Text that spells out its arguments and leaves
 * `summary` out reads like a complete call: the model makes it as written, gets it back as
 * invalid and spends a step. Every argument list core writes for it names `summary`.
 */
class EndNotDoneHintTest {
    @Test
    fun `every argument list core spells out for end_not_done names summary`() {
        val sources = File("src/main/kotlin")
        assertTrue(sources.isDirectory, "run from the :core project directory, got ${File(".").absolutePath}")
        val violations =
            sources
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .flatMap { file -> violationsIn(file.readText()).map { "${file.path}: $it" } }
                .toList()
        assertEquals(emptyList<String>(), violations)
    }

    @Test
    fun `checker accepts argument lists with summary and bare mentions`() {
        assertEquals(emptyList<String>(), violationsIn("""就 end_not_done（cause 用 blocked，summary 说明卡在哪）。"""))
        assertEquals(emptyList<String>(), violationsIn("""end_not_done(cause=blocked, summary)"""))
        assertEquals(emptyList<String>(), violationsIn("""或者 end_not_done。"""))
    }

    @Test
    fun `checker rejects argument lists without summary`() {
        assertEquals(1, violationsIn("""一直这样就 end_not_done(cause=blocked)。""").size)
        assertEquals(1, violationsIn("""一直这样就 end_not_done（cause 用 blocked）。""").size)
        assertEquals(1, violationsIn("""end_not_done (cause=blocked)""").size)
        assertEquals(2, violationsIn("""end_not_done(cause=blocked) 或 end_not_done（cause=impossible）""").size)
    }

    private fun violationsIn(source: String): List<String> =
        ARGUMENTS
            .findAll(source)
            .filterNot { "summary" in it.groupValues[1] }
            .map { it.value }
            .toList()

    private companion object {
        val ARGUMENTS = Regex("""end_not_done\s*[(（]([^)）]*)[)）]""")
    }
}
