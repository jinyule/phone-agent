package dev.phoneagent.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.browser.OpenResult
import dev.phoneagent.app.model.SignInEnded
import dev.phoneagent.app.model.chatgpt.KeptSignIn
import dev.phoneagent.app.model.chatgpt.PLAN_REF
import dev.phoneagent.app.model.chatgpt.PlanAccess
import dev.phoneagent.app.model.chatgpt.SignInEnd
import dev.phoneagent.app.model.chatgpt.SignInRemoved
import dev.phoneagent.app.model.chatgpt.SignInRun
import dev.phoneagent.app.model.chatgpt.SignOutEnd
import dev.phoneagent.app.model.setup.PlanModel
import dev.phoneagent.app.model.setup.PlanOutcome
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.SecretRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The ChatGPT part of the model settings: what each state offers and says. */
@RunWith(AndroidJUnit4::class)
class PlanSectionTest {
    @get:Rule
    val compose = createComposeRule()

    private val actions = Asked()
    private var page by mutableStateOf(PlanPage())

    private class Asked : PlanActions {
        val calls = mutableListOf<String>()

        override fun signIn(again: KeptSignIn?) {
            calls += "sign in ${again?.ref?.value}"
        }

        override fun cancelSignIn() {
            calls += "cancel"
        }

        override fun end(
            signIn: KeptSignIn,
            delete: Boolean,
        ) {
            calls += "end ${signIn.ref.value} $delete"
        }

        override fun listModels(ref: SecretRef) {
            calls += "list ${ref.value}"
        }

        override fun choose(model: PlanModel) {
            calls += "choose ${model.id.value}"
        }

        override fun readImages(on: Boolean) {
            calls += "images $on"
        }

        override fun testAndSave() {
            calls += "save"
        }

        override fun openUsage() {
            calls += "usage"
        }
    }

