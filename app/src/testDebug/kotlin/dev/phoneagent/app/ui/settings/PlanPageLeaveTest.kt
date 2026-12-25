package dev.phoneagent.app.ui.settings

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.MainActivity
import dev.phoneagent.app.R
import dev.phoneagent.app.model.chatgpt.SignInEnd
import dev.phoneagent.app.model.chatgpt.SignInRun
import dev.phoneagent.app.server.awaitUntil
import dev.phoneagent.app.signin.AppSignIns
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The sign-in belongs to the model page: another activity on that page keeps it, another page does not. */
@RunWith(AndroidJUnit4::class)
class PlanPageLeaveTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun open(page: Int) {
        compose.onNodeWithText(context.getString(page)).performClick()
        compose.waitForIdle()
    }

    @Test
    fun onlyGoingToAnotherPageEndsWhatTheAttemptTold() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            open(R.string.nav_models)
            scenario.onActivity { AppSignIns.of(it).start() }
            val runs = AppSignIns.of(context)
            awaitUntil("the attempt over") { runs.state.value is SignInRun.Ended }

            scenario.recreate()
            compose.waitForIdle()
            assertEquals("there is no browser", SignInEnd.NO_BROWSER, (runs.state.value as? SignInRun.Ended)?.end)
            compose.onNodeWithText(context.getString(R.string.plan_no_browser)).assertExists()

            open(R.string.nav_chat)
            assertEquals(SignInRun.None, runs.state.value)
        }
    }
}
