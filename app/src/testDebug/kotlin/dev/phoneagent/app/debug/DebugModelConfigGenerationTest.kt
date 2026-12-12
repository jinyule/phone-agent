package dev.phoneagent.app.debug

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.SettingsLoad
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.app.model.setup.ProviderForm
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.app.task.AppTaskLauncher
import dev.phoneagent.app.task.StartedTask
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskUnavailableException
import dev.phoneagent.core.agent.RetryInterceptor
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.TurnEnded
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

/**
 * A debug request publishes the model settings and the retry count as one generation: a task never
 * starts with the settings of one request and the count of another, whether it starts while a
 * request saves or after one failed halfway, nor with a count saved for settings other than its
 * own, which the settings screen saves without one. While a count is unsaved every status says so,
 * a broken request's included. The app's own launcher starts the tasks; every 429 says
 * `Retry-After: 0`, so a task's requests are one plus its retries at once.
 */
@RunWith(AndroidJUnit4::class)
class DebugModelConfigGenerationTest {
    private val app = App(ApplicationProvider.getApplicationContext())

    @After
    fun stop() {
        app.close()
    }

    @Test
    @Suppress("InjectDispatcher") // The caller uses the launcher's dispatcher so it reaches the lock in place.
    fun aTaskStartedWhileARequestSavesWaitsForItAndTakesItsSettingsWithItsCount() {
        assertEquals("passed", app.submit(MAIN, ""","retries":0"""))
        val write = WritePause()
        val racing = DebugModelConfig(app.services, app.countWritten(write::hold))
        val saving = checkNotNull(racing.submit(app.request(NEW, ""","retries":$COUNT""")))
        val task =
            runBlocking {
                try {
                    write.await(saving)
                    app.provider.trialStatus = RATE_LIMITED
                    withContext(Dispatchers.IO) {
                        supervisorScope {
                            // Starting in place on I/O reaches the lock. Reading the mark without the lock
                            // would instead refuse the task here, before the writer is let go. This check
                            // relies on the start running up to that lock without changing threads: were
                            // it dispatched before the lock, it would not have ended here either way.
                            val starting = async(start = CoroutineStart.UNDISPATCHED) { app.start() }
                            val early = starting.isCompleted
                            write.release()
                            assertFalse("a task started, or was refused, before the count was written", early)
                            withTimeout(WAIT) { starting.await() }
                        }
                    }
                } finally {
                    write.release()
                    withTimeout(WAIT) { saving.join() }
                }
            }
        assertEquals(List(1 + COUNT) { NEW }, app.rateLimited(task))
    }

    @Test
    fun aSettingsScreenSaveWhileARequestPublishesLeavesTasksTheProductsCountForTheScreensSettings() {
        assertEquals("passed", app.submit(MAIN, ""","retries":0"""))
        val write = WritePause()
        val racing = DebugModelConfig(app.services, app.countWritten(write::hold))
        val saving = checkNotNull(racing.submit(app.request(NEW, ""","retries":$COUNT""")))
        try {
            runBlocking { write.await(saving) }
            assertTrue("the screen saved its settings", app.screenSaves(app.form(MAIN)) is SetupOutcome.Saved)
        } finally {
            write.release()
            runBlocking { withTimeout(WAIT) { saving.join() } }
        }
        assertEquals("passed", statusOf(racing))
        assertEquals(MAIN, app.savedModel())
        app.provider.trialStatus = RATE_LIMITED
        assertEquals(List(1 + PRODUCT) { MAIN }, app.rateLimited(runBlocking { app.start() }))
    }

    @Test
    fun aSettingsScreenSaveBeforeARequestPublishesLeavesTasksTheRequestsCount() {
        assertEquals("passed", app.submit(MAIN, ""","retries":0"""))
        val screen = AtomicReference<SetupOutcome>()
        val racing =
            DebugModelConfig(
                app.services,
                app.retriesWritten {
                    // The request's mark is being written: its settings are not saved yet.
                    if (screen.get() == null) screen.set(app.screenSaves(app.form(MAIN, HEADER)))
                },
            )
        assertEquals("passed", app.submit(NEW, ""","retries":$COUNT""", through = racing))
        assertTrue("the screen saved its settings first", screen.get() is SetupOutcome.Saved)
        assertEquals(NEW, app.savedModel())
        app.provider.trialStatus = RATE_LIMITED
        assertEquals(List(1 + COUNT) { NEW }, app.rateLimited(runBlocking { app.start() }))
    }