    private fun show(start: PlanPage) {
        page = start
        compose.setContent {
            MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PlanSection(page, actions) } }
        }
    }

    private fun kept(access: PlanAccess) = KeptSignIn(PLAN_REF, "someone@example.test", access, sinceMs = 1)

    private fun count(id: Int): Int = compose.onAllNodesWithText(text(id)).fetchSemanticsNodes().size

    private fun tap(id: Int) = compose.onNodeWithText(text(id)).performScrollTo().performClick()

    @Test
    fun eachStateOfASignInOffersWhatHelps() {
        val buttons =
            listOf(
                R.string.plan_choose_model,
                R.string.plan_sign_in_again,
                R.string.plan_allow,
                R.string.plan_sign_out,
                R.string.plan_delete,
            )
        show(PlanPage())
        val offered =
            PlanAccess.entries.associateWith { access ->
                page = PlanPage(signIns = listOf(kept(access)))
                compose.waitForIdle()
                assertEquals("$access says so", 1, count(accessText(access)))
                buttons.filter { count(it) == 1 }.map(::text)
            }
        val expected =
            mapOf(
                PlanAccess.READY to listOf(0, 1, 3, 4),
                PlanAccess.PLAN_OFF to listOf(2, 3, 4),
                PlanAccess.SIGN_IN_NEEDED to listOf(1, 4),
                PlanAccess.UNREADABLE to listOf(4),
            ).mapValues { (_, at) -> at.map { text(buttons[it]) } }
        assertEquals(expected, offered)
    }

    @Test
    fun theButtonsAskForWhatTheySay() {
        show(PlanPage(signIns = listOf(kept(PlanAccess.READY))))
        tap(R.string.plan_sign_in)
        tap(R.string.plan_choose_model)
        tap(R.string.plan_sign_in_again)
        tap(R.string.plan_sign_out)
        tap(R.string.plan_usage)
        val ref = PLAN_REF.value
        assertEquals(listOf("sign in null", "list $ref", "sign in $ref", "end $ref false", "usage"), actions.calls)
    }

    @Test
    fun deletingAsksFirst() {
        show(PlanPage(signIns = listOf(kept(PlanAccess.READY))))
        tap(R.string.plan_delete)
        compose.onNodeWithText(text(R.string.plan_delete_confirm, "someone@example.test")).assertExists()
        compose.onNodeWithText(text(R.string.plan_cancel)).performClick()
        compose.onNodeWithText(text(R.string.plan_delete_title)).assertDoesNotExist()
        assertEquals(emptyList<String>(), actions.calls)
        tap(R.string.plan_delete)
        compose.onNodeWithTag(SettingsTags.PLAN_DELETE_CONFIRM).performClick()
        compose.onNodeWithText(text(R.string.plan_delete_title)).assertDoesNotExist()
        assertEquals(listOf("end ${PLAN_REF.value} true"), actions.calls)
    }

    @Test
    fun whileSomethingIsUnderWayOnlyTheSignInCanBeCancelled() {
        val choice = PlanModelChoice(PLAN_REF, listOf(TOLD, UNTOLD), UNTOLD, readsImages = true)
        val start = PlanPage(signIns = PlanAccess.entries.map(::kept), choice = choice)
        show(start)
        val enabled = {
            compose.waitForIdle()
            compose.onAllNodes(hasClickAction().and(isEnabled())).fetchSemanticsNodes().size
        }
        assertTrue("$start", enabled() > start.signIns.orEmpty().size)
        val working =
            mapOf(
                PlanWork.Listing to text(R.string.plan_listing),
                PlanWork.Testing(TOLD) to text(R.string.form_testing, TOLD.name),
                PlanWork.Ending to text(R.string.plan_ending),
                PlanWork.Opening to text(R.string.plan_opening),
            )
        val left =
            working.mapValues { (work, told) ->
                page = start.copy(work = work)
                enabled() to compose.onAllNodesWithText(told).fetchSemanticsNodes().size
            }
        assertEquals("enabled, told", working.mapValues { 0 to 1 }, left)
        page = start.copy(run = SignInRun.Working)
        assertEquals("only cancel", 1, enabled())
        tap(R.string.plan_cancel)
        assertEquals(listOf("cancel"), actions.calls)
    }

    @Test
    fun aModelIsChosenThenTestedAndSaved() {
        val choice = PlanModelChoice(PLAN_REF, listOf(TOLD, UNTOLD))
        show(PlanPage(choice = choice))
        compose.onNodeWithTag(SettingsTags.PLAN_TEST_AND_SAVE).assertDoesNotExist()
        compose.onNodeWithText(TOLD.name).performScrollTo().performClick()
        page = PlanPage(choice = choice.copy(chosen = TOLD, readsImages = true))
        compose.onNodeWithTag(SettingsTags.PLAN_IMAGES).assertIsOn().assertIsNotEnabled()
        page = PlanPage(choice = choice.copy(chosen = UNTOLD, readsImages = true))
        compose
            .onNodeWithTag(SettingsTags.PLAN_IMAGES)
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        assertEquals("what saving replaces", 1, count(R.string.plan_replaces))
        compose.onNodeWithTag(SettingsTags.PLAN_TEST_AND_SAVE).performScrollTo().performClick()
        assertEquals(listOf("choose ${TOLD.id.value}", "images false", "save"), actions.calls)
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun everyEndSaysSomethingOfItsOwn() {
        show(PlanPage())
        val ends =
            SignInEnd.entries.map { PlanPage(run = SignInRun.Ended(it)) to signInEndText(it) } +
                SignOutEnd.entries.map { SignInEnded.SignedOut(it) }.map { done(it) } +
                listOf(
                    true,
                    false,
                ).map { SignInEnded.Deleted(SignInRemoved(SignOutEnd.CONFIRMED, it)) }.map { done(it) } +
                listOf(
                    done(SignInEnded.Deleted(SignInRemoved(SignOutEnd.UNCONFIRMED, true))),
                    done(SignInEnded.SettingsKept),
                    PlanPage(work = PlanWork.NoModels(null)) to R.string.plan_list_empty,
                    PlanPage(work = PlanWork.Tested(PlanOutcome.SignInChanged)) to R.string.plan_sign_in_changed,
                    PlanPage(work = PlanWork.Tested(PlanOutcome.NotSaved)) to R.string.result_not_saved_settings,
                    PlanPage(work = PlanWork.Tested(PlanOutcome.SettingsBroken)) to R.string.result_settings_broken,
                    PlanPage(work = PlanWork.Error) to R.string.result_error,
                    PlanPage(signIns = emptyList(), unlisted = true) to R.string.plan_unlisted,
                )
        val silent =
            ends.filter { (shown, id) ->
                page = shown
                compose.waitForIdle()
                count(id) != 1
            }
        assertEquals(emptyList<Any>(), silent)
        assertEquals("no two ends read the same", ends.size, ends.map { text(it.second) }.toSet().size)
    }

    @Test
    fun whatIsLeftToTheUserIsSaid() {
        show(PlanPage(run = SignInRun.Ended(SignInEnd.TIMED_OUT, PLAN_REF, unfinishedConnection = true)))
        assertEquals(1, count(R.string.plan_unfinished_connection))
        page = PlanPage(signIns = listOf(kept(PlanAccess.READY)), inUse = PLAN_REF)
        compose.waitForIdle()
        assertEquals(1, count(R.string.plan_in_use))
        page = PlanPage(work = PlanWork.NoModels(ModelErrorKind.NETWORK))
        compose.waitForIdle()
        val failed = text(R.string.plan_list_failed, text(R.string.kind_network))
        assertEquals(1, compose.onAllNodesWithText(failed).fetchSemanticsNodes().size)
        page = PlanPage(work = PlanWork.PageNotOpened(OpenResult.NO_DEFAULT_BROWSER))
        compose.waitForIdle()
        assertEquals(1, count(R.string.plan_no_default_browser))
    }

    private companion object {
        val TOLD = PlanModel(ModelId("test-plan-model"), "Test Plan", readsImages = true)
        val UNTOLD = PlanModel(ModelId("test-other-model"), "Other")
    }
}

/** The page once signing out or deleting ended with [result], and what it says. */
private fun done(result: SignInEnded) = PlanPage(work = PlanWork.Ended(result)) to endedText(result)
