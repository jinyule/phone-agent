package dev.phoneagent.app.ui.settings

import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.app.model.setup.FormPreset
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.core.model.openai.ProviderPresets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * The settings page asks for the main model's context window while the one saved for it is the
 * default nothing named, and stops asking once the user fills one in.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class WindowReminderTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val temp = TemporaryFolder()

    private val provider = FakeProvider()

    private val files by lazy { temp.newFolder("files") }

    private val services by lazy {
        ModelServices(
            files,
            temp.newFolder("no_backup"),
            SoftwareCipher(),
            io = UnconfinedTestDispatcher(),
        )
    }

    /** What the page shows: the view model's state when [shows] last read it; the page is set on the first read. */
    private var shown by mutableStateOf<ModelSettingsViewModel?>(null)
    private var pageSettings by mutableStateOf<SettingsState>(SettingsState.Loading)
    private var pageForm by mutableStateOf(ProviderForm.start(null))
    private var pageRun by mutableStateOf<RunState>(RunState.Idle)

    /** The provider's list names only "main-model": "unlisted-model" is saved with the default window. */
    private val unlisted get() =
        ProviderForm.start(null).copy(baseUrl = provider.baseUrl, apiKey = KEY, mainModel = "unlisted-model")

    @After
    fun stop() {
        provider.close()
    }

    /**
     * [block] with the view model's main dispatcher unconfined, as the other settings tests run it;
     * then what it left for the main thread runs.
     */
    private fun <T> onMain(block: () -> T): T {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            return block()
        } finally {
            Dispatchers.resetMain()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun newModel(): ModelSettingsViewModel = onMain { ModelSettingsViewModel(services) }

    private fun ModelSettingsViewModel.edited(change: ProviderForm.() -> ProviderForm) =
        onMain {
            edit(form.value.change())
        }

    /** "Test and save" of the form [model] shows; asserts it saved. */
    private fun ModelSettingsViewModel.saved() {
        val end =
            onMain {
                testAndSave()
                runBlocking { withTimeout(WAIT_MILLIS) { run.first { it is RunState.Done } } }
            }
        assertTrue(end.toString(), (end as RunState.Done).outcome is SetupOutcome.Saved)
    }

    /** How many times the page [model] drives shows [text]. */
    private fun ModelSettingsViewModel.shows(text: String): Int {
        if (shown ==
            null
        ) {
            compose.setContent { shown?.let { ModelSettingsScreen(pageSettings, pageForm, pageRun, it) } }
        }
        shown = this
        pageSettings = settings.value
        pageForm = form.value
        pageRun = run.value
        compose.waitForIdle()
        return compose.onAllNodesWithText(text).fetchSemanticsNodes().size
    }

    @Test
    fun aDefaultWindowIsAskedForUntilTheUserFillsOneIn() {
        val model = newModel()
        model.edited { unlisted }
        val seen = mutableMapOf<String, Int>()
        seen["before anything is saved"] = model.shows(ASKS)
        model.saved()
        seen["saved with the default window"] = model.shows(ASKS)
        model.edited { copy(contextTokens = 64_000) }
        seen["a window typed in"] = model.shows(ASKS)
        model.edited { copy(contextTokens = null) }
        seen["the window cleared again"] = model.shows(ASKS)
        model.edited { copy(mainModel = "other-model") }
        seen["another main model, not saved yet"] = model.shows(ASKS)
        model.edited { copy(mainModel = "unlisted-model", contextTokens = 64_000) }
        model.saved()
        seen["saved with the window typed in"] = model.shows(ASKS)
        seen["the page opened again"] = newModel().shows(ASKS)
        assertEquals(
            mapOf(
                "before anything is saved" to 0,
                "saved with the default window" to 1,
                "a window typed in" to 0,
                "the window cleared again" to 1,
                "another main model, not saved yet" to 0,
                "saved with the window typed in" to 0,
                "the page opened again" to 0,
            ),
            seen,
        )
    }

    /** A window the provider's list gave is known: an empty field does not ask for it. */
    @Test
    fun aListedWindowIsNotAskedForEvenWithTheFieldEmpty() {
        val model = newModel()
        model.edited { unlisted.copy(mainModel = "main-model") }
        model.saved()
        val seen = listOf(model.shows(ASKS), model.edited { copy(contextTokens = null) }.let { model.shows(ASKS) })
        assertEquals(listOf(0, 0), seen)
    }

    /**
     * The default window is the saved provider's: a form moved to another provider, naming a main
     * model of the same name with the field empty, does not ask for it.
     */
    @Test
    fun aDefaultWindowSavedUnderAnotherProviderIsNotAskedFor() {
        val model = newModel()
        model.edited { unlisted }
        model.saved()
        val sameProvider = model.shows(ASKS)
        onMain { model.choosePreset(FormPreset.OpenAi(ProviderPresets.DEEPSEEK)) }
        val form = model.form.value
        assertEquals(
            listOf("deepseek", "unlisted-model", null),
            listOf(form.providerId.value, form.mainModel, form.contextTokens),
        )
        assertEquals(listOf(1, 0), listOf(sameProvider, model.shows(ASKS)))
    }

    /**
     * A settings file written before windows had a source keeps its window: the form starts with it,
     * and the page does not ask for one even once the field is cleared.
     */
    @Test
    fun aWindowSavedBeforeWindowsHadASourceIsKeptAndNeverAskedFor() {
        val old = checkNotNull(javaClass.getResource("/model-settings/written-before-anthropic.json")).readText()
        File(files, ModelSettingsFile.NAME).writeText(old)
        val model = newModel()
        val form = model.form.value
        val opened = model.shows(ASKS)
        model.edited { copy(contextTokens = null) }
        assertEquals(
            listOf("deepseek-chat", 64_000, 0, 0),
            listOf(form.mainModel, form.contextTokens, opened, model.shows(ASKS)),
        )
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun aDefaultWindowIsAskedForInChinese() {
        val model = newModel()
        model.edited { unlisted }
        model.saved()
        assertEquals(listOf(1, 0), listOf(model.shows(ASKS_ZH), model.shows(ASKS)))
    }

    private companion object {
        const val KEY = "sk-test-not-a-real-key"

        /** Ends only a run that hangs: every wait here ends at an event, never at this. */
        const val WAIT_MILLIS = 120_000L

        const val ASKS =
            "The provider's model list does not say how large this model's context window is, so the app " +
                "assumes one and trims old screens early. Enter the window from the model's documentation."

        const val ASKS_ZH = "服务商的模型列表没有给出这个模型的上下文长度，App 按估计值运行，会提前裁掉旧的界面内容。请按模型文档填写上下文长度。"
    }
}
