package dev.phoneagent.app.task

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.debug.DebugModelConfig
import dev.phoneagent.app.debug.DebugRetries
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.setup.FakeProvider
import dev.phoneagent.core.agent.RetryInterceptor
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/**
 * A debug build's tasks retry a failed request as many times as the debug model configuration
 * saved, through the app's own launcher: an eval run saves 0, so a rate limit fails the turn after
 * one request. Only a count that is not there is the product's default; one the app cannot read
 * keeps the task from starting. Every 429 says `Retry-After: 0`, so retries do not wait.
 */
@RunWith(AndroidJUnit4::class)
class DebugRetriesTaskTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val provider = FakeProvider().apply { retryAfter = "0" }
    private val saved = File(context.noBackupFilesDir, "debug/retries")
    private val services by lazy { ModelServices(context.filesDir, context.noBackupFilesDir, SoftwareCipher()) }
    private val config by lazy { DebugModelConfig(services, DebugRetries.of(context)) }
    private val job = SupervisorJob()

    @After
    fun stop() {
        runBlocking { job.cancelAndJoin() }
        provider.close()
    }

    /** Saves the fake provider's model through the debug configuration, with [extra] fields. */
    private fun configure(extra: String) {
        val request = """{"baseUrl":"${provider.baseUrl}","auth":"none","models":{"main":"main-model"}$extra}"""
        runBlocking { config.submit(request.toByteArray())?.join() }
        assertEquals(
            "passed",
            Json
                .parseToJsonElement(config.status())
                .jsonObject["state"]
                ?.jsonPrimitive
                ?.content,
        )
    }

    /**
     * A task of the app's launcher opened with [options], given a command, while every model request
     * meets a 429.
     */
    private fun rateLimitedTask(options: TaskOptions = TaskOptions()): StartedTask =
        runBlocking {
            provider.trialStatus = RATE_LIMITED
            AppTaskLauncher(context, services).start(CoroutineScope(job), options).also {
                it.runtime.followup(UserInput(listOf(Part.Text("打开设置"))))
            }
        }

    private fun events(task: StartedTask): List<SessionEvent> =
        runBlocking {
            task.session
                .log()
                .records
                .map { it.event }
        }

    private fun awaitUntil(done: () -> Boolean) =
        runBlocking {
            withTimeout(WAIT) {
                while (!done()) delay(POLL_MS)
            }
        }

    @Test
    fun toldToRetryNoneATaskSendsOneRequestOnARateLimitAndItsTurnFails() {
        configure(""","retries":0""")
        val before = provider.requests.size
        val task = rateLimitedTask()
        awaitUntil { events(task).any { it is TurnEnded } }

        assertEquals(TurnEndReason.FAILED, events(task).filterIsInstance<TurnEnded>().single().reason)
        assertEquals(
            listOf(ModelErrorKind.RATE_LIMITED),
            events(task).filterIsInstance<AssistantAttempt>().map { it.error },
        )
        assertEquals(1, provider.requests.size - before)
    }

    @Test
    fun toldToRetryNoneATaskTheComputerAskedForAlsoSendsOneRequestOnARateLimit() {
        configure(""","retries":0""")
        val before = provider.requests.size
        val task = rateLimitedTask(TaskOptions(unattended = true, planned = false))
        awaitUntil { events(task).any { it is TurnEnded } }

        assertEquals(TurnEndReason.FAILED, events(task).filterIsInstance<TurnEnded>().single().reason)
        assertEquals(1, provider.requests.size - before)
    }

    @Test
    fun toldNothingATaskRetriesARateLimitAsTheProductDoes() {
        configure("")
        assertFalse(saved.exists())
        val before = provider.requests.size
        val task = rateLimitedTask()
        awaitUntil { events(task).any { it is TurnEnded } }

        assertEquals(TurnEndReason.FAILED, events(task).filterIsInstance<TurnEnded>().single().reason)
        assertEquals(
            List(1 + PRODUCT) { ModelErrorKind.RATE_LIMITED },
            events(task).filterIsInstance<AssistantAttempt>().map { it.error },
        )
        assertEquals(1 + PRODUCT, provider.requests.size - before)
    }

    @Test
    fun toldToRetryTwiceATaskSendsThreeRequestsOnARateLimit() {
        configure(""","retries":2""")
        val before = provider.requests.size
        val task = rateLimitedTask()
        awaitUntil { events(task).any { it is TurnEnded } }

        assertEquals(TurnEndReason.FAILED, events(task).filterIsInstance<TurnEnded>().single().reason)
        assertEquals(
            List(1 + 2) { ModelErrorKind.RATE_LIMITED },
            events(task).filterIsInstance<AssistantAttempt>().map { it.error },
        )
        assertEquals(1 + 2, provider.requests.size - before)
    }

    @Test
    fun aSavedCountTheAppCannotReadKeepsTheTaskFromStarting() {
        configure(""","retries":0""")
        SettingsFixtures.unreadable(saved, "0")
        val before = provider.requests.size
        try {
            assertThrows(IOException::class.java) { rateLimitedTask() }
        } finally {
            check(saved.setReadable(true, true))
        }
        assertEquals(0, provider.requests.size - before)
    }

    private companion object {
        const val PRODUCT = RetryInterceptor.DEFAULT_MAX_RETRIES
        const val RATE_LIMITED = 429
        const val POLL_MS = 20L
        val WAIT = 20.seconds
    }
}
