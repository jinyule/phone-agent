package dev.phoneagent.app.ui.setup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupIssue
import dev.phoneagent.app.setup.SetupMode
import dev.phoneagent.app.setup.SetupStep
import dev.phoneagent.app.setup.StepStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The setup's words: every step, status, issue, action and mode has its own, in both languages. */
@RunWith(AndroidJUnit4::class)
class SetupTextTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Every text the setup screens can show, by what it is for. */
    private fun texts(): Map<String, String> =
        SetupStep.entries.associate { "$it" to context.getString(stepTitle(it)) } +
            (StepStatus.entries - StepStatus.NOT_NEEDED).associate { "$it" to context.getString(statusText(it)!!) } +
            SetupIssue.entries.associate { "$it" to context.getString(issueText(it)) } +
            SetupAction.entries.associate { "action $it" to context.getString(actionText(it)) } +
            SetupMode.entries.associate { "mode $it" to context.getString(modeText(it)) }

    private fun assertEveryTextIsItsOwn() {
        val texts = texts()
        assertEquals(emptyList<String>(), texts.filterValues { it.isBlank() }.keys.toList())
        val shared =
            texts.entries
                .groupBy({ it.value }, { it.key })
                .values
                .filter { it.size > 1 }
                // Both mean the same to the user: no background screen on this phone.
                .filterNot { it.toSet() == setOf("BACKGROUND_SCREEN_PROBE_FAILED", "BACKGROUND_SCREEN_CREATE_FAILED") }
        assertEquals(emptyList<List<String>>(), shared)
    }

    @Test
    fun `every part of the setup has its own text`() {
        assertEveryTextIsItsOwn()
        assertNull("a step that is not needed is not shown", statusText(StepStatus.NOT_NEEDED))
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun `every part of the setup has its own text in Chinese`() {
        assertEveryTextIsItsOwn()
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun `in Chinese the helper is the enhanced service, never the assistant`() {
        assertEquals("增强服务", context.getString(stepTitle(SetupStep.HELPER)))
        val assistant = texts().filterValues { "助手" in it }.keys.toList()
        assertEquals("助手 is the agent", emptyList<String>(), assistant)
    }

    @Test
    fun `a refusal that persists names the seven-day expiry and the switch that stops it`() {
        val text = context.getString(issueText(SetupIssue.UNAUTHORIZED_PERSISTENT))
        assertTrue(text, "7 days" in text && "Disable adb authorization timeout" in text)
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun `in Chinese a refusal that persists names the seven-day expiry and the switch that stops it`() {
        val text = context.getString(issueText(SetupIssue.UNAUTHORIZED_PERSISTENT))
        assertTrue(text, "7 天" in text && "停用 adb 授权超时" in text)
    }

    @Test
    fun `the banner names the step`() {
        val step = context.getString(stepTitle(SetupStep.PAIRING))
        assertEquals("Phone setup is not finished: Pairing", context.getString(R.string.setup_banner, step))
    }
}
