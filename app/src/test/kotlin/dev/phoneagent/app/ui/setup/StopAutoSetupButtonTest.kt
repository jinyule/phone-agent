package dev.phoneagent.app.ui.setup

import android.content.Context
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.setup.SET_UP
import dev.phoneagent.app.setup.STEPS
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** "Stop automatic setup" at the page's foot: it asks first, and says what goes on running. */
@RunWith(AndroidJUnit4::class)
class StopAutoSetupButtonTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = mutableListOf<SetupAction>()

    private fun ask() {
        val stop = SetupTags.page(SetupAction.STOP_AUTO_SETUP)
        val state = SetupState(SET_UP, STEPS.evaluate(SET_UP), false)
        compose.setContent { SetupScreen(state, false, { actions += it }, {}) }
        compose.onNodeWithTag(SetupTags.LIST).performScrollToNode(hasTestTag(stop))
        tap(stop)
    }

    private fun tap(tag: String) {
        compose.onNodeWithTag(tag).performClick()
        compose.waitForIdle()
    }

    @Test
    fun `it asks first, and only the dialog's own button stops them`() {
        ask()
        assertEquals("nothing before the answer", emptyList<SetupAction>(), actions)
        tap(SetupTags.CONFIRM)
        assertEquals(listOf(SetupAction.STOP_AUTO_SETUP), actions)
        compose.onNodeWithTag(SetupTags.CONFIRM).assertDoesNotExist()
    }

    @Test
    fun `cancelled it stops nothing`() {
        ask()
        tap(SetupTags.CONFIRM_CANCEL)
        compose.onNodeWithTag(SetupTags.CONFIRM).assertDoesNotExist()
        assertEquals(emptyList<SetupAction>(), actions)
    }

    /** The dialog holds each of [words], and the name of what stops the running helper at once. */
    private fun assertSays(vararg words: String) {
        ask()
        val text = context.getString(R.string.setup_stop_auto_setup_text)
        compose.onNodeWithText(text).assertExists()
        val said = words.toList() + context.getString(R.string.setup_action_unpair)
        assertEquals(emptyList<String>(), said.filterNot { it in text })
    }

    @Test
    fun `it says that the running service goes on, and what stops it at once`() {
        assertSays("starts no enhanced service by itself", "running now keeps running", "to stop it at once, use")
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun `in Chinese it says that the running service goes on, and what stops it at once`() {
        assertSays("不再自动启动增强服务", "正在运行的增强服务会继续运行", "要马上停掉，请用")
    }
}
