package dev.phoneagent.app.ui.setup

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.adb.LaunchKind
import dev.phoneagent.app.setup.NO_HELPER
import dev.phoneagent.app.setup.SET_UP
import dev.phoneagent.app.setup.STEPS
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupFacts
import dev.phoneagent.app.setup.SetupState
import dev.phoneagent.app.setup.SetupStep
import dev.phoneagent.app.setup.report
import dev.phoneagent.core.ports.SurfaceCapability
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The setup page and the chat's banner, for each kind of state. */
@RunWith(AndroidJUnit4::class)
class SetupScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val actions = mutableListOf<SetupAction>()
    private var copies = 0
    private val state = mutableStateOf<SetupState?>(null)
    private val copied = mutableStateOf(false)
    private var showing = false

    private fun stateOf(
        facts: SetupFacts,
        retrying: Boolean = false,
    ) = SetupState(facts, STEPS.evaluate(facts), retrying)

    /** Shows the page for [shown]; a test sets the content once, later calls change what it shows. */
    private fun show(
        shown: SetupState?,
        done: Boolean = false,
    ) {
        state.value = shown
        copied.value = done
        if (!showing) compose.setContent { SetupScreen(state.value, copied.value, { actions += it }, { copies++ }) }
        showing = true
        compose.waitForIdle()
    }

    private var opened = 0

    private fun showBanner(shown: SetupState?) {
        state.value = shown
        compose.setContent { SetupBanner(state.value) { opened++ } }
    }

    private fun text(id: Int) = compose.onNodeWithText(context.getString(id))

    /** Scrolls the page to [tag], which the lazy list may not have composed yet. */
    private fun scrollTo(tag: String) {
        compose.onNodeWithTag(SetupTags.LIST).performScrollToNode(hasTestTag(tag))
    }

    @Test
    fun `before the first read it says it is reading`() {
        show(null)
        text(R.string.setup_loading).assertExists()
        text(R.string.setup_intro).assertDoesNotExist()
    }

    @Test
    fun `each step this phone needs has its card with its status, and the others none`() {
        show(stateOf(NO_HELPER.copy(developerOptions = false, accessibilityListed = false)))
        val card = hasAnyAncestor(hasTestTag(SetupTags.step(SetupStep.DEVELOPER_OPTIONS)))
        compose.onNode(hasText(context.getString(R.string.setup_status_todo)) and card).assertExists()
        compose.onNode(hasText(context.getString(R.string.setup_issue_developer_options_off)) and card).assertExists()
        for (step in SetupStep.entries - SetupStep.BACKGROUND_SCREEN) {
            scrollTo(SetupTags.step(step))
            compose.onNodeWithTag(SetupTags.step(step)).assertExists()
        }
        scrollTo(SetupTags.COPY)
        compose.onNodeWithTag(SetupTags.step(SetupStep.BACKGROUND_SCREEN)).assertDoesNotExist()
    }

    @Test
    fun `below Android 14 only accessibility shows, and the page says why tasks run on the main screen`() {
        show(stateOf(SET_UP.copy(sdk = 30, accessibilityListed = false)))
        compose.onNodeWithTag(SetupTags.step(SetupStep.ACCESSIBILITY)).assertExists()
        compose.onNodeWithTag(SetupTags.step(SetupStep.HELPER)).assertDoesNotExist()
        scrollTo(SetupTags.COPY)
        text(R.string.setup_mode_main_screen).assertExists()
        text(R.string.setup_mode_reason_api_too_old).assertExists()
    }

    @Test
    fun `where tasks run shows only once it is settled`() {
        show(stateOf(SET_UP.copy(capability = SurfaceCapability.Available(false))))
        scrollTo(SetupTags.COPY)
        text(R.string.setup_mode_background_screen).assertExists()
        show(stateOf(SET_UP))
        scrollTo(SetupTags.COPY)
        text(R.string.setup_mode_main_screen).assertDoesNotExist()
        text(R.string.setup_mode_background_screen).assertDoesNotExist()
    }

    @Test
    fun `a step's buttons do what they say`() {
        show(stateOf(NO_HELPER.copy(launch = report(LaunchKind.NO_CONNECTION))))
        val helper = SetupStep.HELPER
        scrollTo(SetupTags.action(helper, SetupAction.RETRY_LAUNCH))
        text(R.string.setup_issue_no_connection).assertExists()
        compose.onNodeWithTag(SetupTags.action(helper, SetupAction.OPEN_DEVELOPER_OPTIONS)).performClick()
        compose.onNodeWithTag(SetupTags.action(helper, SetupAction.RETRY_LAUNCH)).performClick()
        assertEquals(listOf(SetupAction.OPEN_DEVELOPER_OPTIONS, SetupAction.RETRY_LAUNCH), actions)
    }

    @Test
    fun `while a retry runs its button waits, and the others still work`() {
        show(stateOf(NO_HELPER.copy(launch = report(LaunchKind.NO_CONNECTION)), retrying = true))
        val helper = SetupStep.HELPER
        scrollTo(SetupTags.action(helper, SetupAction.RETRY_LAUNCH))
        compose.onNodeWithTag(SetupTags.action(helper, SetupAction.RETRY_LAUNCH)).assertIsNotEnabled()
        text(R.string.setup_retrying).assertExists()
        text(R.string.setup_action_retry).assertDoesNotExist()
        compose.onNodeWithTag(SetupTags.action(helper, SetupAction.OPEN_DEVELOPER_OPTIONS)).assertIsEnabled()
    }

    @Test
    fun `copy diagnostics asks for a copy, and says when it is done`() {
        show(stateOf(SET_UP))
        scrollTo(SetupTags.COPY)
        compose.onNodeWithTag(SetupTags.COPY).performClick()
        assertEquals(1, copies)
        text(R.string.setup_diagnostics_copied).assertDoesNotExist()
        show(stateOf(SET_UP), done = true)
        scrollTo(SetupTags.COPY)
        text(R.string.setup_diagnostics_copied).assertExists()
    }

    @Test
    fun `the banner names the step that holds the setup up and opens the setup`() {
        showBanner(stateOf(NO_HELPER.copy(wifi = false)))
        val step = context.getString(R.string.setup_step_wifi)
        compose.onNodeWithText(context.getString(R.string.setup_banner, step)).performClick()
        assertEquals(1, opened)
    }

    @Test
    fun `no banner once the setup is done, or before the first read`() {
        showBanner(stateOf(NO_HELPER))
        compose.onNodeWithTag(SetupTags.BANNER).assertExists()
        state.value = stateOf(SET_UP)
        compose.onNodeWithTag(SetupTags.BANNER).assertDoesNotExist()
        state.value = null
        compose.onNodeWithTag(SetupTags.BANNER).assertDoesNotExist()
    }
}
