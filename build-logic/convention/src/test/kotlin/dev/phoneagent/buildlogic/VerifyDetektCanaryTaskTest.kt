package dev.phoneagent.buildlogic

import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `verifyDetektCanary` over a checkstyle report written here: which expected entries a finding meets. */
class VerifyDetektCanaryTaskTest {
    @TempDir
    lateinit var dir: File

    private val findings =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <checkstyle version="4.3">
        <file name="config/detekt/canary/Canary.kt">
            <error line="3" message="The method `a.b.Settings.put` is out." source="detekt.ForbiddenMethodCall/s" />
            <error line="4" message="Empty catch block detected." source="detekt.EmptyCatchBlock" />
        </file>
        <file name="config/detekt/canary/app/App.kt">
            <error line="5" message="Not-null assertion." source="detekt.UnsafeCallOnNullableType" />
        </file>
        </checkstyle>
        """.trimIndent()

    /**
     * Runs the task with [expected] as expected-rules.txt, over a canary of [sources] (paths under
     * config/detekt/canary); the marker it wrote.
     */
    private fun verify(
        expected: String,
        sources: List<String> = listOf("Canary.kt", "app/App.kt", "Other.kt"),
    ): String {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val canary = File(dir, "config/detekt/canary").apply { deleteRecursively() }
        for (source in sources) File(canary, source).apply { parentFile.mkdirs() }.writeText("// canary\n")
        val checkstyle = File(dir, "canary.xml").apply { writeText(findings) }
        val rules = File(dir, "canary/expected-rules.txt").apply { parentFile.mkdirs() }
        rules.writeText(expected)
        val verified = File(dir, "verified")
        val task =
            project.tasks
                .register("verifyDetektCanary", VerifyDetektCanaryTask::class.java) {
                    report.set(checkstyle)
                    expectedRules.set(rules)
                    this.sources.set(canary)
                    sourcesPath.set("config/detekt/canary")
                    marker.set(verified)
                }.get()
        task.verify()
        return verified.readText()
    }

    @Test
    fun aRuleAloneNeedsAnyFindingOfIt() {
        val marker = verify("# comment\nEmptyCatchBlock\n\nForbiddenMethodCall/s  # any of its methods\n")
        assertEquals("EmptyCatchBlock\nForbiddenMethodCall/s\n", marker)
    }

    @Test
    fun aRuleWithTextNeedsAFindingOfItWhoseMessageHoldsTheText() {
        assertEquals(
            "ForbiddenMethodCall/s `a.b.Settings.put`\n",
            verify("ForbiddenMethodCall/s `a.b.Settings.put`\n"),
        )
        val both = "ForbiddenMethodCall/s `a.b.Settings.put`\nForbiddenMethodCall/s `a.b.Settings.putInt`\n"
        val missing = assertThrows<GradleException> { verify(both) }
        val only = "[ForbiddenMethodCall/s `a.b.Settings.putInt`]"
        assertTrue(missing.message.orEmpty().contains(only), missing.message)
    }

    @Test
    fun theTextOfAnotherRulesFindingDoesNotCount() {
        val missing = assertThrows<GradleException> { verify("EmptyCatchBlock `a.b.Settings.put`\n") }
        assertTrue(missing.message.orEmpty().contains("[EmptyCatchBlock `a.b.Settings.put`]"), missing.message)
    }

    @Test
    fun aRuleMustNotFireInAFileWhosePathHoldsAnAbsentLinesPath() {
        val marker = verify("EmptyCatchBlock\n!ForbiddenMethodCall/s canary/app/\n!EmptyCatchBlock canary/Other.kt\n")
        assertEquals("!EmptyCatchBlock canary/Other.kt\n!ForbiddenMethodCall/s canary/app/\nEmptyCatchBlock\n", marker)
        val fired =
            assertThrows<GradleException> { verify("EmptyCatchBlock\n!ForbiddenMethodCall/s canary/Canary.kt\n") }
        assertEquals(
            "detekt canary: these rules fire where they must not: [!ForbiddenMethodCall/s canary/Canary.kt].",
            fired.message,
        )
        // Another rule's finding in that file does not count.
        assertEquals(
            "!EmptyCatchBlock canary/app/\nEmptyCatchBlock\n",
            verify("EmptyCatchBlock\n!EmptyCatchBlock canary/app/\n"),
        )
        val pathless = assertThrows<GradleException> { verify("EmptyCatchBlock\n!EmptyCatchBlock\n") }
        assertEquals("expected-rules.txt: '!EmptyCatchBlock' names no path", pathless.message)
    }

    @Test
    fun anAbsentLinesPathThatIsADirectoryHoldsEveryFileUnderIt() {
        val fired = assertThrows<GradleException> { verify("EmptyCatchBlock\n!ForbiddenMethodCall/s canary/\n") }
        assertEquals(
            "detekt canary: these rules fire where they must not: [!ForbiddenMethodCall/s canary/].",
            fired.message,
        )
    }

    @Test
    fun anAbsentLinesRuleWithNoFindingAnywhereFails() {
        val typo = assertThrows<GradleException> { verify("EmptyCatchBlock\n!ForbiddenMethodCall/z canary/app/\n") }
        assertEquals(
            "expected-rules.txt: '!ForbiddenMethodCall/z canary/app/': rule 'ForbiddenMethodCall/z' has no finding in the canary",
            typo.message,
        )
    }

    @Test
    fun anAbsentLineWithNoRuleFails() {
        val empty = assertThrows<GradleException> { verify("EmptyCatchBlock\n! canary/app/\n") }
        assertEquals("expected-rules.txt: '! canary/app/' names no rule", empty.message)
    }

    @Test
    fun anAbsentLinesPathNoCanaryFileHoldsFails() {
        val typo = assertThrows<GradleException> { verify("EmptyCatchBlock\n!EmptyCatchBlock canary/apps/\n") }
        assertEquals(
            "expected-rules.txt: '!EmptyCatchBlock canary/apps/': no canary file's path holds 'canary/apps/'",
            typo.message,
        )
    }

    @Test
    fun anAbsentLineFailsOnceTheFileItIsAboutIsGone() {
        assertEquals(
            "!EmptyCatchBlock canary/Other.kt\nEmptyCatchBlock\n",
            verify("EmptyCatchBlock\n!EmptyCatchBlock canary/Other.kt\n"),
        )
        val gone =
            assertThrows<GradleException> {
                verify("EmptyCatchBlock\n!EmptyCatchBlock canary/Other.kt\n", listOf("Canary.kt", "app/App.kt"))
            }
        assertEquals(
            "expected-rules.txt: '!EmptyCatchBlock canary/Other.kt': no canary file's path holds 'canary/Other.kt'",
            gone.message,
        )
    }

    @Test
    fun anAbsentLinesPathHoldsInAFilesPathOnlyAsWholeSegments() {
        val canary = listOf("Canary.kt", "app/App.kt", "xapp/src/test/Lookalike.kt", "unscoped2/Dummy.kt")
        val lookalikes =
            listOf("app/src/test/", "canary/unscoped", "canary/unscoped/").associateWith { path ->
                runCatching { verify("EmptyCatchBlock\n!EmptyCatchBlock $path\n", canary) }.exceptionOrNull()?.message
            }
        assertEquals(
            lookalikes.mapValues { (path, _) ->
                "expected-rules.txt: '!EmptyCatchBlock $path': no canary file's path holds '$path'"
            },
            lookalikes,
        )
        // A finding in canary/app/App.kt is not in pp/, nor in canary/ap.
        val near = canary + listOf("pp/P.kt", "ap/A.kt")
        assertEquals(
            "!UnsafeCallOnNullableType canary/ap\n!UnsafeCallOnNullableType pp/\nEmptyCatchBlock\n",
            verify("EmptyCatchBlock\n!UnsafeCallOnNullableType pp/\n!UnsafeCallOnNullableType canary/ap\n", near),
        )
    }

    @Test
    fun anAbsentLinesPathMustHoldAKotlinFile() {
        val line = "EmptyCatchBlock\n!EmptyCatchBlock canary/unscoped/\n"
        val readme = assertThrows<GradleException> { verify(line, listOf("Canary.kt", "unscoped/README.txt")) }
        assertEquals(
            "expected-rules.txt: '!EmptyCatchBlock canary/unscoped/': no canary file's path holds 'canary/unscoped/'",
            readme.message,
        )
        assertEquals(
            "!EmptyCatchBlock canary/scripts/\nEmptyCatchBlock\n",
            assertDoesNotThrow {
                verify(
                    "EmptyCatchBlock\n!EmptyCatchBlock canary/scripts/\n",
                    listOf("Canary.kt", "scripts/b.gradle.kts"),
                )
            },
        )
    }

    @Test
    fun aRuleWithNoFindingFailsAsDoesAnEmptyList() {
        assertThrows<GradleException> { verify("MagicNumber\n") }
        val empty = assertThrows<GradleException> { verify("# nothing\n") }
        assertEquals("expected-rules.txt lists no rules", empty.message)
    }
}
