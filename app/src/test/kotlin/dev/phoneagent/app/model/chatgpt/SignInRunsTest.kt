package dev.phoneagent.app.model.chatgpt

import android.view.Display
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.SurfaceLeases
import dev.phoneagent.app.browser.OpenResult
import dev.phoneagent.app.model.credential.ChatGptVaultFiles
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.app.service.FrontState
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskProblem
import dev.phoneagent.app.task.holdPhoneForSignIn
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.chatgpt.ChatGptEndpoints
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * However a sign-in attempt ends, the tasks get the phone back: only once the user is back in the
 * app when the browser opened, at once when it did not.
 */
@RunWith(AndroidJUnit4::class)
class SignInRunsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val issuer = LocalIssuer()
    private val phones = mutableListOf<Phone>()

    @After
    fun close() = issuer.close()

    /** The app around the attempts, on the test's one thread as on the main one. */
    private inner class Phone(
        scope: CoroutineScope,
        attempt: Duration = 10.minutes,
        leaving: Duration = 1.minutes,
        io: CoroutineDispatcher = Dispatchers.IO,
        browser: suspend Phone.(String) -> OpenResult,
    ) {
        val cipher = SoftwareCipher()
        val front = MutableStateFlow(FrontState(inFront = true))
        val task = FakeTask()
        val tasks = TaskController(scope) { _, _ -> task.started }

        /** Tells the attempt that the browser was started, before the opening returns. */
        var started: () -> Unit = {}

        /** The addresses the browser was opened with. */
        val opened = mutableListOf<String>()

        /** What was told as each hold was given back. */
        val toldAtRelease = mutableListOf<SignInRun>()
        private val leases = SurfaceLeases()
        private val vault = ChatGptVaultFiles(folder.newFolder(), cipher)
        val signIns =
            ChatGptSignIns(vault, lazyOf(folder.newFolder()), io, issuer.builderWaiting(attempt))
        val runs: SignInRuns =
            SignInRuns(
                scope,
                signIns,
                hold = {
                    tasks.holdPhoneForSignIn(leases)?.let { held ->
                        AutoCloseable {
                            toldAtRelease += runs.state.value
                            held.close()
                        }
                    }
                },
                opener = { url, started ->
                    this.started = started
                    assertFalse("the phone is taken before the browser opens", free())
                    browser(url).also { if (it == OpenResult.OPENED) started() }
                },
                front = front,
                callback = { CallbackText("PhoneAgent", "Go back to the app") },
                leaving = leaving,
            )

        init {
            phones += this
        }

        /** Whether a task may use the main display and start. */
        fun free(): Boolean {
            val display = leases.take(Display.DEFAULT_DISPLAY).also { if (it) leases.give(Display.DEFAULT_DISPLAY) }
            val slot = tasks.holdForSignIn()?.also { it.close() } != null
            assertEquals("the display and the slot go together", display, slot)
            return slot
        }

        /** The browser comes up over the app. */
        fun covered() {
            front.value = FrontState(inFront = false, pauses = front.value.pauses + 1)
        }

        fun back() {
            front.value = front.value.copy(inFront = true)
        }

        /** The browser opens [url] over the app. */
        fun shows(url: String): OpenResult {
            opened += url
            covered()
            return OpenResult.OPENED
        }

        suspend fun ended(): SignInRun = runs.state.first { it != SignInRun.Working }

        /** What the attempt came to in the browser: the phone stays taken until the user is back. */
        suspend fun endedOnceBack(overBy: suspend () -> Unit): SignInRun {
            overBy()
            repeat(TURNS) { yield() }
            assertEquals("while the browser is in front", SignInRun.Working, runs.state.value)
            assertFalse("while the browser is in front", free())
            back()
            return ended().also { assertTrue("back in the app", free()) }
        }

        fun end() = (runs.state.value as? SignInRun.Ended)?.end
    }

    private fun onMain(block: suspend CoroutineScope.() -> Unit) =
        runBlocking {
            val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
            try {
                withTimeout(60.seconds) { scope.block() }
            } finally {
                // An attempt still waiting for its user would keep a failed test from ending.
                for (phone in phones) {
                    phone.covered()
                    phone.back()
                }
                checkNotNull(scope.coroutineContext[Job]).cancelAndJoin()
            }
        }

    /** Waits until core has the browser's answer and settled the attempt, off this thread. */
    private suspend fun settled(until: () -> Boolean) {
        while (!until()) delay(POLL)
        delay(SETTLE)
    }

    @Test
    fun aSignInKeepsTheTasksAwayUntilTheUserIsBack() =
        onMain {
            val phone = Phone(this) { shows(it).also { _ -> issuer.approve(opened.last()) } }
            phone.runs.start()
            assertEquals(SignInRun.Working, phone.runs.state.value)
            phone.tasks.send("open mail")
            repeat(TURNS) { yield() }
            assertEquals(TaskProblem.SIGNING_IN, phone.tasks.view.value.problem)

            val run = phone.endedOnceBack { settled { issuer.requests.any { "authorization_code" in it } } }

            val ended = run as SignInRun.Ended
            assertEquals(SignInEnd.SIGNED_IN, ended.end)
            assertEquals(PlanAccess.READY, phone.signIns.access(checkNotNull(ended.ref)))
            phone.tasks.send("open mail")
            repeat(TURNS) { yield() }
            assertEquals(listOf("open mail"), phone.task.run.followups)
        }

    @Test
    fun withATaskAtWorkNoBrowserOpens() =
        onMain {
            val phone = Phone(this) { shows(it) }
            phone.tasks.send("open mail")
            phone.runs.start()
            assertEquals(SignInRun.Ended(SignInEnd.BUSY), phone.runs.state.value)
            repeat(TURNS) { yield() }
            assertEquals(emptyList<String>(), phone.opened)
            assertEquals(listOf("open mail"), phone.task.run.followups)
        }

    private fun notOpened(
        result: OpenResult,
        end: SignInEnd,
    ) = onMain {
        val phone = Phone(this) { result }
        phone.runs.start()
        phone.ended()
        assertEquals(end, phone.end())
        assertTrue(phone.free())
    }

    @Test
    fun withNoBrowserTheTasksGetThePhoneBack() = notOpened(OpenResult.NO_BROWSER, SignInEnd.NO_BROWSER)

    @Test
    fun withNoDefaultBrowserTheTasksGetThePhoneBack() =
        notOpened(OpenResult.NO_DEFAULT_BROWSER, SignInEnd.NO_DEFAULT_BROWSER)

    @Test
    fun afterABrowserThatDidNotStartTheTasksGetThePhoneBack() =
        notOpened(OpenResult.LAUNCH_FAILED, SignInEnd.BROWSER_FAILED)

    @Test
    fun afterAFailureNobodyExpectedTheTasksGetThePhoneBack() =
        onMain {
            val phone = Phone(this) { error("a bug") }
            phone.runs.start()
            phone.ended()
            assertEquals(SignInEnd.FAILED, phone.end())
            assertTrue(phone.free())
        }

    @Test
    fun afterTheUserTookTooLongTheTasksGetThePhoneBackOnceTheyAreBack() =
        onMain {
            val phone = Phone(this, attempt = 300.milliseconds) { shows(it) }
            phone.runs.start()
            settled { phone.opened.isNotEmpty() }
            phone.endedOnceBack { delay(600.milliseconds) }
            assertEquals(SignInEnd.TIMED_OUT, phone.end())
        }

    @Test
    fun aRefusalInTheBrowserGivesThePhoneBackOnceTheUserIsBack() =
        onMain {
            val answered = CompletableDeferred<Unit>()
            val phone =
                Phone(this) { url ->
                    shows(url).also {
                        issuer.deny(url)
                        answered.complete(Unit)
                    }
                }
            phone.runs.start()
            phone.endedOnceBack { settled { answered.isCompleted } }
            assertEquals(SignInEnd.DENIED, phone.end())
        }

    @Test
    fun aSignInThatCannotBeSavedGivesThePhoneBackOnceTheUserIsBack() =
        onMain {
            val phone = Phone(this) { shows(it).also { _ -> issuer.approve(opened.last()) } }
            phone.cipher.refuseSeal = true
            phone.runs.start()
            phone.endedOnceBack { settled { issuer.requests.any { "authorization_code" in it } } }
            assertEquals(SignInEnd.SAVE_FAILED, phone.end())
        }

    @Test
    fun cancelledBeforeTheBrowserOpenedTheTasksGetThePhoneBack() =
        onMain {
            for (opening in listOf(false, true)) {
                val asked = CompletableDeferred<Unit>()
                val phone =
                    Phone(this) {
                        asked.complete(Unit)
                        awaitCancellation()
                    }
                phone.runs.start()
                if (opening) asked.await()
                phone.runs.cancel()
                assertEquals("opening: $opening", SignInRun.None, phone.ended())
                assertTrue("opening: $opening", phone.free())
            }
        }

    @Test
    fun cancelledInTheBrowserTheTasksGetThePhoneBackOnceTheUserIsBack() =
        onMain {
            val phone = Phone(this) { shows(it) }
            phone.runs.start()
            settled { phone.opened.isNotEmpty() }
            assertEquals(SignInRun.None, phone.endedOnceBack { phone.runs.cancel() })
        }

    /** An opening cut short after it started the browser returns nothing, and the browser is there. */
    @Test
    fun cancelledWhileTheOpeningReturnsTheTasksGetThePhoneBackOnceTheUserIsBack() =
        onMain {
            val phone =
                Phone(this) {
                    shows(it)
                    started()
                    awaitCancellation()
                }
            phone.runs.start()
            settled { phone.opened.isNotEmpty() }
            assertEquals(SignInRun.None, phone.endedOnceBack { phone.runs.cancel() })
        }

    /** The activity is still resumed for a moment after the browser was started. */
    @Test
    fun anAttemptOverBeforeTheBrowserCoveredTheAppWaitsForIt() =
        onMain {
            val phone =
                Phone(this) { url ->
                    opened += url
                    OpenResult.OPENED
                }
            phone.runs.start()
            settled { phone.opened.isNotEmpty() }
            phone.runs.cancel()
            repeat(TURNS) { yield() }
            assertFalse("the browser is still coming up", phone.free())
            phone.covered()
            repeat(TURNS) { yield() }
            assertFalse("the browser is in front", phone.free())
            phone.back()
            phone.ended()
            assertTrue(phone.free())
        }

    @Test
    fun besideABrowserThatNeverCoversTheAppTheWaitEnds() =
        onMain {
            val phone = Phone(this, leaving = 50.milliseconds) { OpenResult.OPENED.also { _ -> opened += "" } }
            phone.runs.start()
            settled { phone.opened.isNotEmpty() }
            phone.runs.cancel()
            assertNotNull("the wait ends", withTimeoutOrNull(30.seconds) { phone.ended() })
            assertTrue(phone.free())
        }

    @Test
    fun oneAttemptAtATimeAndANewSignInEachTime() =
        onMain {
            val phone = Phone(this) { shows(it).also { _ -> issuer.approve(opened.last()) } }
            val refs = mutableListOf<SecretRef?>()
            repeat(2) { n ->
                phone.runs.start()
                phone.runs.start()
                phone.endedOnceBack { settled { issuer.requests.count { "authorization_code" in it } == n + 1 } }
                refs += (phone.runs.state.value as SignInRun.Ended).ref
            }
            assertEquals(2, phone.opened.size)
            assertNotEquals(refs[0], refs[1])
        }

    @Test
    fun signingInAgainKeepsTheSignInAndMayAllowThePlan() =
        onMain {
            val phone = Phone(this) { shows(it).also { _ -> issuer.approve(opened.last()) } }
            issuer.scopes = ChatGptEndpoints.SCOPES.removeSuffix(" " + ChatGptEndpoints.PLAN_SCOPE)
            phone.runs.start()
            phone.endedOnceBack { settled { issuer.requests.any { "authorization_code" in it } } }
            val first = phone.runs.state.value as SignInRun.Ended
            assertEquals(SignInEnd.PLAN_DISABLED, first.end)

            issuer.scopes = ChatGptEndpoints.SCOPES
            phone.runs.start(again = first.ref, consent = true)
            phone.endedOnceBack { settled { issuer.requests.count { "authorization_code" in it } == 2 } }
            assertEquals(SignInRun.Ended(SignInEnd.SIGNED_IN, first.ref), phone.runs.state.value)
            assertEquals(listOf(false, true), phone.opened.map { "prompt=consent" in it })
        }

    /** The client the authorization names: the issued one, or the app itself for a new sign-in. */
    private fun clientIn(url: String) = url.toHttpUrl().queryParameter("client_id")

    @Test
    fun aClientIssuedToAnUnfinishedSignInServesTheNextAttemptUntilTheUserLeaves() =
        onMain {
            val phone = Phone(this) { shows(it).also { _ -> issuer.approve(opened.last()) } }
            phone.cipher.refuseSeal = true
            val runs =
                List(3) { n ->
                    if (n == 2) phone.runs.leave()
                    phone.runs.start()
                    phone.endedOnceBack { settled { issuer.requests.count { "authorization_code" in it } == n + 1 } }
                }.map { it as SignInRun.Ended }
            assertEquals(List(3) { SignInEnd.SAVE_FAILED to true }, runs.map { it.end to it.unfinishedConnection })
            val (first, second, afterLeaving) = phone.opened.map(::clientIn)
            assertNotEquals("the retry has the issued client", first, second)
            assertEquals("after leaving, a new sign-in", first, afterLeaving)
            assertEquals(runs[0].ref, runs[1].ref)
            assertNotEquals(runs[0].ref, runs[2].ref)
        }

    @Test
    fun signingInAgainDoesNotTakeUpAnUnfinishedNewSignIn() =
        onMain {
            val phone = Phone(this) { shows(it).also { _ -> issuer.approve(opened.last()) } }
            phone.runs.start()
            val signedIn = phone.endedOnceBack { settled { issuer.requests.any { "authorization_code" in it } } }
            val ref = checkNotNull((signedIn as SignInRun.Ended).ref)
            phone.cipher.refuseSeal = true
            phone.runs.start()
            phone.endedOnceBack { settled { issuer.requests.count { "authorization_code" in it } == 2 } }
            phone.cipher.refuseSeal = false

            phone.runs.start(again = ref)
            val again = phone.endedOnceBack { settled { issuer.requests.count { "authorization_code" in it } == 3 } }
            assertEquals(SignInRun.Ended(SignInEnd.SIGNED_IN, ref), again)
        }

    /** Who hears of the end may start a task or an attempt at once. */
    @Test
    fun theEndIsToldOnlyOnceTheTasksHaveThePhoneBack() =
        onMain {
            val phone = Phone(this) { OpenResult.NO_BROWSER }
            phone.runs.start()
            phone.ended()
            assertEquals(listOf<SignInRun>(SignInRun.Working), phone.toldAtRelease)
        }

    /** A save under way tells from the count that the user signed in again meanwhile. */
    @Test
    fun signingInAgainIsCountedAsItBeginsAndAsItEnds() =
        onMain {
            var again: SecretRef? = null
            var begun: Int? = null
            val phone =
                Phone(this) {
                    begun = again?.let(signIns::signInsOf)
                    shows(it).also { _ -> issuer.approve(opened.last()) }
                }
            phone.runs.start()
            phone.endedOnceBack { settled { issuer.requests.any { "authorization_code" in it } } }
            val ref = checkNotNull((phone.runs.state.value as SignInRun.Ended).ref)
            val before = phone.signIns.signInsOf(ref)

            again = ref
            phone.runs.start(again = ref)
            phone.endedOnceBack { settled { issuer.requests.count { "authorization_code" in it } == 2 } }
            assertEquals(listOf(before + 1, before + 2), listOf(begun, phone.signIns.signInsOf(ref)))
        }

    @Test
    fun leavingEndsTheAttemptAndForgetsHowTheLastWent() =
        onMain {
            val phone = Phone(this) { shows(it) }
            phone.runs.start()
            settled { phone.opened.isNotEmpty() }
            phone.back()
            phone.runs.leave()
            assertEquals(SignInRun.None, phone.ended())
            assertTrue(phone.free())

            val refused = Phone(this) { OpenResult.NO_BROWSER }
            refused.runs.start()
            refused.ended()
            refused.runs.leave()
            assertEquals(SignInRun.None, refused.runs.state.value)
        }

    private companion object {
        /** Enough turns of the thread for whatever is ready to run. */
        const val TURNS = 20
        val POLL = 10.milliseconds
        val SETTLE = 300.milliseconds
    }
}
