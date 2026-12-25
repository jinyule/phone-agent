package dev.phoneagent.app.release

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.MainActivity
import dev.phoneagent.app.R
import dev.phoneagent.app.ui.settings.OFFERS_PLAN
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Signing in with ChatGPT is offered in debug builds only. */
@RunWith(AndroidJUnit4::class)
class ReleaseOffersNoPlanTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun shown(
        @StringRes id: Int,
    ): Int = compose.onAllNodesWithText(context.getString(id)).fetchSemanticsNodes().size

    @Test
    fun theReleaseSettingsDoNotOfferChatGpt() = assertFalse(OFFERS_PLAN)

    @Test
    fun theReleaseModelPageHasNoChatGptPart() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithText(context.getString(R.string.nav_models)).performClick()
            compose.waitUntil(LOADED_MS) { shown(R.string.form_title) == 1 }
            val parts = listOf(R.string.settings_current, R.string.plan_title, R.string.plan_sign_in)
            assertEquals("the current setup, the plan, its button", listOf(1, 0, 0), parts.map(::shown))
        }
    }

    private companion object {
        const val LOADED_MS = 20_000L
    }
}
