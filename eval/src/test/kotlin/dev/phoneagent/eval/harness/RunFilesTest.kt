package dev.phoneagent.eval.harness

import dev.phoneagent.eval.evidence.RunMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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

    /** Where links lead: beside the run directories, never under them. */
    @TempDir
    lateinit var outsideRoot: Path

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
    fun aLinkAtTheTopOrAsATaskOrRunDirectoryIsRefusedBeforeAnythingIsListedThroughIt() {
        val outside = Files.createDirectories(outside("t/b-1"))
        val cases =
            mapOf(
                "top" to { dir: Path -> Files.createSymbolicLink(dir.resolve(SUMMARY_MD), victim()) },
                "task" to { dir: Path -> Files.createSymbolicLink(dir.resolve("t"), outside.parent) },
                "run" to { dir: Path ->
                    Files.createSymbolicLink(Files.createDirectories(dir.resolve("t")).resolve("b-1"), outside)
                },
            )
        val outcomes =
            cases.map { (name, link) ->
                val dir = Files.createDirectories(root.resolve("case-$name"))
                val made = link(dir)
                "$made $LINK_MESSAGE" to runCatching { RunFiles(dir).runs() }.exceptionOrNull()?.message
            }
        assertEquals(outcomes.map { it.first }, outcomes.map { it.second })
    }

    @Test
    fun aRunsFileOrDirectoryThatIsALinkIsNeitherReadNorWrittenThrough() {
        val run = Files.createDirectories(root.resolve("t/b-1"))
        val session = Files.createSymbolicLink(run.resolve("phone-session"), Files.createDirectories(outside("s")))
        Files.writeString(outside("s/session.jsonl"), "{}")
        val record = Files.createSymbolicLink(run.resolve(RUN_RECORD), victim())
        val judgment = Files.createSymbolicLink(run.resolve(JUDGMENT), victim())
        val files = RunFiles(root)
        val failures =
            listOf(
                runCatching { files.read(session.resolve("session.jsonl")) },
                runCatching { files.exists(session.resolve("session.jsonl")) },
                runCatching { files.read(record) },
                runCatching { files.exists(record) },
                runCatching { files.write(judgment, "{}") },
                runCatching { files.write(session.resolve(JUDGMENT), "{}") },
            ).map { it.exceptionOrNull()?.message }
        val expected = listOf(session, session, record, record, judgment, session).map { "$it $LINK_MESSAGE" }
        assertEquals(expected, failures)
        assertEquals("sentinel", Files.readString(victim()))
        assertFalse(Files.exists(outside("s").resolve(JUDGMENT)))
    }

    @Test
    fun aMissingFileIsNotThereAndOneThatIsThereIs() {
        val files = RunFiles(root)
        files.write(root.resolve("x.txt"), "x")
        assertEquals(listOf(true, false), listOf("x.txt", "y.txt").map { files.exists(root.resolve(it)) })
    }

    @Test
    fun onlyFilesUnderTheRootAreReadOrWritten() {
        Files.createDirectories(root.resolve("a"))
        val files = RunFiles(root.resolve("a"))
        val paths = listOf(root.resolve("x.txt"), root.resolve("a/../x.txt"), root.resolve("a/b/../../x.txt"))
        val failures = paths.map { runCatching { files.write(it, "x") }.exceptionOrNull()?.message }
        assertEquals(paths.map { "$it is not under ${root.resolve("a")}" }, failures)
        assertFalse(Files.exists(root.resolve("x.txt")))
    }

    @Test
    fun aResultReplacesTheFileAndLeavesNothingBeside() {
        val files = RunFiles(root)
        val file = root.resolve(JUDGMENT)
        files.write(file, "first")
        files.write(file, "second")
        assertEquals("second", Files.readString(file))
        assertEquals(listOf(JUDGMENT), Files.list(root).use { it.toList() }.map { it.fileName.toString() })
    }

    @Test
    fun aResultThatCannotReplaceTheFileLeavesNoNewFileBehind() {
        val file = Files.createDirectories(root.resolve(JUDGMENT))
        Files.writeString(file.resolve("inside"), "x")
        val failure = assertThrows<HarnessException> { RunFiles(root).write(file, "{}") }
        assertTrue(failure.message!!.startsWith("cannot write $file"), failure.message)
        assertEquals(listOf(JUDGMENT), Files.list(root).use { it.toList() }.map { it.fileName.toString() })
    }

    /** A file outside every run directory, holding `sentinel`. */
    private fun victim(): Path = outside("victim.txt").also { if (!Files.exists(it)) Files.writeString(it, "sentinel") }

    /** [path] in a directory beside the run directories, its parent created. */
    private fun outside(path: String): Path = outsideRoot.resolve(path).also { Files.createDirectories(it.parent) }

    @Test
    fun aFileInAMissingDirectoryCannotBeWritten() {
        val file = root.resolve("gone/summary.json")
        val failure = assertThrows<HarnessException> { RunFiles(root).write(file, "{}") }
        assertTrue(failure.message!!.startsWith("cannot write $file"), failure.message)
    }
}

private const val LINK_MESSAGE = "is a symbolic link; the judge follows none in a run directory"
