package dev.phoneagent.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.model.SignInEnded
import dev.phoneagent.app.model.chatgpt.KeptSignIn
import dev.phoneagent.app.model.chatgpt.PLAN_REF
import dev.phoneagent.app.model.chatgpt.PlanAccess
import dev.phoneagent.app.model.chatgpt.SignInEnd
import dev.phoneagent.app.model.chatgpt.SignInRemoved
import dev.phoneagent.app.model.chatgpt.SignOutEnd
import dev.phoneagent.app.model.setup.CheckReport
import dev.phoneagent.app.model.setup.CheckStep
import dev.phoneagent.app.model.setup.PlanModel
import dev.phoneagent.app.model.setup.PlanOutcome
import dev.phoneagent.core.model.SecretRef
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The ChatGPT part of the model settings: what reads as done, and what it leads to. */
@RunWith(AndroidJUnit4::class)
class PlanSectionEndsTest {
    @get:Rule
    val compose = createComposeRule()

    private var page by mutableStateOf(PlanPage())

    private fun show(start: PlanPage) {
        page = start
        compose.setContent {
            MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { PlanSection(page, Nobody) } }
        }
    }

    private fun count(id: Int): Int = compose.onAllNodesWithText(text(id)).fetchSemanticsNodes().size

    /** What each state of a sign-in reads as, and which ends leave the user nothing to do. */
    @Test
    fun onlyWhatWentWellReadsSo() {
        assertEquals(
            mapOf(
                PlanAccess.READY to R.string.plan_access_ready,
                PlanAccess.PLAN_OFF to R.string.plan_access_off,
                PlanAccess.SIGN_IN_NEEDED to R.string.plan_access_sign_in_needed,
                PlanAccess.UNREADABLE to R.string.plan_access_unreadable,
            ),
            PlanAccess.entries.associateWith(::accessText),
        )
        assertEquals(listOf(SignInEnd.SIGNED_IN), SignInEnd.entries.filter { it.isGood })
        val signedOut = SignOutEnd.entries.map { SignInEnded.SignedOut(it) }
        val deleted =
            SignOutEnd.entries.flatMap { end ->
                listOf(true, false).map { SignInEnded.Deleted(SignInRemoved(end, deleted = it)) }
            }
        assertEquals(
            listOf(
                SignInEnded.SignedOut(SignOutEnd.CONFIRMED),
                SignInEnded.Deleted(SignInRemoved(SignOutEnd.CONFIRMED, deleted = true)),
            ),
            (signedOut + deleted + SignInEnded.SettingsKept).filter { it.isGood },
        )
    }

    @Test
    fun aTestThatSavedNothingSaysSo() {
        val failed = CheckReport.Failed(CheckStep.TOOL_CALL, null, "no tool call")
        show(PlanPage())
        val saysSo =
            listOf(PlanOutcome.Failed(failed), PlanOutcome.NotSignedIn(PlanAccess.SIGN_IN_NEEDED)).map {
                page = PlanPage(work = PlanWork.Tested(it))
                compose.waitForIdle()
                count(R.string.result_nothing_saved)
            }
        assertEquals(listOf(1, 1), saysSo)
    }

    @Test
    fun theUsagePageIsOfferedOnceThereIsASignIn() {
        show(PlanPage(signIns = emptyList()))
        assertEquals(0, count(R.string.plan_usage))
        page = PlanPage(signIns = listOf(KeptSignIn(PLAN_REF, email = null, PlanAccess.READY, sinceMs = null)))
        compose.waitForIdle()
        assertEquals(1, count(R.string.plan_usage))
    }
}

/** Nobody taps anything. */
private object Nobody : PlanActions {
    override fun signIn(again: KeptSignIn?) = Unit

    override fun cancelSignIn() = Unit

    override fun end(
        signIn: KeptSignIn,
        delete: Boolean,
    ) = Unit

    override fun listModels(ref: SecretRef) = Unit

    override fun choose(model: PlanModel) = Unit

    override fun readImages(on: Boolean) = Unit

    override fun testAndSave() = Unit

    override fun openUsage() = Unit
}
