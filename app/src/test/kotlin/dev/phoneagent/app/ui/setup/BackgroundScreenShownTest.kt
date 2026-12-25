package dev.phoneagent.app.ui.setup

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.setup.SET_UP
import dev.phoneagent.app.setup.STEPS
import dev.phoneagent.app.setup.SetupState
import dev.phoneagent.app.setup.SetupStep
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** What the setup page says of a phone whose background screen cannot be used, or not yet. */
@RunWith(AndroidJUnit4::class)
class BackgroundScreenShownTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val card = SetupTags.step(SetupStep.BACKGROUND_SCREEN)

    private fun show(reason: SurfaceUnavailableReason) {
        val facts = SET_UP.copy(capability = SurfaceCapability.Unavailable(reason, DETAIL))
        compose.setContent {
            SetupScreen(SetupState(facts, STEPS.evaluate(facts)), copied = false, onAction = {}, onCopy = {})
        }
    }

    private fun scrollTo(tag: String) {
        compose.onNodeWithTag(SetupTags.LIST).performScrollToNode(hasTestTag(tag))
    }

    private fun assertOnCard(
        @StringRes id: Int,
    ) {
        scrollTo(card)
        compose.onNode(hasText(context.getString(id)) and hasAnyAncestor(hasTestTag(card))).assertExists()
    }

    /** Tasks run on the main screen, and [reason] is why; the check's own words show nowhere. */
    private fun assertMainScreen(
        @StringRes reason: Int,
    ) {
        scrollTo(SetupTags.COPY)
        compose.onNodeWithText(context.getString(R.string.setup_mode_main_screen)).assertExists()
        compose.onNodeWithText(context.getString(reason)).assertExists()
        compose.onNodeWithText(DETAIL, substring = true).assertDoesNotExist()
    }

    @Test
    fun `a phone that did not pass the check says so, and that tasks run on the main screen`() {
        show(SurfaceUnavailableReason.PROBE_FAILED)
        assertOnCard(R.string.setup_issue_background_screen_unavailable)
        assertMainScreen(R.string.main_reason_probe_failed)
    }

    @Test
    fun `a background screen that did not open says so, and that tasks run on the main screen`() {
        show(SurfaceUnavailableReason.CREATE_FAILED)
        assertOnCard(R.string.setup_issue_background_screen_unavailable)
        assertMainScreen(R.string.main_reason_create_failed)
    }

    @Test
    fun `a check that waits for a task says so on the step, and not yet where tasks run`() {
        show(SurfaceUnavailableReason.PRIVILEGE_NOT_READY)
        assertOnCard(R.string.setup_issue_background_screen_in_use)
        scrollTo(SetupTags.COPY)
        compose.onNodeWithText(context.getString(R.string.setup_mode_main_screen)).assertDoesNotExist()
    }
}

private const val DETAIL = "accessibility: no window shows"
