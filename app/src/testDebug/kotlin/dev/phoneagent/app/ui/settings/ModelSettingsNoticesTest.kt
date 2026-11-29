package dev.phoneagent.app.ui.settings

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.SecretRef
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** What the settings screen says besides each model's steps: kept keys. */
@RunWith(AndroidJUnit4::class)
class ModelSettingsNoticesTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun switchingTheProtocolOfACustomProviderSaysTheStoredKeyIsKept() {
        val ref = SecretRef("api-key/custom/0a1b2c3d")
        val form =
            ProviderForm.start(null).copy(baseUrl = "https://gateway.example.com/v1", mainModel = "gateway-main")
        val openAi = form.profile(Credential.ApiKey(ref))
        val settings =
            SettingsFixtures.settings(
                providers = listOf(SettingsFixtures.provider(profile = openAi)),
                roles = mapOf(ModelRole.MAIN to RoleBinding(openAi.id, SettingsFixtures.MAIN)),
            )
        val screen =
            FakeSettingsScreen(
                compose,
                ProviderForm.of(settings),
                settings = SettingsState.Ready(settings, mapOf(openAi.id to CredentialStatus.PRESENT)),
            )
        val anthropic = screen.form.copy(protocol = ModelProtocol.ANTHROPIC_MESSAGES)
        val shown =
            mapOf(
                "same protocol" to screen.form,
                "other protocol" to anthropic,
                "other protocol, key typed" to anthropic.copy(apiKey = "sk-test-not-a-real-key"),
                "other protocol and origin" to anthropic.copy(baseUrl = "https://other.example.com/v1"),
            ).mapValues { (_, it) ->
                screen.form = it
                compose.waitForIdle()
                compose.onAllNodesWithText(text(R.string.hint_key_kept_across_protocols)).fetchSemanticsNodes().size
            }
        assertEquals(
            mapOf(
                "same protocol" to 0,
                "other protocol" to 1,
                "other protocol, key typed" to 0,
                "other protocol and origin" to 0,
            ),
            shown,
        )
    }
}
