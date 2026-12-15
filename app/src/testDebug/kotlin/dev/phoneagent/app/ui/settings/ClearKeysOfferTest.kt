package dev.phoneagent.app.ui.settings

import androidx.activity.ComponentDialog
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.model.ResetLeftover
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SaveFailure
import dev.phoneagent.app.model.setup.SetupOutcome
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * Clearing the saved API keys from the settings screen: offered after a key failed to be stored
 * because the Keystore key that sealed the saved ones reads as missing, and only then; it asks
 * first, and says what it did.
 */
@RunWith(AndroidJUnit4::class)
class ClearKeysOfferTest {
    @get:Rule
    val compose = createComposeRule()

    private fun notSaved(what: SaveFailure): RunState = RunState.Done(SetupOutcome.NotSaved(emptyList(), what))

    private fun count(text: String): Int = compose.onAllNodesWithText(text).fetchSemanticsNodes().size

    private fun click(text: String) {
        compose.onNodeWithText(text).performScrollTo().performClick()
        compose.waitForIdle()
    }

    /** Clicks [node] in the confirmation, a dialog of its own, which does not scroll. */
    private fun clickInDialog(node: SemanticsNodeInteraction) {
        node.performClick()
        compose.waitForIdle()
    }

    @Test
    fun onlyAKeyWhoseKeystoreKeyReadsAsMissingOffersToClearTheSavedKeys() {
        val runs =
            SaveFailure.entries.associate { it.name to notSaved(it) } +
                mapOf(
                    "nothing run" to RunState.Idle,
                    "nothing saved" to RunState.Done(SetupOutcome.Failed(emptyList())),
                    "keys cleared" to RunState.KeysCleared(emptySet()),
                    "keys left" to RunState.KeysCleared(setOf(ResetLeftover.KEYS)),
                )
        val screen = FakeSettingsScreen(compose, ProviderForm.start(null))
        val shown =
            runs.mapValues { (_, run) ->
                screen.run = run
                compose.waitForIdle()
                listOf(count(text(R.string.settings_clear_keys)), count(text(R.string.settings_clear_keys_explain)))
            }
        // After a clear that left keys, the button without the explanation: the result says what is left.
        assertEquals(
            runs.mapValues { (name, _) ->
                when (name) {
                    SaveFailure.SEALING_KEY_MISSING.name -> listOf(1, 1)
                    "keys left" -> listOf(1, 0)
                    else -> listOf(0, 0)
                }
            },
            shown,
        )
        assertEquals(0, screen.clears)
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun theKeyFailureKeepsItsTextAndTheMissingKeystoreKeyHasItsOwn() {
        val screen = FakeSettingsScreen(compose, ProviderForm.start(null))
        val texts = listOf(R.string.result_not_saved_key, R.string.result_not_saved_sealing_key_missing)
        val shown =
            listOf(SaveFailure.KEY, SaveFailure.SEALING_KEY_MISSING).map { failure ->
                screen.run = notSaved(failure)
                compose.waitForIdle()
                texts.map { count(text(it)) }
            }
        assertEquals(listOf(listOf(1, 0), listOf(0, 1)), shown)
    }

    @Test
    fun theClearAsksFirstAndCancellingClearsNothing() {
        val screen =
            FakeSettingsScreen(compose, ProviderForm.start(null), run = notSaved(SaveFailure.SEALING_KEY_MISSING))
        val asked = mutableListOf<Int>()

        click(text(R.string.settings_clear_keys))
        asked += listOf(count(text(R.string.settings_clear_keys_confirm)), screen.clears)
        clickInDialog(compose.onNodeWithText(text(R.string.settings_clear_keys_cancel)))
        asked += listOf(count(text(R.string.settings_clear_keys_confirm)), screen.clears)
        click(text(R.string.settings_clear_keys))
        clickInDialog(compose.onNodeWithTag(SettingsTags.CLEAR_KEYS_CONFIRM))
        asked += listOf(count(text(R.string.settings_clear_keys_confirm)), screen.clears)

        assertEquals(listOf(1, 0, 0, 0, 0, 1), asked)
    }

    @Test
    fun backingOutOfTheConfirmationClearsNothing() {
        val screen =
            FakeSettingsScreen(compose, ProviderForm.start(null), run = notSaved(SaveFailure.SEALING_KEY_MISSING))

        click(text(R.string.settings_clear_keys))
        val asked = count(text(R.string.settings_clear_keys_confirm))
        val dialog = requireNotNull(ShadowDialog.getLatestDialog() as? ComponentDialog) { "the confirmation" }
        compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()

        assertEquals(listOf(1, 0, 0), listOf(asked, count(text(R.string.settings_clear_keys_confirm)), screen.clears))
    }

    @Test
    fun aClearThatLeftKeysCanBeRunAgainAndOneThatLeftNoneIsNotOfferedAgain() {
        val screen =
            FakeSettingsScreen(compose, ProviderForm.start(null), run = notSaved(SaveFailure.SEALING_KEY_MISSING))
        val clears = mutableListOf<Int>()

        for (run in listOf(RunState.KeysCleared(setOf(ResetLeftover.KEYS)), RunState.KeysCleared(emptySet()))) {
            click(text(R.string.settings_clear_keys))
            clickInDialog(compose.onNodeWithTag(SettingsTags.CLEAR_KEYS_CONFIRM))
            clears += screen.clears
            screen.run = run
            compose.waitForIdle()
        }
        clears += count(text(R.string.settings_clear_keys))

        assertEquals(listOf(1, 2, 0), clears)
    }

    @Test
    fun aClearSaysWhetherEveryKeyWent() {
        val screen =
            FakeSettingsScreen(
                compose,
                ProviderForm.start(null),
                settings = SettingsState.Ready(null, emptyMap()),
                run = RunState.KeysCleared(emptySet()),
            )
        val texts = listOf(R.string.keys_cleared, R.string.keys_cleared_left)
        compose.waitForIdle()
        val all = texts.map { count(text(it)) }
        screen.run = RunState.KeysCleared(setOf(ResetLeftover.KEYS))
        compose.waitForIdle()
        val left = texts.map { count(text(it)) }

        assertEquals(listOf(listOf(1, 0), listOf(0, 1)), listOf(all, left))
    }
}
