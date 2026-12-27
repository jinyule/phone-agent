package dev.phoneagent.app.signin

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.SignInEnded
import dev.phoneagent.app.model.chatgpt.LocalIssuer
import dev.phoneagent.app.model.chatgpt.PLAN_REF
import dev.phoneagent.app.model.chatgpt.PlanAccess
import dev.phoneagent.app.model.chatgpt.SignInRemoved
import dev.phoneagent.app.model.chatgpt.SignOutEnd
import dev.phoneagent.app.model.chatgpt.planSettings
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.model.credential.chatGptVaultDir
import dev.phoneagent.app.model.credential.storedRecordsIn
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.settings.SettingsLoad
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.StartedTask
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.chatgpt.CallbackPage
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Signing out of ChatGPT and deleting a sign-in: first its task is stopped, then its settings and tokens go. */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
@RunWith(AndroidJUnit4::class)
class EndSignInTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val issuer = LocalIssuer()
    private val filesDir by lazy { File(folder.root, "files").apply { mkdirs() } }
    private val settingsFile by lazy { ModelSettingsFile(File(filesDir, ModelSettingsFile.NAME)) }
    private val noBackupDir by lazy { folder.newFolder() }
    private val services by lazy {
        ModelServices(lazyOf(filesDir), lazyOf(noBackupDir), SoftwareCipher(), chatGpt = issuer.builder)
    }

    @After
    fun close() = issuer.close()

    private suspend fun signedIn(settings: ModelSettings? = planSettings()) {
        settings?.let(settingsFile::save)
        services.reload()
        val page = services.chatGptSignIns.chatGpt().newRegistration(PLAN_REF)
        check(page.signIn(issuer.browser, CallbackPage("Sign-in", "Go back to PhoneAgent")).result.signedIn)
    }

    private fun inTime(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(60.seconds, block) }

    private suspend fun access() = services.chatGptSignIns.access(PLAN_REF)

    private fun revocations() = issuer.requests.count { it.startsWith("/oauth/revoke") }

    @Test
    fun signingOutWaitsUntilTheTaskHasStopped() =
        inTime {
            signedIn()
            val task = FakeTask(signIn = PLAN_REF)
            val tasks = TaskController(this) { _, _ -> task.started }
            tasks.send("open mail")
            task.run.phase.value = Phase.Running(1, 1)

            val leaving = launch { assertEquals(CONFIRMED, endSignIn(tasks, services, PLAN_REF, delete = false)) }
            delay(300.milliseconds)
            assertEquals(listOf(StopCause.USER), task.run.stops)
            val meanwhile = listOf(access(), revocations())
            assertEquals("still signed in while the task stops", listOf(PlanAccess.READY, 0), meanwhile)

            task.run.phase.value = Phase.Stopped(StopCause.USER)
            leaving.join()
            assertEquals(listOf(PlanAccess.SIGN_IN_NEEDED, 1), listOf(access(), revocations()))
            assertTrue("its record, for signing in again", storedRecordsIn(chatGptVaultDir(noBackupDir)))
            assertEquals("signing in again goes on with it", SettingsLoad.Loaded(planSettings()), settingsFile.load())
            tasks.newTask()
        }

    @Test
    fun signingOutWaitsForATaskThatIsStillOpening() =
        inTime {
            signedIn()
            val task = FakeTask(signIn = PLAN_REF)
            val gate = CompletableDeferred<StartedTask>()
            val tasks = TaskController(this) { _, _ -> gate.await() }
            tasks.send("open mail")

            val leaving = async { endSignIn(tasks, services, PLAN_REF, delete = false) }
            delay(300.milliseconds)
            assertEquals("still signed in while the task opens", PlanAccess.READY, access())
            gate.complete(task.started)
            while (task.run.stops.isEmpty()) delay(10.milliseconds)
            task.run.phase.value = Phase.Stopped(StopCause.USER)
            assertEquals(CONFIRMED, leaving.await())
            assertEquals(listOf(StopCause.USER), task.run.stops)
            tasks.newTask()
        }

    @Test
    fun aSignOutThatChatGptDidNotHearOfIsToldAsSuch() =
        inTime {
            signedIn()
            issuer.close()
            assertEquals(SignInEnded.SignedOut(SignOutEnd.UNCONFIRMED), services.endSignIn(PLAN_REF))
            assertEquals(PlanAccess.SIGN_IN_NEEDED, access())
        }

    /** What [TaskController.stopUsing] does to a task shown, being opened, or of another sign-in. */
    @Test
    fun onlyATaskOfTheSignInIsStopped() =
        runTest {
            val stops = linkedMapOf<String, List<StopCause>>()
            for ((case, used) in listOf("its own" to PLAN_REF, "another" to OTHER, "a key" to null)) {
                val task = FakeTask(signIn = used)
                val tasks = TaskController(backgroundScope) { _, _ -> task.started }
                tasks.send("open mail")
                runCurrent()
                val stopping = backgroundScope.launch { tasks.stopUsing(PLAN_REF, next = PLAN_REF) }
                runCurrent()
                assertEquals(case, used == PLAN_REF, stopping.isActive)
                task.run.phase.value = Phase.Stopped(StopCause.USER)
                runCurrent()
                assertFalse(case, stopping.isActive)
                tasks.stopUsing(PLAN_REF, next = PLAN_REF)
                stops[case] = task.run.stops.toList()
            }
            assertEquals(
                mapOf("its own" to listOf(StopCause.USER), "another" to emptyList(), "a key" to emptyList()),
                stops,
            )
        }

    @Test
    fun aTaskStillOpeningIsStoppedWhenNewTasksUseTheSignIn() =
        runTest {
            for (next in listOf(PLAN_REF, OTHER, null)) {
                val task = FakeTask(signIn = next)
                val gate = CompletableDeferred<StartedTask>()
                val tasks = TaskController(backgroundScope) { _, _ -> gate.await() }
                tasks.send("open mail")
                runCurrent()
                val stopping = backgroundScope.launch { tasks.stopUsing(PLAN_REF, next) }
                runCurrent()
                assertEquals("$next", next == PLAN_REF, stopping.isActive)
                gate.complete(task.started)
                runCurrent()
                assertEquals("$next", if (next == PLAN_REF) listOf(StopCause.USER) else emptyList(), task.run.stops)
                task.run.phase.value = Phase.Stopped(StopCause.USER)
                runCurrent()
                assertFalse("$next", stopping.isActive)
            }
        }

    @Test
    fun aStoppedTaskThatIsBeingContinuedIsStoppedAgain() =
        runTest {
            val task = FakeTask(signIn = PLAN_REF)
            val tasks = TaskController(backgroundScope) { _, _ -> task.started }
            tasks.send("open mail")
            runCurrent()
            task.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            val gate = CompletableDeferred<Unit>()
            task.resumeGate = gate
            tasks.send("go on")
            runCurrent()

            val stopping = backgroundScope.launch { tasks.stopUsing(PLAN_REF, next = null) }
            runCurrent()
            assertTrue("its next run is still opening", stopping.isActive)
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf(emptyList(), listOf(StopCause.USER)), task.runs.map { it.stops })
            assertTrue("its next run has not stopped yet", stopping.isActive)
            task.run.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertFalse(stopping.isActive)
        }

    @Test
    fun deletingTakesTheSettingsThatUseItAlong() =
        inTime {
            signedIn()
            val tasks = TaskController(this) { _, _ -> error("no task") }
            val ended = endSignIn(tasks, services, PLAN_REF, delete = true)
            assertEquals(SignInEnded.Deleted(SignInRemoved(SignOutEnd.CONFIRMED, deleted = true)), ended)
            assertEquals(SettingsLoad.Empty, settingsFile.load())
            assertFalse("the record", storedRecordsIn(chatGptVaultDir(noBackupDir)))
        }

    @Test
    fun deletingKeepsSettingsThatDoNotNeedIt() =
        inTime {
            val keyed = SettingsFixtures.settings()
            val both =
                keyed.copy(
                    providers = keyed.providers + planSettings().providers,
                    roles = keyed.roles + (ModelRole.LIGHT to planSettings().roles.getValue(ModelRole.MAIN)),
                )
            for (settings in listOf(keyed, both)) {
                signedIn(settings)
                assertTrue(services.endSignIn(PLAN_REF, delete = true) is SignInEnded.Deleted)
                assertEquals(keyed.providers, (settingsFile.load() as SettingsLoad.Loaded).settings.providers)
            }
        }

    @Test
    fun withSettingsThatCannotBeWrittenTheSignInIsNotDeleted() =
        inTime {
            signedIn()
            check(filesDir.setWritable(false))
            try {
                assertEquals(SignInEnded.SettingsKept, services.endSignIn(PLAN_REF, delete = true))
            } finally {
                filesDir.setWritable(true)
            }
            assertEquals(PlanAccess.READY, access())
            assertEquals(SettingsLoad.Loaded(planSettings()), settingsFile.load())
        }

    private companion object {
        val OTHER = SecretRef("chatgpt/other")
        val CONFIRMED = SignInEnded.SignedOut(SignOutEnd.CONFIRMED)
    }
}
