package dev.phoneagent.app.ui.settings

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.model.ResetLeftover
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.settings.SettingsProblem
import dev.phoneagent.app.model.settings.SettingsProblemKind
import dev.phoneagent.app.model.setup.CheckReport
import dev.phoneagent.app.model.setup.CheckStep
import dev.phoneagent.app.model.setup.KeyFailure
import dev.phoneagent.app.model.setup.ModelCheck
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.app.model.setup.TrialProblem
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.StopReason
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * What the settings screen says besides each model's steps: kept keys, key reasons, wrong trial
 * replies, what a reset left.
 */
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

    @Test
    @Config(qualifiers = "zh-rCN")
    fun aKeyReasonIsShownInTheScreensLanguageWithoutCoresEnglishText() {
        val fixed =
            mapOf(
                KeyFailure.CREDENTIAL_ECHOED to
                    "bad response: the reply contained a credential this request sent and was discarded",
                KeyFailure.CREDENTIAL_IN_TRIAL to "the API key is part of the trial request's own text",
            )
        val screen = FakeSettingsScreen(compose, ProviderForm.start(null))
        val shown =
            fixed.mapValues { (reason, message) ->
                val kind = ModelErrorKind.BAD_RESPONSE.takeIf { reason == KeyFailure.CREDENTIAL_ECHOED }
                val failed = CheckReport.Failed(CheckStep.TOOL_CALL, kind, message, reason)
                screen.run =
                    RunState.Done(
                        SetupOutcome.Failed(listOf(ModelCheck(ModelId("m"), setOf(ModelRole.MAIN), failed, null))),
                    )
                compose.waitForIdle()
                listOf(
                    compose.onAllNodesWithText(text(reasonText(reason))).fetchSemanticsNodes().size,
                    compose.onAllNodesWithText(message, substring = true).fetchSemanticsNodes().size,
                )
            }
        assertEquals(fixed.mapValues { listOf(1, 0) }, shown)
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun eachKindOfWrongTrialReplyIsShownInTheScreensLanguageWithItsNumbersAndWithoutCoresEnglishText() {
        val cells =
            listOf(
                Triple(
                    TrialProblem.NotFinished(StopReason.MAX_TOKENS),
                    "the reply did not finish normally (stop reason MAX_TOKENS), so the trial call is not verified",
                    text(R.string.trial_not_finished, "MAX_TOKENS"),
                ),
                Triple(
                    TrialProblem.NoToolCall(18),
                    "the model answered without calling the trial tool, with 18 characters of text",
                    text(R.string.trial_no_tool_call, 18),
                ),
                Triple(
                    TrialProblem.WrittenAsText,
                    "the model wrote the trial call into its answer text instead of calling the tool",
                    text(R.string.trial_written_as_text),
                ),
                Triple(
                    TrialProblem.WrongArguments,
                    "the trial tool got arguments that are an array, not the token it was asked for",
                    text(R.string.trial_wrong_arguments),
                ),
            )
        val screen = FakeSettingsScreen(compose, ProviderForm.start(null))
        val shown =
            cells.map { (trial, english, own) ->
                val failed = CheckReport.Failed(CheckStep.TOOL_CALL, null, english, trial = trial)
                screen.run =
                    RunState.Done(
                        SetupOutcome.Failed(listOf(ModelCheck(ModelId("m"), setOf(ModelRole.MAIN), failed, null))),
                    )
                compose.waitForIdle()
                listOf(
                    compose.onAllNodesWithText(own).fetchSemanticsNodes().size,
                    compose.onAllNodesWithText(english, substring = true).fetchSemanticsNodes().size,
                )
            }
        assertEquals(List(cells.size) { listOf(1, 0) }, shown)
    }

    @Test
    fun aResetThatLeftTheSettingsFileSaysSoOnTheBrokenPage() {
        FakeSettingsScreen(
            compose,
            ProviderForm.start(null),
            settings = SettingsState.Broken(SettingsProblem(SettingsProblemKind.MALFORMED, null)),
            run = RunState.ResetLeft(setOf(ResetLeftover.SETTINGS)),
        )
        compose.onNodeWithText(text(R.string.settings_broken_title)).assertExists()
        compose.onNodeWithText(text(R.string.reset_left_settings)).assertExists()
        compose.onNodeWithText(text(R.string.reset_left_keys)).assertDoesNotExist()
    }

    @Test
    fun aResetThatLeftKeysSaysSoWithTheEmptyForm() {
        FakeSettingsScreen(compose, ProviderForm.start(null), run = RunState.ResetLeft(setOf(ResetLeftover.KEYS)))
        compose.onNodeWithTag(SettingsTags.MAIN_MODEL).assertExists()
        compose.onNodeWithText(text(R.string.reset_left_keys)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.reset_left_settings)).assertDoesNotExist()
    }
}
