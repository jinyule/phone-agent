package dev.phoneagent.app.ui.setup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.adb.LaunchKind
import dev.phoneagent.app.setup.NO_HELPER
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupIssue
import dev.phoneagent.app.setup.SetupMode
import dev.phoneagent.app.setup.SetupStep
import dev.phoneagent.app.setup.StepStatus
import dev.phoneagent.app.setup.actions
import dev.phoneagent.app.setup.report
import dev.phoneagent.app.setup.step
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

    /**
     * The helper step after each launch kind, and before the first launch after a refusal: only a
     * step the app is at may say it is retrying; one the user must act on names the button.
     */
    private fun assertOnlyWorkingSaysRetrying(
        retrying: String,
        button: (String) -> String,
    ) {
        val views =
            LaunchKind.entries.map { NO_HELPER.copy(launch = report(it)).step(SetupStep.HELPER) } +
                NO_HELPER.copy(refusals = 1).step(SetupStep.HELPER)
        val retry = button(context.getString(actionText(SetupAction.RETRY_LAUNCH)))
        val wrong =
            views.mapNotNull { view ->
                val issue = view.issue ?: return@mapNotNull null
                val text = context.getString(issueText(issue))
                when {
                    view.status == StepStatus.WORKING && retrying !in text -> "$issue working: $text"
                    view.status != StepStatus.WORKING && retrying in text -> "$issue ${view.status}: $text"
                    issue == SetupIssue.UNAUTHORIZED_RETRY && retry !in text -> "$issue no button: $text"
                    else -> null
                }
            }
        assertEquals(emptyList<String>(), wrong)
        assertTrue(views.any { it.status == StepStatus.WORKING && it.issue != null })
    }

    @Test
    fun `only a helper step the app is at says it is retrying, a refusal asks for Retry`() {
        assertOnlyWorkingSaysRetrying("Retrying") { "Tap $it" }
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun `in Chinese only a helper step the app is at says it is retrying, a refusal asks for Retry`() {
        assertOnlyWorkingSaysRetrying("正在重试") { "请点“$it”" }
    }

    /** Each card that offers to pair again says to, in the button's words (design §8.1, §8.2). */
    private fun assertPairAgainIsSaid() {
        val words = context.getString(actionText(SetupAction.RE_PAIR)).lowercase()
        val offered = SetupIssue.entries.filter { SetupAction.RE_PAIR in actions(it) }
        val unsaid = offered.filterNot { words in context.getString(issueText(it)).lowercase() }
        assertEquals(emptyList<SetupIssue>(), unsaid)
        assertTrue(offered.isNotEmpty())
    }

    @Test
    fun `a card that offers to pair again says to`() {
        assertPairAgainIsSaid()
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun `in Chinese a card that offers to pair again says to`() {
        assertPairAgainIsSaid()
    }

    /** Each issue's text in [named] holds its label, as AOSP labels the setting: users look for these words. */
    private fun assertNamed(vararg named: Pair<SetupIssue, String>) {
        val missing = named.filterNot { (issue, label) -> label in context.getString(issueText(issue)) }
        assertEquals(emptyList<Pair<SetupIssue, String>>(), missing)
    }

    @Test
    fun `the settings named are spelled as AOSP labels them`() {
        assertNamed(
            SetupIssue.DEVELOPER_OPTIONS_OFF to "Build number",
            SetupIssue.DEVELOPER_OPTIONS_UNREADABLE to "Build number",
            SetupIssue.WIRELESS_DEBUGGING_OFF to "Always allow on this network",
            SetupIssue.UNAUTHORIZED_PERSISTENT to "Disable adb authorization timeout",
        )
        assertEquals(emptyList<String>(), texts().filterValues { "authoris" in it }.keys.toList())
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun `in Chinese the settings named are spelled as AOSP labels them`() {
        val buildNumber = "“版本号”（有的手机叫“软件版本号”）"
        assertNamed(
            SetupIssue.DEVELOPER_OPTIONS_OFF to buildNumber,
            SetupIssue.DEVELOPER_OPTIONS_UNREADABLE to buildNumber,
            SetupIssue.WIRELESS_DEBUGGING_OFF to "“始终允许通过此网络进行调试”",
            SetupIssue.UNAUTHORIZED_PERSISTENT to "“停用 adb 授权超时功能”",
        )
        // The dialog that asks to turn them on names it the same way.
        val dialog = context.getString(R.string.setup_developer_options_first_text)
        assertTrue(dialog, buildNumber in dialog)
    }

    @Test
    fun `the unreadable developer options card follows the dialog wording`() {
        val dialog = context.getString(R.string.setup_developer_options_unknown_text)
        val card = context.getString(issueText(SetupIssue.DEVELOPER_OPTIONS_UNREADABLE))
        assertEquals(dialog.removeSuffix("continue.") + "go on to the next step.", card)
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun `in Chinese the unreadable developer options card follows the dialog wording`() {
        val dialog = context.getString(R.string.setup_developer_options_unknown_text)
        val card = context.getString(issueText(SetupIssue.DEVELOPER_OPTIONS_UNREADABLE))
        assertEquals(dialog.removeSuffix("点“继续”。") + "继续下一步。", card)
    }

    @Test
    fun `the banner names the step`() {
        val step = context.getString(stepTitle(SetupStep.PAIRING))
        assertEquals("Phone setup is not finished: Pairing", context.getString(R.string.setup_banner, step))
    }
}
