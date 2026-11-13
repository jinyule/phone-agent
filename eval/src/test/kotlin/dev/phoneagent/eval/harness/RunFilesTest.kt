package dev.phoneagent.eval.harness

import dev.phoneagent.eval.evidence.RunMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class RunFilesTest {
    @TempDir
    lateinit var root: Path

    private fun dirs(vararg paths: String) = paths.forEach { Files.createDirectories(root.resolve(it)) }

    @Test
    fun runsAreSortedByTaskThenModeThenNumberAndTopLevelFilesAreNotTasks() {
        dirs("b-task/a-10", "b-task/a-2", "a-task/b-1", "a-task/a-1")
        Files.writeString(root.resolve(MANIFEST), "{}")
        assertEquals(
            listOf(
                RunKey("a-task", RunMode.A, 1),
                RunKey("a-task", RunMode.B, 1),
                RunKey("b-task", RunMode.A, 2),
                RunKey("b-task", RunMode.A, 10),
            ),
            RunFiles(root).runs(),
        )
    }

    @Test
    fun aDirectoryInATaskDirectoryNotNamedLikeARunIsRefused() {
        val names = listOf("c-1", "a-0", "a-01", "A-1", "a-1x", "a1", "a-10000", "a-")
        assertAll(names.map { name -> { assertRefused(name, Files::createDirectories) } })
    }

    @Test
    fun aFileInATaskDirectoryIsRefusedEvenWhenNamedLikeARun() {
        assertAll(listOf("a-1", "notes.txt").map { name -> { assertRefused(name, Files::createFile) } })
    }

    /** A run directory holding only `t/<name>`, made by [create], is refused for it. */
    private fun assertRefused(
        name: String,
        create: (Path) -> Path,
    ) {
        val dir = Files.createDirectories(root.resolve("case-$name"))
        val entry = create(Files.createDirectories(dir.resolve("t")).resolve(name))
        val failure = assertThrows<HarnessException>(name) { RunFiles(dir).runs() }
        assertEquals("$entry is not a run directory (<mode>-<n>)", failure.message)
    }

    @Test
    fun theLargestRunNumberIsAccepted() {
        dirs("t/b-9999")
        assertEquals(listOf(RunKey("t", RunMode.B, 9999)), RunFiles(root).runs())
    }

    @Test
    fun aMissingRunDirectoryCannotBeListed() {
        val failure = assertThrows<HarnessException> { RunFiles(root.resolve("gone")).runs() }
        assertTrue(failure.message!!.startsWith("cannot list ${root.resolve("gone")}"), failure.message)
    }

    @Test
    fun theDirectoryOfARunIsUnderTheRoot() {
        assertEquals(root.resolve("t/a-3"), RunFiles(root).dirOf(RunKey("t", RunMode.A, 3)))
    }

    @Test
    fun filesAreReadAsUtf8AndWrittenBack() {
        val files = RunFiles(root)
        val file = root.resolve("x.txt")
        files.write(file, "判定 ✓")
        assertEquals("判定 ✓", files.read(file))
        files.write(file, "again")
        assertEquals("again", files.read(file))
    }

    @Test
    fun aMissingFileCannotBeRead() {
        val file = root.resolve("missing.json")
        val failure = assertThrows<HarnessException> { RunFiles(root).read(file) }
        assertTrue(failure.message!!.startsWith("cannot read $file"), failure.message)
    }

    @Test
    fun aFileInAMissingDirectoryCannotBeWritten() {
        val file = root.resolve("gone/summary.json")
        val failure = assertThrows<HarnessException> { RunFiles(root).write(file, "{}") }
        assertTrue(failure.message!!.startsWith("cannot write $file"), failure.message)
    }
}
