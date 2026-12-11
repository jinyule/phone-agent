package dev.phoneagent.buildlogic

import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/**
 * `phoneagent.session-replay` with a live import, in a real clone laid out as this repository
 * (`core/src/main`, `eval/`, `docs/`): what git finds about the commit `live.json` names reaches
 * the test task as `phoneagent.liveCommit` and `phoneagent.liveCoreChanges` (WP11 design §7.2).
 */
class LiveBuildSourceTest {
    @TempDir
    lateinit var dir: File

    private val repo: File get() = File(dir, "repo")
    private val pulled: File get() = File(dir, "pulled")

    private fun write(
        path: String,
        text: String,
    ) {
        val file = File(repo, path)
        file.parentFile.mkdirs()
        file.writeText(text)
    }

    private fun git(vararg args: String): String {
        val command =
            listOf("git", "-c", "user.name=test", "-c", "user.email=test@example.invalid", "-c", "commit.gpgsign=false")
        val process = ProcessBuilder(command + args).directory(repo).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
        return output.trim()
    }

    /** Commits the working tree and returns the commit. */
    private fun commit(): String {
        git("add", "-A")
        git("commit", "-q", "-m", "state")
        return git("rev-parse", "HEAD")
    }

    /** A `live.json` in [into] naming [commit] on its line, as `LiveManifest.encode` writes the field. */
    private fun pull(
        commit: String,
        into: File = pulled,
    ) {
        into.mkdirs()
        File(into, "live.json").writeText(
            "{\n    \"format\": 1,\n    \"description\": \"d\",\n    \"commit\": \"$commit\",\n" +
                "    \"device\": {\n        \"packages\": {\n            \"commit\": \"${"f".repeat(40)}\"\n" +
                "        }\n    }\n}\n",
        )
    }

    /** `:core:showTestArguments` with the live import of [session]. */
    private fun runner(session: File = pulled): GradleRunner =
        GradleRunner
            .create()
            .withProjectDir(repo)
            .withPluginClasspath()
            .withEnvironment(System.getenv() - "CI")
            .withArguments(
                ":core:showTestArguments",
                "--stacktrace",
                "-PsessionSnapshot=record",
                "-PliveSession=${session.path}",
                "-PliveName=web-cart",
            )

    /** The `-Dphoneagent.liveCommit` and `-Dphoneagent.liveCoreChanges` arguments of `:core:test`. */
    private fun build(session: File = pulled): List<String> {
        val output = runner(session).build().output
        return output
            .lines()
            .single { it.startsWith("ARGS [") }
            .removePrefix("ARGS [")
            .removeSuffix("]")
            .split(", ")
            .filter { it.startsWith("-Dphoneagent.liveCommit=") || it.startsWith("-Dphoneagent.liveCoreChanges=") }
    }

    private fun found(
        commit: String,
        changes: String,
    ) = listOf("-Dphoneagent.liveCommit=$commit", "-Dphoneagent.liveCoreChanges=$changes")

    @BeforeEach
    fun createClone() {
        repo.mkdirs()
        git("init", "-q")
        write("settings.gradle", "rootProject.name = 'live-build'\ninclude 'core'\n")
        write(".gitignore", ".gradle/\nbuild/\ncore/build/\n*.ignored\n")
        write(
            "core/build.gradle",
            """
            plugins {
                id 'java'
                id 'phoneagent.session-replay'
            }
            tasks.register('showTestArguments') {
                def test = tasks.named('test')
                doLast {
                    println("ARGS " + test.get().allJvmArgs.findAll { it.startsWith('-Dphoneagent.') })
                }
            }
            """.trimIndent(),
        )
        write("core/src/main/java/A.java", "class A {}\n")
        write("core/src/main/java/D.java", "class D {}\n")
        write("eval/src/main/kotlin/E.kt", "class E\n")
        write("docs/design/d.md", "d\n")
    }

    @Test
    fun onlyEvalAndDocsChangedSinceTheCommitIsNoCoreChange() {
        val base = commit()
        pull(base)
        write("eval/src/main/kotlin/E.kt", "class E2\n")
        write("docs/design/d.md", "d2\n")
        commit()
        write("docs/design/new.md", "new\n")
        write("eval/src/main/kotlin/E.kt", "class E3\n")
        write("core/src/main/java/scratch.ignored", "ignored\n")
        assertEquals(found(base, "0"), build())
    }

    @Test
    fun eachChangeUnderCoreSrcMainCounts() {
        val base = commit()
        pull(base)
        val steps =
            listOf(
                "untracked" to { write("core/src/main/java/B.java", "class B {}\n") },
                "committed" to { commit() },
                "not committed" to { write("core/src/main/java/A.java", "class A { int x; }\n") },
                "staged" to {
                    write("core/src/main/java/C.java", "class C {}\n")
                    git("add", "core/src/main/java/C.java")
                },
                "deleted" to { File(repo, "core/src/main/java/D.java").delete() },
            )
        val counts =
            steps.map { (step, change) ->
                change()
                step to build()
            }
        // B untracked, then committed; A changed; C staged; D deleted.
        val want =
            listOf(
                "untracked" to "1",
                "committed" to "1",
                "not committed" to "2",
                "staged" to "3",
                "deleted" to "4",
            )
        assertEquals(want.map { (step, n) -> step to found(base, n) }, counts)
    }