    @Test
    fun settingsTheScreenSavesAfterARequestTakeTheProductsCountWhateverPartOfThemDiffers() {
        val other =
            FakeProvider().apply {
                listing = app.provider.listing
                retryAfter = "0"
            }
        try {
            val screens =
                listOf(
                    app.form(MAIN) to app.provider,
                    app.form(NEW, HEADER) to app.provider,
                    app.form(NEW, base = other.baseUrl) to other,
                )
            for ((form, provider) in screens) {
                assertEquals("passed", app.submit(NEW, ""","retries":$COUNT"""))
                assertTrue(app.screenSaves(form) is SetupOutcome.Saved)
                provider.trialStatus = RATE_LIMITED
                val sent = app.rateLimited(runBlocking { app.start() }, provider)
                provider.trialStatus = OK
                assertEquals("$form", List(1 + PRODUCT) { form.mainModel }, sent)
            }
        } finally {
            other.close()
        }
    }

    @Test
    fun aCountNotWrittenAfterTheSettingsWereSavedKeepsTasksFromStartingUntilARequestSaves() {
        assertEquals("passed", app.submit(MAIN, ""","retries":0"""))
        val failing = DebugModelConfig(app.services, app.countWritten { throw IOException("refused") })
        assertEquals("error: $UNSAVED", app.submit(NEW, ""","retries":$COUNT""", through = failing))
        assertEquals(NEW, app.savedModel())
        assertEquals("error: $UNSAVED", statusOf(DebugModelConfig(app.services, DebugRetries(app.saved))))
        app.provider.trialStatus = RATE_LIMITED
        app.refusedWith(IllegalStateException::class.java)

        app.provider.trialStatus = OK
        app.provider.listingStatus = UNAUTHORIZED
        assertEquals("error: $UNSAVED", app.submit(NEW, ""","retries":$COUNT"""))
        app.refusedWith(IllegalStateException::class.java)
        app.provider.listingStatus = OK
        assertEquals("passed", app.submit(NEW, ""","retries":2"""))
        app.provider.trialStatus = RATE_LIMITED
        assertEquals(List(1 + 2) { NEW }, app.rateLimited(runBlocking { app.start() }))
    }

