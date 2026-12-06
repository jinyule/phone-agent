package dev.phoneagent.app.ui.settings

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.settings.SettingsProblemKind
import dev.phoneagent.app.model.settings.StoredModel
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.SecretRef
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/**
 * Saved settings whose provider is named with its own key, and whose main model's name holds it
 * too: the page they load into says why they are broken without repeating the key anywhere, in
 * either language.
 */
@RunWith(AndroidJUnit4::class)
class KeyInSettingsPageTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val temp = TemporaryFolder()

    /** The settings as the services load them from disk. */
    private fun loaded(): SettingsState {
        val files = temp.newFolder("files")
        val services = ModelServices(files, temp.newFolder("no_backup"), SoftwareCipher())
        val ref = SecretRef("api-key/custom/saved")
        val profile = SettingsFixtures.gateway.copy(id = ProviderId(KEY), credential = Credential.ApiKey(ref))
        val main = ModelId("model-$KEY")
        ModelSettingsFile(File(files, ModelSettingsFile.NAME)).save(
            SettingsFixtures.anthropic(
                profile = profile,
                models = listOf(StoredModel(main, SettingsFixtures.verified.copy(contextTokens = 200_000))),
                roles = mapOf(ModelRole.MAIN to RoleBinding(profile.id, main)),
            ),
        )
        services.credentials.put(ref, KEY)
        return runBlocking { services.reload() }
    }

    /** The page shows the reason, and the key nowhere. */
    private fun showsTheReasonWithoutTheKey() {
        val state = loaded()
        assertEquals(SettingsProblemKind.KEY_IN_SETTINGS, (state as? SettingsState.Broken)?.problem?.kind)
        FakeSettingsScreen(compose, ProviderForm.start(null), settings = state)
        compose.onNodeWithText(text(R.string.settings_problem_key_in_settings)).assertExists()
        compose.onAllNodesWithText(text(R.string.settings_broken_title)).assertCountEquals(1)
        compose.onAllNodes(hasText(KEY, substring = true)).assertCountEquals(0)
    }

    @Test
    fun thePageSaysWhyInEnglishWithoutTheKey() {
        showsTheReasonWithoutTheKey()
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun thePageSaysWhyInChineseWithoutTheKey() {
        showsTheReasonWithoutTheKey()
    }
}

private const val KEY = "pa-test-not-real"