    @Test
    fun aCommitThisCloneDoesNotHaveIsUnknown() {
        commit()
        val absent = "ab".repeat(20)
        pull(absent)
        assertEquals(found(absent, "unknown"), build())
    }

    @Test
    fun aValueGitResolvesToACommitButIsNotThatCommitIsUnknown() {
        // Only the commit itself is checked: a name or a tag object is not what the phone built from.
        val base = commit()
        val named = "cd".repeat(20)
        git("tag", named)
        git("tag", "-a", "annotated", "-m", "synthetic")
        val tag = git("rev-parse", "annotated")
        val cells = listOf("the commit" to base, "a tag named as a commit" to named, "a tag object" to tag)
        val got =
            cells.map { (cell, commit) ->
                pull(commit)
                cell to build()
            }
        val want =
            listOf("the commit" to found(base, "0")) +
                cells.drop(1).map { (cell, value) -> cell to found(value, "unknown") }
        assertEquals(want, got)
    }

    @Test
    fun gitFailingOnACommitThisCloneHasFailsTheBuildWithoutQuotingIt() {
        // The commit is any 40 hex digits live.json gives, which a key could be.
        val base = commit()
        pull(base)
        val tree = git("rev-parse", "$base^{tree}")
        val loose = File(repo, ".git/objects/${tree.take(2)}/${tree.drop(2)}")
        assertTrue(loose.delete(), "the commit's tree is gone, so git diff fails on it")
        val output = runner().buildAndFail().output
        assertTrue("git failed with exit code" in output && "live import's commit" in output, output)
        assertFalse(base in output, output)
    }

    @Test
    fun aLinkForTheImportDirectoryOrForLiveJsonChecksNothing() {
        // What is checked is what the test JVM imports, which refuses a link; nothing is read through one.
        val base = commit()
        val cells =
            listOf<Pair<String, (File, File) -> Unit>>(
                "neither a link" to { session, _ -> pull(base, session) },
                "the import directory a link" to { session, elsewhere ->
                    pull(base, elsewhere)
                    Files.createSymbolicLink(session.toPath(), elsewhere.toPath())
                },
                "live.json a link" to { session, elsewhere ->
                    pull(base, elsewhere)
                    session.mkdirs()
                    Files.createSymbolicLink(File(session, "live.json").toPath(), File(elsewhere, "live.json").toPath())
                },
            )
        val got =
            cells.mapIndexed { i, (cell, make) ->
                val session = File(dir, "cell-$i/pulled")
                session.parentFile.mkdirs()
                make(session, File(dir, "cell-$i/elsewhere"))
                cell to build(session)
            }
        val want = cells.map { (cell, _) -> cell to if (cell == "neither a link") found(base, "0") else emptyList() }
        assertEquals(want, got)
    }

    @Test
    fun aLiveJsonThatCannotBeReadChecksNothingAndNamesNoPath() {
        // The test JVM refuses the file by its place; an IOException's message is its path.
        val base = commit()
        val session = File(dir, "$MARKED/pulled")
        pull(base, session)
        val manifest = File(session, "live.json").toPath()
        Files.setPosixFilePermissions(manifest, PosixFilePermissions.fromString("---------"))
        assumeFalse(Files.isReadable(manifest), "this user reads files it may not (root)")
        val output = runner(session).build().output
        val args = output.lines().single { it.startsWith("ARGS [") }
        assertFalse("liveCommit" in args || "liveCoreChanges" in args, args)
        assertEquals(emptyList<String>(), output.lines().filter { MARKED in it && it != args }, output)
    }

    @Test
    fun noLiveJsonOrNoFullCommitInItChecksNothing() {
        commit()
        val written = File(dir, "written")
        val cells =
            listOf(
                "no live.json" to { pulled.mkdirs() },
                "a short commit" to { pull("abc1234") },
                "an option for git" to { pull("--output=${written.path}") },
                "an upper-case commit" to { pull("AB".repeat(20)) },
                "a SHA-256 commit" to { pull("ab".repeat(32)) },
            )
        val got =
            cells.map { (cell, make) ->
                pulled.deleteRecursively()
                make()
                cell to build()
            }
        assertEquals(cells.map { it.first to emptyList<String>() }, got)
        assertFalse(written.exists(), "a value that is not a commit never reaches git")
    }

    private companion object {
        /** A directory of the import, as the path an IOException's message would give. */
        const val MARKED = "synthetic-unreadable-dir-mq"
    }
}
