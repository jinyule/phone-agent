package dev.phoneagent.app.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.settings.SettingsProblem
import dev.phoneagent.app.model.settings.SettingsProblemKind
import dev.phoneagent.app.model.setup.FormPreset
import dev.phoneagent.app.model.setup.ProviderForm
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Debug builds offer signing in with ChatGPT; where it is not offered, the model settings are as they were. */
@RunWith(AndroidJUnit4::class)
class PlanOfferTest {
    @get:Rule
    val compose = createComposeRule()

    private object Nothing : SettingsActions {
        override fun edit(form: ProviderForm) = Unit

        override fun choosePreset(preset: FormPreset?) = Unit

        override fun testAndSave() = Unit

        override fun reset() = Unit

        override fun clearKeys() = Unit
    }

    @Test
    fun thePageShowsItWhereItIsOffered() {
        assertTrue(OFFERS_PLAN)
        val part: @Composable () -> Unit = { Text(PART) }
        var plan by mutableStateOf<(@Composable () -> Unit)?>(part)
        val ready = SettingsState.Ready(null, emptyMap())
        var settings by mutableStateOf<SettingsState>(ready)
        compose.setContent {
            MaterialTheme {
                ModelSettingsScreen(settings, ProviderForm.start(null), RunState.Idle, Nothing, plan = plan)
            }
        }
        compose.onNodeWithText(PART).assertExists()
        settings = SettingsState.Broken(SettingsProblem(SettingsProblemKind.MALFORMED, null))
        compose.onNodeWithText(text(R.string.settings_broken_title)).assertExists()
        compose.onNodeWithText(PART).assertExists()
        plan = null
        compose.onNodeWithText(PART).assertDoesNotExist()
        settings = ready
        compose.onNodeWithText(PART).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.form_title)).assertExists()
    }

    private companion object {
        const val PART = "the ChatGPT part"
    }
}
