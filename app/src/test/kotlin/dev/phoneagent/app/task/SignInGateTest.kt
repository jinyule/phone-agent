package dev.phoneagent.app.task

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.chatgpt.LocalIssuer
import dev.phoneagent.app.model.chatgpt.PLAN_REF
import dev.phoneagent.app.model.chatgpt.planSettings
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.chatgpt.CallbackPage
import dev.phoneagent.core.model.chatgpt.ChatGptEndpoints
import dev.phoneagent.core.model.chatgpt.SignInPage
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.security.ProviderException
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A task whose main model is a ChatGPT plan's starts and goes on only while its sign-in is good. */
@RunWith(AndroidJUnit4::class)
class SignInGateTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val issuer = LocalIssuer()
    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun close() {
        issuer.close()
    }

    /** One install of the app: its directories and Keystore, and [services] as a process makes them. */
    private inner class Install {
        private val dir = folder.newFolder()
        val cipher = SoftwareCipher()
        var services = started()

        init {
            File(dir, ModelSettingsFile.NAME)
                .writeText(Json.encodeToString(serializer<ModelSettings>(), planSettings()))
        }

        private fun started() =
            ModelServices(
                lazyOf(dir),
                lazyOf(File(dir, "no-backup").apply { mkdirs() }),
                cipher,
                chatGpt = issuer.builder,
            )

        /** The app's next process: only what is on disk is known. */
        fun restart() {
            services = started()
        }

        suspend fun signedIn(again: Boolean = false) {
            val chatGpt = services.chatGptSignIns.chatGpt()
            val page: SignInPage = if (again) chatGpt.signInAgain(PLAN_REF) else chatGpt.newRegistration(PLAN_REF)
            val result = page.signIn(issuer.browser, CallbackPage("Sign-in", "Go back to PhoneAgent")).result
            check(result.signedIn) { result }
        }

        suspend fun signedOut() {
            services.chatGptSignIns.sessions().signOut(PLAN_REF)
        }

        /** The token is refused and so is its renewal. */
        suspend fun ended() {
            val sessions = services.chatGptSignIns.sessions()
            val current = sessions.secret(PLAN_REF, rejected = null)
            issuer.ended = true
            try {
                sessions.secret(PLAN_REF, rejected = current)
                error("renewed")
            } catch (expected: ModelError.SignInExpired) {
                // The sign-in ended.
            } finally {
                issuer.ended = false
            }
        }

        /** What keeps a new task from starting, `null` when it starts; [steps] are its start's. */
        suspend fun problemOfStarting(steps: StartSteps = StartSteps()): TaskProblem? =
            try {
                AppTaskLauncher(context, services, steps = steps).start(scope, TaskOptions()).session.close()
                null
            } catch (unavailable: TaskUnavailableException) {
                unavailable.reason
            }
    }

    private fun inTime(block: suspend CoroutineScope.() -> Unit) {
        runBlocking {
            try {
                withTimeout(60.seconds, block)
            } finally {
                checkNotNull(scope.coroutineContext[Job]).cancelAndJoin()
            }
        }
    }

    @Test
    fun eachStateOfTheSignInLetsATaskStartOrSaysWhyNot() =
        inTime {
            val told = linkedMapOf<String, TaskProblem?>()

            told["never signed in"] = Install().problemOfStarting()
            told["signed in"] = Install().apply { signedIn() }.problemOfStarting()
            told["signed out"] =
                Install()
                    .apply {
                        signedIn()
                        signedOut()
                    }.problemOfStarting()
            told["ended"] =
                Install()
                    .apply {
                        signedIn()
                        ended()
                    }.problemOfStarting()

            issuer.scopes = ChatGptEndpoints.SCOPES.removeSuffix(" " + ChatGptEndpoints.PLAN_SCOPE)
            told["without plan use"] = Install().apply { signedIn() }.problemOfStarting()
            issuer.scopes = ChatGptEndpoints.SCOPES

            val keystore = Install().apply { signedIn() }
            keystore.restart()
            keystore.cipher.openFailure = ProviderException("not now")
            told["unreadable for now"] = keystore.problemOfStarting()
            keystore.cipher.openFailure = null
            told["readable again"] = keystore.problemOfStarting()
            keystore.restart()
            keystore.cipher.forget()
            told["never to be read again"] = keystore.problemOfStarting()

            val leaving = Install().apply { signedIn() }
            issuer.revoking = CountDownLatch(1)
            val signOut = launch { leaving.signedOut() }
            val revocations = issuer.requests.count { it.startsWith("/oauth/revoke") }
            while (issuer.requests.count { it.startsWith("/oauth/revoke") } == revocations) delay(10.milliseconds)
            told["signing out"] = leaving.problemOfStarting()
            issuer.revoking.countDown()
            signOut.join()

            assertEquals(
                mapOf(
                    "never signed in" to TaskProblem.SIGN_IN_NEEDED,
                    "signed in" to null,
                    "signed out" to TaskProblem.SIGN_IN_NEEDED,
                    "ended" to TaskProblem.SIGN_IN_NEEDED,
                    "without plan use" to TaskProblem.PLAN_DISABLED,
                    "unreadable for now" to TaskProblem.SIGN_IN_UNREADABLE,
                    "readable again" to null,
                    "never to be read again" to TaskProblem.SIGN_IN_NEEDED,
                    "signing out" to TaskProblem.SIGN_IN_NEEDED,
                ),
                told,
            )
        }

    @Test
    fun aTaskKeptBackMakesNoSessionAndAsksForNoDisplay() =
        inTime {
            var steps = 0
            val sessions = File(context.filesDir, "sessions")
            val problem = Install().problemOfStarting(StartSteps(prepare = { steps++ }))

            assertEquals(TaskProblem.SIGN_IN_NEEDED, problem)
            assertEquals(0, steps)
            assertEquals(emptyList<String>(), sessions.list().orEmpty().toList())
        }

    @Test
    fun aStoppedTaskGoesOnOnlyOnceTheUserSignedInAgain() =
        inTime {
            val install = Install().apply { signedIn() }
            val task = AppTaskLauncher(context, install.services).start(scope, TaskOptions())
            task.runtime.stop(StopCause.USER)
            task.runtime.phase.first { it is Phase.Stopped }

            suspend fun resumed(): Any =
                try {
                    task.session.resume(scope).also { run ->
                        run.stop(StopCause.USER)
                        run.phase.first { it is Phase.Stopped }
                    }
                    "went on"
                } catch (unavailable: TaskUnavailableException) {
                    unavailable.reason
                }

            val told = mutableListOf(resumed())
            install.signedOut()
            told += resumed()
            install.signedIn(again = true)
            told += resumed()
            task.session.close()

            assertEquals(listOf("went on", TaskProblem.SIGN_IN_NEEDED, "went on"), told)
        }

    /** A command a sign-in kept back is the user's to send again; one for a missing model or key is not. */
    @OptIn(ExperimentalCoroutinesApi::class) // runCurrent
    @Test
    fun theCommandASignInKeptBackIsGivenBackAtAStartAndAtANextRun() =
        runTest {
            val given = linkedMapOf<TaskProblem, List<List<String>>>()
            for (problem in TaskProblem.entries) {
                val task = FakeTask()
                var failure: Exception? = TaskUnavailableException(problem)
                val tasks = TaskController(backgroundScope) { _, _ -> failure?.let { throw it } ?: task.started }
                tasks.send("open mail")
                runCurrent()
                assertEquals(problem, tasks.view.value.problem)
                val atStart = tasks.takeUnsent()

                failure = null
                tasks.send("open mail")
                runCurrent()
                task.run.phase.value = Phase.Stopped(StopCause.USER)
                runCurrent()
                task.resumeFailure = TaskUnavailableException(problem)
                tasks.send("go on")
                runCurrent()
                assertEquals(problem, tasks.view.value.problem)
                given[problem] = listOf(atStart, tasks.takeUnsent())
            }
            val back =
                setOf(
                    TaskProblem.STILL_SAVING,
                    TaskProblem.SIGNING_IN,
                    TaskProblem.SIGN_IN_NEEDED,
                    TaskProblem.PLAN_DISABLED,
                    TaskProblem.SIGN_IN_UNREADABLE,
                )
            val expected =
                TaskProblem.entries.associateWith {
                    if (it in back) listOf(listOf("open mail"), listOf("go on")) else listOf(emptyList(), emptyList())
                }
            assertEquals(expected, given)
        }
}
