package dev.phoneagent.app.ui.settings

import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.ResetLeftover
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.app.model.setup.FormPreset
import dev.phoneagent.app.model.setup.FormProblem
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.core.model.openai.ProviderPresets
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

/** The screen's "test and save" always ends in a state the screen shows, and keeps what it saved. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class ModelSettingsViewModelTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val provider = FakeProvider()
    private val cipher = SoftwareCipher()
    private val services by lazy {
        ModelServices(temp.newFolder("files"), temp.newFolder("no_backup"), cipher, io = UnconfinedTestDispatcher())
    }
    private val form get() =
        ProviderForm.start(null).copy(baseUrl = provider.baseUrl, apiKey = KEY, mainModel = "main-model")

    @Before
    fun main() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun stop() {
        Dispatchers.resetMain()
        provider.close()
    }

    /** Runs "test and save" of [form] on a new view model; the state it ends in, and the model. */
    private fun run(form: ProviderForm): Pair<RunState, ModelSettingsViewModel> {
        val model = ModelSettingsViewModel(services)
        model.edit(form)
        return runToEnd(model) to model
    }

    /**
     * Starts "test and save" on [model] and waits for the run to end, however it ends: the state it ends
     * in. A check of that state then fails at once with it, an error included.
     */
    private fun runToEnd(model: ModelSettingsViewModel): RunState {
        model.testAndSave()
        return runBlocking { withTimeout(HANG_MILLIS) { model.run.first { it !is RunState.Testing } } }
    }

    /** The end state of [form]'s run, or the class of what kept it from ending. */
    private fun endOf(form: ProviderForm): Any = runCatching { run(form).first }.getOrElse { it.javaClass.simpleName }

    @Test
    fun addressesAndHeaderValuesTheHttpClientRefusesEndAsFormProblems() {
        val addresses =
            listOf("http://127.0.0.1:0/v1", "http://127.0.0.1:65536/v1", "http://192.168.1.5:114341/v1")
                .associateWith { endOf(form.copy(baseUrl = it)) }
        val header = mapOf("header café" to endOf(form.copy(headers = mapOf("X-Note" to "café"))))
        assertEquals(
            addresses.mapValues { RunState.Done(SetupOutcome.Invalid(listOf(FormProblem.BASE_URL_INVALID))) } +
                header.mapValues { RunState.Done(SetupOutcome.Invalid(listOf(FormProblem.HEADER_INVALID))) },
            addresses + header,
        )
        assertEquals(emptyList<FakeProvider.Seen>(), provider.requests)
    }

    @Test
    fun aSavedFormShowsTheContextWindowItSaved() {
        val (end, model) = run(form.copy(contextTokens = 16_000))
        assertTrue(end.toString(), (end as RunState.Done).outcome is SetupOutcome.Saved)
        assertEquals(16_000, model.form.value.contextTokens)
        assertEquals(16_000, ModelSettingsViewModel(services).form.value.contextTokens)
    }

    @Test
    fun anUnexpectedFailureEndsTheRunAsAnErrorAndTheNextRunWorks() {
        cipher.sealFailure = IllegalStateException("not a real failure")
        val (end, model) = run(form)
        assertEquals(RunState.Error, end)
        cipher.sealFailure = null
        val again = runToEnd(model)
        assertTrue(again.toString(), (again as? RunState.Done)?.outcome is SetupOutcome.Saved)
    }

    /** Waits until [model]'s trial waits in [hold]; fails with what its run ended in if that comes first. */
    private fun awaitHeld(
        hold: FakeProvider.Hold,
        model: ModelSettingsViewModel,
    ) {
        val ended =
            runBlocking {
                withTimeout(HANG_MILLIS) {
                    val end = async { model.run.first { it !is RunState.Testing } }
                    try {
                        select<RunState?> {
                            hold.arrival.onAwait { null }
                            end.onAwait { it }
                        }
                    } finally {
                        end.cancel()
                    }
                }
            }
        check(ended == null) { "the run ended before its trial waited: $ended" }
    }

    @Test
    fun theFormCannotChangeWhileItIsBeingTested() {
        val hold = provider.holdTrials()
        val model = ModelSettingsViewModel(services)
        model.edit(form)
        model.testAndSave()
        // Collected first, so a run that takes edits meanwhile shows where they went.
        val whileHeld =
            try {
                awaitHeld(hold, model)
                model.edit(model.form.value.copy(mainModel = "newer-model"))
                val afterEdit = model.form.value.mainModel
                model.choosePreset(FormPreset.OpenAi(ProviderPresets.DEEPSEEK))
                listOf(afterEdit, model.form.value.presetId)
            } finally {
                hold.release()
            }
        val end = runBlocking { withTimeout(HANG_MILLIS) { model.run.first { it !is RunState.Testing } } }
        val shownAfterSave = model.form.value.mainModel
        model.edit(model.form.value.copy(mainModel = "newer-model"))
        assertEquals(
            listOf("main-model", null, "Saved", "main-model", "newer-model"),
            whileHeld +
                listOf(
                    (end as? RunState.Done)?.outcome?.javaClass?.simpleName,
                    shownAfterSave,
                    model.form.value.mainModel,
                ),
        )
    }

    /**
     * Clearing the keys while a form is being tested would delete the key the run is about to save,
     * once the run gives the settings lock back: asked for then, it is ignored.
     */
    @Test
    fun aClearOfTheKeysWhileAFormIsBeingTestedIsIgnored() {
        val hold = provider.holdTrials()
        val model = ModelSettingsViewModel(services)
        model.edit(form)
        model.testAndSave()
        try {
            awaitHeld(hold, model)
            model.clearKeys()
        } finally {
            hold.release()
        }
        val end = runBlocking { withTimeout(HANG_MILLIS) { model.run.first { it !is RunState.Testing } } }
        // Takes the settings lock after a clear that waited for it, if one did.
        val loaded = runBlocking { services.reload() } as SettingsState.Ready
        val saved = (end as? RunState.Done)?.outcome as? SetupOutcome.Saved
        assertEquals(
            listOf<Any?>("Saved", CredentialStatus.PRESENT, saved?.settings, "Done"),
            listOf(
                saved?.javaClass?.simpleName,
                loaded.keys.values.singleOrNull(),
                loaded.settings,
                model.run.value.javaClass.simpleName,
            ),
        )
    }

    @Test
    fun aClearThatCouldNotDeleteTheKeysSaysKeysAreLeft() {
        val (saved, model) = run(form)
        check((saved as? RunState.Done)?.outcome is SetupOutcome.Saved) { "saved first: $saved" }
        val keys = File(temp.root, "no_backup/credentials").toPath()
        val before = Files.getPosixFilePermissions(keys)
        // Listed, but neither written nor searched: no key in it can be deleted.
        Files.setPosixFilePermissions(keys, setOf(PosixFilePermission.OWNER_READ))
        val left =
            try {
                model.clearKeys()
                model.run.value
            } finally {
                Files.setPosixFilePermissions(keys, before)
            }
        model.clearKeys()

        assertEquals(
            listOf(RunState.KeysCleared(setOf(ResetLeftover.KEYS)), RunState.KeysCleared(emptySet())),
            listOf(left, model.run.value),
        )
    }

    /** Services on [files], whose loads run on [io] and wait while [gate] is held. */
    private fun gated(
        files: File,
        io: CoroutineDispatcher,
        gate: Mutex,
    ) = ModelServices(files, File(files, "keys").apply { mkdirs() }, cipher, io = io, lock = gate)

    private fun writeSaved(files: File) =
        ModelSettingsFile(File(files, ModelSettingsFile.NAME)).save(SettingsFixtures.settings())

    private suspend fun ModelSettingsViewModel.close() =
        withTimeout(HANG_MILLIS) { checkNotNull(viewModelScope.coroutineContext[Job]).cancelAndJoin() }

    @Test
    fun aReloadThatEndsAfterTheFormIsOfferedKeepsTheEdit() =
        runTest {
            val main = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(main)
            val gate = Mutex()
            val warm = gated(temp.newFolder("warm"), main, gate)
            withTimeout(HANG_MILLIS) { warm.reload() }
            check(gate.tryLock())
            val model = ModelSettingsViewModel(warm)
            try {
                testScheduler.runCurrent()
                val offered = model.settings.value is SettingsState.Ready
                model.edit(form)
                gate.unlock()
                testScheduler.advanceUntilIdle()
                assertEquals(listOf<Any>(true, "main-model"), listOf(offered, model.form.value.mainModel))
            } finally {
                if (gate.isLocked) gate.unlock()
                model.close()
            }
        }

    @Test
    fun aColdScreenIsReadyOnlyWithTheFormSetFromTheLoadAndTakesNoEditBefore() =
        runTest {
            val main = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(main)
            val gate = Mutex()
            val files = temp.newFolder("cold")
            writeSaved(files)
            check(gate.tryLock())
            val model = ModelSettingsViewModel(gated(files, main, gate))
            val seen = mutableListOf<Pair<String, String>>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                // Inline at each change: what a screen offering the form would show with it.
                model.settings.collect { seen += it.javaClass.simpleName to model.form.value.mainModel }
            }
            try {
                testScheduler.runCurrent()
                model.edit(form)
                val beforeLoad = model.form.value.mainModel
                gate.unlock()
                testScheduler.advanceUntilIdle()
                assertEquals(
                    listOf("", listOf("Loading" to "", "Ready" to SettingsFixtures.MAIN.value)),
                    listOf(beforeLoad, seen),
                )
            } finally {
                if (gate.isLocked) gate.unlock()
                model.close()
            }
        }

    @Test
    fun aReopenedScreenStartsFromTheSavedFormAtOnceAndALaterLoadChangesOnlyTheSetupShown() =
        runTest {
            val main = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(main)
            val gate = Mutex()
            val files = temp.newFolder("reopen")
            writeSaved(files)
            val warm = gated(files, main, gate)
            withTimeout(HANG_MILLIS) { warm.reload() }
            check(gate.tryLock())
            val model = ModelSettingsViewModel(warm)
            try {
                val opened = listOf(model.settings.value is SettingsState.Ready, model.form.value.mainModel)
                model.edit(model.form.value.copy(mainModel = "edited-model"))
                check(File(files, ModelSettingsFile.NAME).delete())
                gate.unlock()
                testScheduler.advanceUntilIdle()
                val after = listOf((model.settings.value as? SettingsState.Ready)?.settings, model.form.value.mainModel)
                assertEquals(
                    listOf(listOf(true, SettingsFixtures.MAIN.value), listOf(null, "edited-model")),
                    listOf(opened, after),
                )
            } finally {
                if (gate.isLocked) gate.unlock()
                model.close()
            }
        }

    @Test
    fun repeatedPressesWhileTestingStartOnlyOneRun() {
        val hold = provider.holdTrials()
        val model = ModelSettingsViewModel(services)
        try {
            model.edit(form)
            model.testAndSave()
            awaitHeld(hold, model)
            repeat(4) { model.testAndSave() }
            hold.release()
            val end = runBlocking { withTimeout(HANG_MILLIS) { model.run.first { it !is RunState.Testing } } }
            assertTrue(end.toString(), (end as? RunState.Done)?.outcome is SetupOutcome.Saved)
            assertEquals(2, provider.requests.size)
        } finally {
            hold.release()
            runBlocking { model.close() }
        }
    }

    @Test
    fun aResetThatLeavesKeysEndsSayingSoAndACleanOneEndsIdle() {
        val (end, model) = run(form)
        check((end as RunState.Done).outcome is SetupOutcome.Saved) { end }
        val keys = File(temp.root, "no_backup/credentials").toPath()
        val writable = Files.getPosixFilePermissions(keys)
        Files.setPosixFilePermissions(keys, writable.filterNot { it.name.endsWith("_WRITE") }.toSet())
        try {
            model.reset()
        } finally {
            Files.setPosixFilePermissions(keys, writable)
        }
        val left = model.run.value
        model.reset()
        assertEquals(
            listOf(RunState.ResetLeft(setOf(ResetLeftover.KEYS)), RunState.Idle),
            listOf(left, model.run.value),
        )
    }

    @Test
    fun aNewMainModelTakesTheContextWindowStoredForIt() {
        provider.listing =
            """{"object":"list","data":[{"id":"main-model","context_length":32768},""" +
            """{"id":"small","context_length":8192}]}"""
        // "seeing" is not listed: it is stored with the default window.
        val (end, _) =
            run(form.copy(lightModel = "small", visionModel = "seeing", visionImages = true, contextTokens = 16_000))
        check((end as RunState.Done).outcome is SetupOutcome.Saved) { end }

        /** The context window a view model on the saved settings shows after [edits], one by one. */
        fun after(vararg edits: ProviderForm.() -> ProviderForm): Int? {
            val model = ModelSettingsViewModel(services)
            for (edit in edits) model.edit(model.form.value.edit())
            return model.form.value.contextTokens
        }
        val typed: ProviderForm.() -> ProviderForm = { copy(contextTokens = 20_000) }
        // Collected first, so each edit shows the window it leaves.
        val seen =
            mapOf(
                "main model changed to one the settings store" to after({ copy(mainModel = "small") }),
                "main model changed to one they do not store" to after({ copy(mainModel = "fresh-model") }),
                "main model changed to one stored with the default" to after({ copy(mainModel = "seeing") }),
                "window typed, then spaces around the main model" to after(typed, { copy(mainModel = " main-model ") }),
                "main model and window changed at once" to after({ copy(mainModel = "small", contextTokens = 20_000) }),
                "window typed, main model kept" to after(typed),
                "window typed, then the light model changed" to after(typed, { copy(lightModel = "") }),
                "window typed, then the main model changed" to after(typed, { copy(mainModel = "small") }),
                "another provider, then a model stored for the old one" to
                    after({ switchedTo(FormPreset.OpenAi(ProviderPresets.DEEPSEEK)) }, { copy(mainModel = "small") }),
            )
        assertEquals(
            mapOf(
                "main model changed to one the settings store" to 8_192,
                "main model changed to one they do not store" to null,
                "main model changed to one stored with the default" to null,
                "window typed, then spaces around the main model" to 20_000,
                "main model and window changed at once" to 20_000,
                "window typed, main model kept" to 20_000,
                "window typed, then the light model changed" to 20_000,
                "window typed, then the main model changed" to 8_192,
                "another provider, then a model stored for the old one" to null,
            ),
            seen,
        )
    }

    @Test
    fun aNewMainModelKeepsItsContextWindowThroughSaveAndReopen() {
        provider.listing =
            """{"object":"list","data":[{"id":"main-model","context_length":32768},""" +
            """{"id":"small","context_length":8192}]}"""
        val (end, _) = run(form.copy(lightModel = "small", contextTokens = 16_000))
        check((end as RunState.Done).outcome is SetupOutcome.Saved) { end }

        /** After the main model became [main] and the form was saved: stored, shown, and shown on reopening. */
        fun saved(main: String): List<Int?> {
            val model = ModelSettingsViewModel(services)
            model.edit(model.form.value.copy(mainModel = main))
            val done = runToEnd(model)
            val outcome = (done as? RunState.Done)?.outcome
            assertTrue(done.toString(), outcome is SetupOutcome.Saved)
            val stored =
                (outcome as SetupOutcome.Saved)
                    .settings
                    .providers
                    .single()
                    .models
                    .firstOrNull { it.id.value == main }
                    ?.capabilities
                    ?.contextTokens
            return listOf(
                stored,
                model.form.value.contextTokens,
                ModelSettingsViewModel(services).form.value.contextTokens,
            )
        }
        // Collected first; the second save starts from what the first one saved.
        val seen = mapOf("small" to saved("small"), "fresh-model" to saved("fresh-model"))
        assertEquals(
            mapOf(
                "small" to listOf(8_192, 8_192, 8_192),
                // Stored as the default nothing named, which the form leaves for the user to fill in.
                "fresh-model" to listOf(ProviderForm.DEFAULT_CONTEXT_TOKENS, null, null),
            ),
            seen,
        )
    }

    private companion object {
        const val KEY = "sk-test-not-a-real-key"

        /** Ends only a run that hangs: every wait in this class ends at an event, never at this. */
        const val HANG_MILLIS = 120_000L
    }
}
