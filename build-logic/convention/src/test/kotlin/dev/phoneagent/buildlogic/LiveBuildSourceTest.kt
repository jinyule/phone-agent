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
 * (`core/src/main`, the files the app's owners come from, `eval/`, `docs/`): what git finds about
 * the commit `live.json` names reaches the test task as `phoneagent.liveCommit`,
 * `phoneagent.liveCoreChanges` and `phoneagent.liveOwnersChanges`.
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

    /**
     * Runs git in the clone, without the maintenance a commit may start: it goes on in the background
     * after the commit returns, and packs or deletes the loose objects a test works on.
     */
    private fun git(vararg args: String): String {
        val settings =
            listOf(
                "user.name=test",
                "user.email=test@example.invalid",
                "commit.gpgsign=false",
                "maintenance.auto=false",
            )
        val command = listOf("git") + settings.flatMap { listOf("-c", it) }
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

    /** The `-Dphoneagent.liveCommit`, `…liveCoreChanges` and `…liveOwnersChanges` arguments of `:core:test`. */
    private fun build(session: File = pulled): List<String> {
        val output = runner(session).build().output
        return output
            .lines()
            .single { it.startsWith("ARGS [") }
            .removePrefix("ARGS [")
            .removeSuffix("]")
            .split(", ")
            .filter { argument -> BUILD_ARGUMENTS.any { argument.startsWith("-Dphoneagent.$it=") } }
    }

    private fun found(
        commit: String,
        changes: String,
        owners: String = "0",
    ) = listOf(
        "-Dphoneagent.liveCommit=$commit",
        "-Dphoneagent.liveCoreChanges=$changes",
        "-Dphoneagent.liveOwnersChanges=$owners",
    )

    @BeforeEach
    fun createClone() {
        repo.mkdirs()
        git("init", "-q")
        write(SETTINGS, "rootProject.name = \"live-build\"\ninclude(\"core\")\n")
        write(ROOT_BUILD, "// The root build script.\n")
        write(VERSIONS, "[versions]\nkotlin = \"2.0.0\"\n")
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
        write(APP_GRADLE, "android { defaultConfig { applicationId = \"dev.phoneagent\" } }\n")
        write(CONVENTIONS, "class AndroidApplicationConventionPlugin\n")
        write(QUALITY, "class QualityConventionPlugin\n")
        write(LIBRARY_GRADLE, "plugins { id(\"phoneagent.android.library\") }\n")
        write(STRINGS, strings("PhoneAgent", "PhoneAgent screen control"))
        write(ZH_STRINGS, strings("PhoneAgent", "PhoneAgent 屏幕控制"))
        write(APP_TASKS, "private val NAME_LOCALES = listOf(Locale.ENGLISH, Locale.SIMPLIFIED_CHINESE)\n")
        write(PRODUCT_OWNERS, "val PRODUCT_OWN_LABELS = setOf(\"PhoneAgent\")\n")
        write("app/src/main/kotlin/dev/phoneagent/app/Other.kt", "class Other\n")
        write("app/src/main/res/drawable/icon.xml", "<vector/>\n")
    }

    /** A `strings.xml` naming the app [name] and its accessibility service [label]. */
    private fun strings(
        name: String,
        label: String,
    ) = "<resources>\n    <string name=\"app_name\">$name</string>\n" +
        "    <string name=\"accessibility_service_label\">$label</string>\n</resources>\n"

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
        // The app's own code and resources other than its owners' are not what the phone judged with.
        write("app/src/main/kotlin/dev/phoneagent/app/Other.kt", "class Other2\n")
        write("app/src/main/res/drawable/icon.xml", "<vector />\n")
        assertEquals(found(base, "0"), build())
    }

    @Test
    fun theAppsNamesChangedSinceTheCommitAreAnOwnersChangeThoughCoreIsTheSame() {
        // The phone judged with the names of the commit's build; the import, with this checkout's.
        val base = commit()
        pull(base)
        write(ZH_STRINGS, strings("PhoneAgent", "PhoneAgent 屏幕操控"))
        commit()
        val onlyTheLabel = build()
        write(PRODUCT_OWNERS, "val PRODUCT_OWN_LABELS = setOf(\"PhoneAgent 屏幕操控\")\n")
        commit()
        assertEquals(
            listOf(
                "the Chinese accessibility label" to found(base, "0", "1"),
                "and the constants core's tests take for it" to found(base, "0", "2"),
            ),
            listOf(
                "the Chinese accessibility label" to onlyTheLabel,
                "and the constants core's tests take for it" to build(),
            ),
        )
    }

    @Test
    fun eachFileTheOwnersComeFromCounts() {
        val base = commit()
        pull(base)
        val cells =
            listOf(
                "the package" to { write(APP_GRADLE, "android { defaultConfig { applicationId = \"dev.x\" } }\n") },
                "how the application plugin is applied" to { write(CONVENTIONS, "class Changed\n") },
                "another convention plugin" to { write(QUALITY, "class Changed\n") },
                "the root build script" to { write(ROOT_BUILD, "// Changed.\n") },
                "the settings" to { write(SETTINGS, "rootProject.name = \"live-build\"\ninclude(\"core\")\n// x\n") },
                "the dependencies' versions" to { write(VERSIONS, "[versions]\nkotlin = \"2.1.0\"\n") },
                "a library's build file" to { write(LIBRARY_GRADLE, "plugins { id(\"changed\") }\n") },
                "names a library gives" to { write(LIBRARY_STRINGS, strings("A", "B")) },
                "names a module two directories deep gives" to {
                    write("libs/extra/src/main/res/values-en/strings.xml", strings("A", "B"))
                },
                "names in a resource directory outside src" to {
                    write("app/extra-res/values-en/strings.xml", strings("A", "B"))
                },
                "the English names" to { write(STRINGS, strings("PhoneAgent", "Changed")) },
                "the Chinese names" to { write(ZH_STRINGS, strings("改了", "PhoneAgent 屏幕控制")) },
                "a language more" to { write("app/src/main/res/values-fr/strings.xml", strings("A", "B")) },
                "names a build type gives" to { write("app/src/debug/res/values/names.xml", strings("A", "B")) },
                "the languages the names are read in" to { write(APP_TASKS, "private val NAME_LOCALES = listOf()\n") },
                "the constants core's tests take" to { write(PRODUCT_OWNERS, "val PRODUCT_OWN_LABELS = setOf()\n") },
            )
        val got =
            cells.map { (cell, change) ->
                change()
                val found = build()
                git("reset", "-q", "--hard")
                git("clean", "-fdq")
                cell to found
            }
        assertEquals(cells.map { (cell, _) -> cell to found(base, "0", "1") }, got)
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
    fun aFileTheOwnersComeFromThatTheCheckoutDoesNotHaveLeavesThemUnknown() {
        // Moved since the list was written, say: the names the phone judged with would go unchecked.
        commit()
        git("rm", "-q", APP_TASKS)
        val moved = commit()
        pull(moved)
        assertEquals(found(moved, "0", "unknown"), build())
    }

    @Test
    fun aCommitThisCloneDoesNotHaveIsUnknown() {
        commit()
        val absent = "ab".repeat(20)
        pull(absent)
        assertEquals(found(absent, "unknown", "unknown"), build())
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
                cells.drop(1).map { (cell, value) -> cell to found(value, "unknown", "unknown") }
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
        assertFalse(BUILD_ARGUMENTS.any { it in args }, args)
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

        /** The system properties of what git found, after `phoneagent.`. */
        val BUILD_ARGUMENTS = listOf("liveCommit", "liveCoreChanges", "liveOwnersChanges")

        const val APP_GRADLE = "app/build.gradle.kts"
        const val PLUGINS = "build-logic/convention/src/main/kotlin/dev/phoneagent/buildlogic"
        const val CONVENTIONS = "$PLUGINS/AndroidConventions.kt"
        const val QUALITY = "$PLUGINS/QualityConventionPlugin.kt"
        const val SETTINGS = "settings.gradle.kts"
        const val ROOT_BUILD = "build.gradle.kts"
        const val VERSIONS = "gradle/libs.versions.toml"
        const val LIBRARY_GRADLE = "privileged/build.gradle.kts"
        const val LIBRARY_STRINGS = "privileged/src/main/res/values-en/strings.xml"
        const val STRINGS = "app/src/main/res/values/strings.xml"
        const val ZH_STRINGS = "app/src/main/res/values-zh-rCN/strings.xml"
        const val APP_TASKS = "app/src/main/kotlin/dev/phoneagent/app/task/AppTasks.kt"
        const val PRODUCT_OWNERS = "core/src/testFixtures/kotlin/dev/phoneagent/core/testing/ProductOwners.kt"
    }
}
