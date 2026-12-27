package dev.phoneagent.app.ui.settings

import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.credential.KeystoreCipher
import dev.phoneagent.app.model.credential.SoftwareSlot
import dev.phoneagent.app.model.credential.credentialsDir
import dev.phoneagent.app.model.credential.storedKeysIn
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.setup.SaveFailure
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.app.model.setup.passingAnthropicChecks
import dev.phoneagent.core.model.Credential
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.util.ReflectionHelpers
import java.io.File

/**
 * On API 30, with the Keystore key that sealed the saved API keys gone for good and the keys still
 * stored: the way out a user takes on the settings screen, from the failed save to a saved key.
 *
 * The screen runs in the default SDK's sandbox, which the other screen tests share, with
 * `Build.VERSION.SDK_INT` saying 30 for the Keystore key's checks: a sandbox of its own for API 30,
 * with the screen loaded into it, would hold that much more of the test JVM's heap.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class ClearKeysPathTest {
    @get:Rule
    val temp = TemporaryFolder()

    @get:Rule
    val compose = createComposeRule()

    private val files by lazy { temp.newFolder("files") }
    private val noBackup by lazy { temp.newFolder("no_backup") }
    private val keyDir get() = credentialsDir(noBackup)
    private val settingsFile get() = File(files, ModelSettingsFile.NAME)
    private val slot = SoftwareSlot()
    private val services by lazy {
        ModelServices(
            files,
            noBackup,
            KeystoreCipher(KeystoreCipher.ALIAS, slot) { storedKeysIn(keyDir) },
            passingAnthropicChecks(),
            io = UnconfinedTestDispatcher(),
        )
    }
    private val saved = SettingsFixtures.anthropic()
    private val sdk = Build.VERSION.SDK_INT

    @Before
    fun onApi30() {
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", Build.VERSION_CODES.R)
    }

    @After
    fun restoreApi() {
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
    }

    /** The settings screen on a view model of [services], with the settings and their key saved. */
    private fun screen(): ModelSettingsViewModel {
        ModelSettingsFile(settingsFile).save(saved)
        services.credentials.put(SettingsFixtures.CLAUDE_REF, OLD_KEY)
        runBlocking { services.reload() }
        val model = ModelSettingsViewModel(services)
        compose.setContent {
            MaterialTheme {
                val settings by model.settings.collectAsState()
                val form by model.form.collectAsState()
                val run by model.run.collectAsState()
                ModelSettingsScreen(settings, form, run, model)
            }
        }
        compose.waitForIdle()
        return model
    }

    private fun click(text: String) {
        compose.onNodeWithText(text).performScrollTo().performClick()
        compose.waitForIdle()
    }

    /** Clicks [node] in the confirmation, a dialog of its own, which does not scroll. */
    private fun clickInDialog(node: SemanticsNodeInteraction) {
        node.performClick()
        compose.waitForIdle()
    }

    private fun count(text: String): Int = compose.onAllNodesWithText(text).fetchSemanticsNodes().size

    private fun keyFiles(): List<String> =
        keyDir
            .listFiles()
            .orEmpty()
            .map { it.name }
            .sorted()

    @Test
    fun aKeyEnteredAgainIsSavedOnceTheSavedKeysAreClearedFromTheScreen() {
        val model = screen()
        slot.delete()
        val oldFiles = keyFiles()
        val seen = mutableMapOf<String, Any?>()

        compose.onNodeWithTag(SettingsTags.KEY).performScrollTo().performTextReplacement(NEW_KEY)
        click(text(R.string.form_test_and_save))
        seen["failed save"] = ((model.run.value as? RunState.Done)?.outcome as? SetupOutcome.NotSaved)?.what
        seen["failure shown"] = count(text(R.string.result_not_saved_sealing_key_missing))

        click(text(R.string.settings_clear_keys))
        clickInDialog(compose.onNodeWithText(text(R.string.settings_clear_keys_cancel)))
        seen["cancelled: key files"] = keyFiles() == oldFiles && oldFiles.isNotEmpty()
        seen["cancelled: offer"] = count(text(R.string.settings_clear_keys))

        click(text(R.string.settings_clear_keys))
        clickInDialog(compose.onNodeWithTag(SettingsTags.CLEAR_KEYS_CONFIRM))
        seen["cleared: key files"] = keyFiles()
        seen["cleared: shown"] = count(text(R.string.keys_cleared))
        val provider =
            saved.providers
                .single()
                .profile.displayName
        seen["cleared: key asked for"] = count(text(R.string.settings_key_again, provider))
        seen["cleared: settings"] = (services.state.value as? SettingsState.Ready)?.settings

        click(text(R.string.form_test_and_save))
        val outcome = (model.run.value as? RunState.Done)?.outcome as? SetupOutcome.Saved
        val ref =
            (
                outcome
                    ?.settings
                    ?.providers
                    ?.single()
                    ?.profile
                    ?.credential as? Credential.ApiKey
            )?.secretRef
        seen["saved shown"] = count(text(R.string.result_saved))
        seen["new key"] = ref?.let { services.credentials.status(it) }
        seen["new key value"] =
            ref?.let { runBlocking { services.credentials.secret(Credential.ApiKey(it), rejected = null) }?.value }
        seen["keys made after the key was gone"] = slot.creates - 1

        assertEquals(
            mapOf(
                "failed save" to SaveFailure.SEALING_KEY_MISSING,
                "failure shown" to 1,
                "cancelled: key files" to true,
                "cancelled: offer" to 1,
                "cleared: key files" to emptyList<String>(),
                "cleared: shown" to 1,
                "cleared: key asked for" to 1,
                "cleared: settings" to saved,
                "saved shown" to 1,
                "new key" to CredentialStatus.PRESENT,
                "new key value" to NEW_KEY,
                "keys made after the key was gone" to 1,
            ),
            seen,
        )
    }

    private companion object {
        const val OLD_KEY = "sk-test-not-a-real-key-1"
        const val NEW_KEY = "sk-test-not-a-real-key-2"
    }
}
