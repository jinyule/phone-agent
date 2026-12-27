package dev.phoneagent.core.tools

import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.LaunchRefusal
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.screen.ScreenFormatter
import dev.phoneagent.core.testing.FakeContext
import dev.phoneagent.core.testing.FakeScreen
import dev.phoneagent.core.testing.Golden
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.call
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

/**
 * What the model reads of a launch refused for a known kind of reason (`ActionOutcome.Status.
 * LaunchRefused`), byte for byte against `prompt-surface/results/launch-refusals.expected.txt`:
 * each kind, for an app, a link and a system intent, without a read back and with a shown one.
 */
class LaunchRefusalTextsTest {
    private val tools = PhaseOneTools.create(ScreenFormatter(lexicon = Screens.LEXICON)).associateBy { it.def.name }

    private suspend fun launch(
        tool: String,
        args: String,
        outcome: ActionOutcome,
    ): ToolResult {
        val screen = FakeScreen().apply { onLaunch = { outcome } }
        return tools.getValue(tool).execute(call(tool, args), FakeContext(screen))
    }

    @Test
    fun `results - each kind of refused launch, for an app, a link and a system intent`() =
        runTest {
            val sections = ArrayList<String>()
            for (reason in LaunchRefusal.entries) {
                for ((name, tool, args) in TARGETS) {
                    val result = launch(tool, args, ActionOutcome(ActionOutcome.Status.LaunchRefused(reason), UNKNOWN))
                    sections += "$reason, $name: ${result.status} ${result.details}\n${result.surface()}"
                }
            }
            val shown =
                launch(
                    "phone_launch",
                    APP,
                    ActionOutcome(
                        ActionOutcome.Status.LaunchRefused(LaunchRefusal.IN_USE_ON_MAIN),
                        UNKNOWN,
                        Samples.chatWith("s12"),
                    ),
                )
            sections += "IN_USE_ON_MAIN, an app, with a read back shown: ${shown.status} ${shown.details}\n" +
                shown.surface()

            Golden.assertMatches("results/launch-refusals.expected.txt", sections.joinToString("\n\n=====\n\n"))
        }

    @Test
    fun `every refused launch is REFUSED and names its kind`() =
        runTest {
            val wrong = ArrayList<String>()
            for (reason in LaunchRefusal.entries) {
                val result =
                    launch("phone_launch", LINK, ActionOutcome(ActionOutcome.Status.LaunchRefused(reason), UNKNOWN))
                val details = result.details.orEmpty()
                val named =
                    details["outcome"] == JsonPrimitive("launch_refused") &&
                        details["launchRefusal"] == JsonPrimitive(reason.name)
                if (result.status != ToolStatus.REFUSED || !named || ToolResult.SCREEN in details) {
                    wrong += "$reason: ${result.status} $details"
                }
            }
            assertEquals(emptyList<String>(), wrong)
        }

    @Test
    fun `a refused launch whose target is not named is told as an app's`() {
        val app = LaunchTarget.App("com.example.mail")
        val link = LaunchTarget.Link("https://example.com/a")
        val asApp = LaunchRefusal.entries.map { launchRefusedLine(it, null) }

        assertEquals(LaunchRefusal.entries.map { launchRefusedLine(it, app) }, asApp)
        assertNotEquals(LaunchRefusal.entries.map { launchRefusedLine(it, link) }, asApp, "a link is told otherwise")
    }

    private companion object {
        val UNKNOWN = ActionOutcome.Effect.UNKNOWN
        const val APP = """{"app":"com.example.mail"}"""
        const val LINK = """{"link":"https://example.com/a"}"""

        val TARGETS =
            listOf(
                Triple("an app", "phone_launch", APP),
                Triple("a link", "phone_launch", LINK),
                Triple("a system intent", "phone_intent", """{"kind":"timer","seconds":60}"""),
            )
    }
}