    @Test
    fun aBrokenRequestAfterACountWentUnsavedSaysBothUntilARequestSaves() {
        assertEquals("passed", app.submit(MAIN, ""","retries":0"""))
        var refusing = true
        val mark = WritePause()
        val config =
            DebugModelConfig(
                app.services,
                app.countWritten {
                    if (refusing) throw IOException("refused")
                    mark.hold()
                },
            )
        assertEquals("error: $UNSAVED" to true, app.submit(NEW, ""","retries":$COUNT""", config) to pending(config))
        val restarted = DebugModelConfig(app.services, DebugRetries(app.saved))
        assertEquals("error: $UNSAVED" to true, statusOf(restarted) to pending(restarted))
        assertEquals("broken" to true, app.submit(NEW, ""","retries":"0"""", config) to pending(config))
        app.refusedWith(IllegalStateException::class.java)
        // The saved settings already name NEW, so the write hook now stops at the mark.
        refusing = false
        val hold = app.provider.holdTrials()
        val saving = checkNotNull(config.submit(app.request(NEW, ""","retries":$COUNT""")))
        try {
            runBlocking { mark.await(saving) }
            val initial = Json.parseToJsonElement(config.status()).jsonObject
            assertEquals(
                "the first running status keeps retriesUnsaved",
                mapOf("state" to "running", "retriesUnsaved" to "true"),
                initial.mapValues { it.value.jsonPrimitive.content },
            )
            mark.release()
            assertEquals("the trial was reached", NEW, runBlocking { hold.nextTrial(saving) })
            val running = Json.parseToJsonElement(config.status()).jsonObject
            assertEquals(
                "running" to NEW,
                running["state"]?.jsonPrimitive?.content to running["model"]?.jsonPrimitive?.content,
            )
            assertTrue("running progress keeps retriesUnsaved", pending(config))
            assertNull(config.submit(app.request(MAIN, "")))
            assertEquals("busy" to true, statusOf(config) to pending(config))
        } finally {
            mark.release()
            hold.release()
            runBlocking { withTimeout(WAIT) { saving.join() } }
        }
        assertEquals("passed" to false, statusOf(config) to pending(config))
    }

    @Test
    fun aBrokenRequestAfterACountWentUnsavedSaysBothUntilAResetEnds() {
        assertEquals("passed", app.submit(MAIN, ""","retries":0"""))
        var refusing = true
        val config = DebugModelConfig(app.services, app.countWritten { if (refusing) throw IOException("refused") })
        assertEquals("error: $UNSAVED" to true, app.submit(NEW, ""","retries":$COUNT""", config) to pending(config))
        assertEquals("broken" to true, app.submit(NEW, ""","retry":0""", config) to pending(config))
        assertNull(config.received(null))
        assertEquals("broken: unreadable" to true, statusOf(config) to pending(config))
        config.receiving()
        assertEquals("receiving" to true, statusOf(config) to pending(config))
        refusing = false
        app.provider.listingStatus = UNAUTHORIZED
        assertEquals("failed" to false, app.submit(NEW, ""","reset":true""", config) to pending(config))
        app.refusedWith(TaskUnavailableException::class.java)
    }

    @Test
    fun aMarkThatCannotBeWrittenEndsTheRequestBeforeAnythingChanged() {
        assertEquals("passed", app.submit(MAIN, ""","retries":0"""))
        assertTrue(File(app.saved.parentFile, "retries.tmp").mkdir())
        val before = app.provider.requests.size
        assertEquals("error", app.submit(NEW, ""","retries":$COUNT"""))
        assertEquals(before, app.provider.requests.size)
        assertEquals(MAIN, app.savedModel())
        app.provider.trialStatus = RATE_LIMITED
        assertEquals(listOf(MAIN), app.rateLimited(runBlocking { app.start() }))
    }

    @Test
    fun aResetWhoseMarkCannotBeWrittenDeletesNothing() {
        assertEquals("passed", app.submit(MAIN, ""","retries":0"""))
        assertTrue(app.saved.delete() && app.saved.mkdir() && File(app.saved, "kept").createNewFile())
        val before = app.provider.requests.size
        assertEquals("error", app.submit(NEW, ""","reset":true,"retries":$COUNT"""))
        assertEquals(before, app.provider.requests.size)
        assertEquals(MAIN, app.savedModel())
        app.refusedWith(IOException::class.java)
    }

    @Test
    fun aResetThatCannotDeleteTheSettingsCallsNoModelAndKeepsTasksFromStartingUntilOneEnds() {
        assertEquals("passed", app.submit(MAIN, ""","retries":0"""))
        val files = app.context.filesDir
        check(files.setWritable(false, false) && !files.canWrite()) { "no write permission to take" }
        val before = app.provider.requests.size
        assertEquals("error: $UNSAVED", app.submit(NEW, ""","reset":true,"retries":$COUNT"""))
        check(files.setWritable(true, true))
        assertEquals(before, app.provider.requests.size)
        assertEquals(MAIN, app.savedModel())
        app.refusedWith(IllegalStateException::class.java)

        app.provider.listingStatus = UNAUTHORIZED
        assertEquals("failed", app.submit(NEW, ""","reset":true,"retries":$COUNT"""))
        assertEquals(null, app.savedModel())
        app.refusedWith(TaskUnavailableException::class.java)
    }

    /**
     * Holds a synchronous file write while the test observes the request or starts a task. Events
     * decide every result; [HANG] and [WAIT] only end a run that hangs.
     */
    private class WritePause {
        private val waiting = CompletableDeferred<Unit>()
        private val released = CompletableDeferred<Unit>()

        fun hold() =
            runBlocking {
                waiting.complete(Unit)
                checkNotNull(withTimeoutOrNull(HANG) { released.await() }) { "the write was not let go" }
            }

        suspend fun await(saving: Job) {
            val reached =
                withTimeout(HANG) {
                    select {
                        waiting.onAwait { true }
                        saving.onJoin { false }
                    }
                }
            assertTrue("the write was reached before the request ended", reached)
        }

        fun release() {
            released.complete(Unit)
        }
    }

    /** The app's settings, its saved count and its launcher, over a fake provider. */
    private class App(
        val context: Context,
    ) {
        val provider =
            FakeProvider().apply {
                listing =
                    """{"object":"list","data":[{"id":"$MAIN","context_length":32768},""" +
                    """{"id":"$NEW","context_length":32768}]}"""
                retryAfter = "0"
            }
        val services = ModelServices(context.filesDir, context.noBackupFilesDir, SoftwareCipher())
        val saved = File(context.noBackupFilesDir, "debug/retries")
        private val config = DebugModelConfig(services, DebugRetries(saved))
        private val job = SupervisorJob()

        fun close() {
            context.filesDir.setWritable(true, true)
            runBlocking { job.cancelAndJoin() }
            provider.close()
        }

        fun request(
            model: String,
            extra: String,
            base: String = provider.baseUrl,
        ) = """{"baseUrl":"$base","auth":"none","models":{"main":"$model"}$extra}""".toByteArray()

        /** The form the settings screen fills in for [model] with [extra] fields, at [base]. */
        fun form(
            model: String,
            extra: String = "",
            base: String = provider.baseUrl,
        ): ProviderForm =
            Json
                .decodeFromString(serializer<DebugModelRequest>(), String(request(model, extra, base), Charsets.UTF_8))
                .form()

        /** Saves [form] as the settings screen does. */
        fun screenSaves(form: ProviderForm): SetupOutcome =
            runBlocking { withTimeout(WAIT) { services.testAndSave(form) } }

        /** Submits a request for [model] with [extra] fields through [through]; [statusOf] once it ended. */
        fun submit(
            model: String,
            extra: String,
            through: DebugModelConfig = config,
        ): String {
            runBlocking { withTimeout(WAIT) { through.submit(request(model, extra))?.join() } }
            return statusOf(through)
        }

        /** The main model of the settings on disk, `null` without any. */
        fun savedModel(): String? =
            (ModelSettingsFile(File(context.filesDir, ModelSettingsFile.NAME)).load() as? SettingsLoad.Loaded)
                ?.settings
                ?.roles
                ?.getValue(ModelRole.MAIN)
                ?.model
                ?.value

        /** The saved count, whose writes run [atWrite] once the settings on disk name [NEW]. */
        fun countWritten(atWrite: () -> Unit): DebugRetries = retriesWritten { if (savedModel() == NEW) atWrite() }

        /** The saved count, whose every write (the mark too) runs [atWrite] first. */
        fun retriesWritten(atWrite: () -> Unit): DebugRetries =
            DebugRetries(
                object : File(saved.path) {
                    override fun getAbsoluteFile(): File {
                        atWrite()
                        return super.getAbsoluteFile()
                    }
                },
            )

        suspend fun start(): StartedTask = AppTaskLauncher(context, services).start(CoroutineScope(job), TaskOptions())

        /** Runs [task] to the end of its turn while every model request meets a 429; the models it asked [on]. */
        fun rateLimited(
            task: StartedTask,
            on: FakeProvider = provider,
        ): List<String?> =
            runBlocking {
                val before = on.requests.size
                task.runtime.followup(UserInput(listOf(Part.Text("打开设置"))))
                withTimeout(WAIT) {
                    while (task.session
                            .log()
                            .records
                            .none { it.event is TurnEnded }
                    ) {
                        delay(POLL_MS)
                    }
                }
                val attempts =
                    task.session
                        .log()
                        .records
                        .map { it.event }
                        .filterIsInstance<AssistantAttempt>()
                assertEquals(attempts.map { ModelErrorKind.RATE_LIMITED }, attempts.map { it.error })
                val sent = on.requests.drop(before).map { it.model }
                assertEquals(attempts.size, sent.size)
                sent
            }

        /** Checks that a task fails to start with [failure], sending nothing. */
        fun <T : Throwable> refusedWith(failure: Class<T>) {
            val before = provider.requests.size
            assertThrows(failure) { runBlocking { start() } }
            assertEquals(before, provider.requests.size)
        }
    }

    private companion object {
        const val MAIN = "main-model"
        const val NEW = "new-model"
        const val COUNT = 3
        const val PRODUCT = RetryInterceptor.DEFAULT_MAX_RETRIES
        const val HEADER = ""","headers":{"X-Case":"1"}"""
        const val OK = 200
        const val UNAUTHORIZED = 401
        const val RATE_LIMITED = 429
        const val UNSAVED = "retries_unsaved"
        const val POLL_MS = 20L
        val WAIT = 20.seconds
        val HANG = 120.seconds
    }
}

/** The state [through] reports, and its reason after a colon when it gives one. */
private fun statusOf(through: DebugModelConfig): String {
    val status = Json.parseToJsonElement(through.status()).jsonObject
    return listOfNotNull(status["state"], status["reason"]).joinToString(": ") { it.jsonPrimitive.content }
}

/** Whether the status [through] reports says the settings still wait for their count. */
private fun pending(through: DebugModelConfig): Boolean =
    Json
        .parseToJsonElement(through.status())
        .jsonObject["retriesUnsaved"]
        ?.jsonPrimitive
        ?.boolean == true
