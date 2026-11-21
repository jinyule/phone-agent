package dev.phoneagent.app.ui.setup

import android.content.Context
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.TaskPrefs
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The switch that has tasks run on the main display, in front of the user. */
@RunWith(AndroidJUnit4::class)
class RunInFrontTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Shows the switch and waits until it has read the choice. */
    private fun shown() {
        compose.setContent { RunInFront() }
        compose.waitUntil(WAIT_MS) {
            compose.onAllNodes(hasTestTag(SetupTags.RUN_IN_FRONT) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun theSwitchTakesNoTapUntilItShowsTheChoiceRead() {
        TaskPrefs(context).onMain = true
        val io = StandardTestDispatcher()
        compose.setContent { RunInFront(io) }

        val switch = compose.onNodeWithTag(SetupTags.RUN_IN_FRONT)
        switch.assertIsNotEnabled()
        switch.assertIsOff()
        io.scheduler.advanceUntilIdle()
        compose.waitForIdle()

        switch.assertIsEnabled()
        switch.assertIsOn()
    }

    @Test
    fun itIsOffUntilTheUserTurnsItOnAndThenKeepsTheirChoice() {
        shown()
        val switch = compose.onNodeWithTag(SetupTags.RUN_IN_FRONT)
        switch.assertIsOff()

        switch.performClick()

        switch.assertIsOn()
        assertTrue("saved at once", TaskPrefs(context).onMain)
        compose.onNodeWithText(context.getString(R.string.run_in_front)).assertExists()
        compose.onNodeWithText(context.getString(R.string.run_in_front_hint)).assertExists()
    }

    @Test
    fun itShowsTheChoiceSavedAndSavesTheLastTap() {
        TaskPrefs(context).onMain = true
        shown()
        val switch = compose.onNodeWithTag(SetupTags.RUN_IN_FRONT)
        switch.assertIsOn()

        switch.performClick()
        switch.performClick()
        switch.performClick()

        switch.assertIsOff()
        assertFalse("the last tap's", TaskPrefs(context).onMain)
    }

    private companion object {
        const val WAIT_MS = 10_000L
    }
}
