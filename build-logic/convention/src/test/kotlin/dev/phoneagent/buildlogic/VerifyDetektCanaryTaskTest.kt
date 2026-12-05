package dev.phoneagent.buildlogic

import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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
        </checkstyle>
        """.trimIndent()

    /** Runs the task with [expected] as expected-rules.txt; the marker it wrote. */
    private fun verify(expected: String): String {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val checkstyle = File(dir, "canary.xml").apply { writeText(findings) }
        val rules = File(dir, "canary/expected-rules.txt").apply { parentFile.mkdirs() }
        rules.writeText(expected)
        val verified = File(dir, "verified")
        val task =
            project.tasks
                .register("verifyDetektCanary", VerifyDetektCanaryTask::class.java) {
                    report.set(checkstyle)
                    expectedRules.set(rules)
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
            "!UnsafeCallOnNullableType canary/\nEmptyCatchBlock\n",
            verify("EmptyCatchBlock\n!UnsafeCallOnNullableType canary/\n"),
        )
        val pathless = assertThrows<GradleException> { verify("EmptyCatchBlock\n!EmptyCatchBlock\n") }
        assertEquals("expected-rules.txt: '!EmptyCatchBlock' names no path", pathless.message)
    }

    @Test
    fun aRuleWithNoFindingFailsAsDoesAnEmptyList() {
        assertThrows<GradleException> { verify("UnsafeCallOnNullableType\n") }
        val empty = assertThrows<GradleException> { verify("# nothing\n") }
        assertEquals("expected-rules.txt lists no rules", empty.message)
    }
}
