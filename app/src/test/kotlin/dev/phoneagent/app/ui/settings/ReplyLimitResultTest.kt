package dev.phoneagent.app.ui.settings

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.app.model.setup.ModelCheck
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.openai.PastLimit
import dev.phoneagent.core.model.openai.ProbeResult
import dev.phoneagent.core.model.openai.ProbeStep
import dev.phoneagent.core.model.openai.ReplyLimit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * "Test and save" whose trial reply is longer than the adapters read: the result says which limit
 * it went past and how large that is, in the app's language, next to the provider's fixed text.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class ReplyLimitResultTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val temp = TemporaryFolder()

    private val provider = FakeProvider()

    @After
    fun stop() {
        provider.close()
    }

    /** The end of "test and save" against a trial reply with a line one byte past the default line limit. */
    private fun pastTheLineLimit(): RunState {
        provider.trialBody = "data: " + "x".repeat(DEFAULT_LINE_BYTES - "data: ".length + 1) + "\n\n"
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            val services =
                ModelServices(
                    temp.newFolder("files"),
                    temp.newFolder("no_backup"),
                    SoftwareCipher(),
                    io = UnconfinedTestDispatcher(),
                )
            val model = ModelSettingsViewModel(services)
            val form = ProviderForm.start(null).copy(baseUrl = provider.baseUrl, apiKey = KEY, mainModel = "main-model")
            model.edit(form)
            model.testAndSave()
            return runBlocking { withTimeout(WAIT_MILLIS) { model.run.first { it is RunState.Done } } }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aTrialReplyWithALinePastTheLimitSaysWhichLimitInEnglish() {
        val run = pastTheLineLimit()
        compose.setContent { RunResult(run) }
        val hint = "A line of the reply is longer than the 16 MiB this app reads, so the reply was not used."
        compose.onNodeWithText(hint).assertExists()
        val fixed = "bad response: a line of the reply is longer than $DEFAULT_LINE_BYTES bytes"
        compose.onNodeWithText(fixed).assertExists()
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun aTrialReplyWithALinePastTheLimitSaysWhichLimitInChinese() {
        val run = pastTheLineLimit()
        compose.setContent { RunResult(run) }
        compose.onNodeWithText("回复里有一行超过了本 App 能读的 16 MiB，所以没有采用。").assertExists()
    }

    @Test
    fun aTrialReplyPastTheReplyLimitSaysSo() {
        val failed =
            ProbeResult.Failed(
                ProbeStep.TOOL_CALL,
                ModelErrorKind.BAD_RESPONSE,
                "bad response: the reply is longer than $DEFAULT_REPLY_BYTES bytes",
                pastLimit = PastLimit(ReplyLimit.REPLY, DEFAULT_REPLY_BYTES.toLong()),
            )
        val check = ModelCheck(ModelId("main-model"), setOf(ModelRole.MAIN), failed, null)
        compose.setContent { RunResult(RunState.Done(SetupOutcome.Failed(listOf(check)))) }
        compose.onNodeWithText("The reply is longer than the 32 MiB this app reads, so it was not used.").assertExists()
    }

    private companion object {
        const val KEY = "plain-placeholder-limit-0004"
        const val WAIT_MILLIS = 30_000L

        /** The adapters' default line limit, 16 MiB, and reply limit, 32 MiB. */
        const val DEFAULT_LINE_BYTES = 16 * 1024 * 1024
        const val DEFAULT_REPLY_BYTES = 32 * 1024 * 1024
    }
}
