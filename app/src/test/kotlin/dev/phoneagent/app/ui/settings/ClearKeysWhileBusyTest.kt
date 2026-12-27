package dev.phoneagent.app.ui.settings

import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.credential.CredentialStatus
import dev.phoneagent.app.model.credential.Sealed
import dev.phoneagent.app.model.credential.SecretCipher
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.app.model.setup.FormPreset
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.core.model.openai.ProviderPresets
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * Clearing the saved API keys takes the screen like a "test and save" does: until it ends, the form
 * and every action wait, and its end overwrites nothing that started meanwhile.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class ClearKeysWhileBusyTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val provider = FakeProvider()
    private val models = mutableListOf<ModelSettingsViewModel>()
    private val form get() =
        ProviderForm.start(null).copy(baseUrl = provider.baseUrl, apiKey = KEY, mainModel = "main-model")

    @Before
    fun main() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun stop() {
        models.forEach { checkNotNull(it.viewModelScope.coroutineContext[Job]).cancel() }
        Dispatchers.resetMain()
        provider.close()
    }

    private fun services(
        io: HeldIo,
        cipher: SecretCipher = SoftwareCipher(),
    ) = ModelServices(temp.newFolder("files"), temp.newFolder("no_backup"), cipher, io = io)

    /** A view model on [services], its form set from the loaded settings, then [form] typed in. */
    private fun model(services: ModelServices): ModelSettingsViewModel {
        val model = ModelSettingsViewModel(services).also { models += it }
        within { model.settings.first { it is SettingsState.Ready } }
        model.edit(form)
        return model
    }

    @Test
    fun aTestAndSaveTappedWhileTheKeysAreClearedStartsNoSaveForALaterClearToDelete() {
        val io = HeldIo(2)
        val services = services(io)
        val model = model(services)
        io.holding = true

        val clear = model.launchedBy { clearKeys() }
        io.gates[0].await()
        val saves = model.launchedBy { testAndSave() }
        io.gates[0].open()
        within { clear.joinAll() }
        // A save that started is still before its first model here: its first disk read waits at the second gate.
        val again = model.launchedBy { clearKeys() }
        io.gates[1].open()
        within { (saves + again).joinAll() }
        val loaded = within { services.reload() } as SettingsState.Ready

        assertEquals(
            listOf(0, 0, null, emptyMap<Any, Any>(), RunState.KeysCleared(emptySet())),
            listOf(saves.size, provider.requests.size, loaded.settings, loaded.keys, model.run.value),
        )
    }

    @Test
    fun whileTheKeysAreBeingClearedTheFormAndEveryActionWait() {
        val io = HeldIo(1)
        val model = model(services(io))
        io.holding = true

        val clear = model.launchedBy { clearKeys() }
        io.gates[0].await()
        val tapped =
            model.launchedBy {
                edit(this.form.value.copy(mainModel = "edited-while-clearing"))
                choosePreset(FormPreset.OpenAi(ProviderPresets.DEEPSEEK))
                testAndSave()
                clearKeys()
            }
        val during = listOf(model.form.value.mainModel, model.form.value.presetId, tapped.size)
        io.gates[0].open()
        within { (clear + tapped).joinAll() }

        assertEquals(
            listOf("main-model", null, 0, 0, RunState.KeysCleared(emptySet())),
            during + listOf(provider.requests.size, model.run.value),
        )
    }

    /**
     * An unexpected failure of the screen's own load ends while a clear waits for it, so the form is
     * free again and a "test and save" starts behind the clear: the clear's end leaves that run on.
     */
    @Test
    fun aClearThatEndsAfterAnotherRunStartedLeavesThatRunOn() {
        val io = HeldIo(GATES_OF_LOAD_CLEAR_AND_SAVE)
        val cipher = FailingOpens()
        val services = services(io, cipher)
        val first = model(services)
        first.testAndSave()
        val saved = within { first.run.first { it is RunState.Done } }
        check((saved as RunState.Done).outcome is SetupOutcome.Saved) { "saved first: $saved" }
        io.holding = true
        // Its load holds the services and waits at the first gate.
        val model = model(services)
        io.gates[0].await()

        val clear = model.launchedBy { clearKeys() }
        cipher.failing = true
        io.gates[0].open()
        within { model.run.first { it == RunState.Error } }
        io.gates[1].await()
        cipher.failing = false
        val save = model.launchedBy { testAndSave() }
        io.gates[1].open()
        within { clear.joinAll() }
        // The save is before its first model: its first disk read waits at the third gate.
        val afterClear = model.run.value
        io.gates[2].open()
        within { save.joinAll() }
        val loaded = within { services.reload() } as SettingsState.Ready

        assertEquals(
            listOf<Any?>(RunState.Testing(null), "Saved", listOf(CredentialStatus.PRESENT)),
            listOf(
                afterClear,
                (model.run.value as? RunState.Done)?.outcome?.javaClass?.simpleName,
                loaded.keys.values.toList(),
            ),
        )
    }

    private companion object {
        const val KEY = "sk-test-not-a-real-key"
        const val GATES_OF_LOAD_CLEAR_AND_SAVE = 3
    }
}

private const val HANG_MILLIS = 60_000L

/** [block] in a blocking call that fails instead of hanging. */
private fun <T> within(block: suspend () -> T): T = runBlocking { withTimeout(HANG_MILLIS) { block() } }

/** The coroutines [action] launched in this view model's scope. */
private fun ModelSettingsViewModel.launchedBy(action: ModelSettingsViewModel.() -> Unit): List<Job> {
    val scope = checkNotNull(viewModelScope.coroutineContext[Job])
    val before = scope.children.toSet()
    action()
    return scope.children.filterNot { it in before }.toList()
}

/**
 * Work on [io]. While [holding], the n-th dispatch waits at the n-th of [gates], every
 * later one at the last, until the test opens it; a gate left shut lets work through after
 * [HANG_MILLIS], so a failing test ends.
 */
private class HeldIo(
    count: Int,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : CoroutineDispatcher() {
    val gates: List<Gate> = List(count) { Gate() }

    @Volatile
    var holding = false

    private val dispatched = AtomicInteger()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        val gate = if (holding) gates[minOf(dispatched.incrementAndGet(), gates.size) - 1] else null
        io.dispatch(context) {
            gate?.pass()
            block.run()
        }
    }
}

/** Where held work waits. */
private class Gate {
    private val reached = CountDownLatch(1)
    private val opened = CountDownLatch(1)

    fun pass() {
        reached.countDown()
        opened.await(HANG_MILLIS, TimeUnit.MILLISECONDS)
    }

    /** Waits until work reached this gate. */
    fun await() = check(reached.await(HANG_MILLIS, TimeUnit.MILLISECONDS)) { "no work reached the gate" }

    fun open() = opened.countDown()
}

/** A software cipher whose opens fail unexpectedly while [failing]. */
private class FailingOpens(
    private val cipher: SoftwareCipher = SoftwareCipher(),
) : SecretCipher by cipher {
    @Volatile
    var failing = false

    override fun open(
        sealed: Sealed,
        aad: ByteArray,
    ): ByteArray {
        check(!failing) { "synthetic unexpected failure" }
        return cipher.open(sealed, aad)
    }
}
