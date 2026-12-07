package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.PairingOutcome
import dev.phoneagent.app.adb.PortChange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * [PairingFlow]: what the notification shows around a pairing, over fakes, in virtual time; where
 * Pair meets a search that ends, on real threads.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PairingFlowTest {
    private val config = SetupConfig(pairingSearchMs = WINDOW_MS, pairingPortWaitMs = WAIT_MS)
    private val announced = MutableSharedFlow<Int>()
    private var answer: suspend () -> PairingOutcome = { PairingOutcome.PAIRED }
    private val paired = mutableListOf<String>()

    /**
     * The notices in order, as `ask(problem, invalid)`, `pairing`, `paired`, `withdraw`, `replied`,
     * `askAgain(problem)`.
     */
    private val shown: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** What [PairingNotices.available] answers. */
    private var notificationsShow = true

    private val notices =
        object : PairingNotices {
            override fun ask(
                problem: PairingProblem?,
                invalid: Boolean,
            ) {
                shown += "ask($problem, $invalid)"
            }

            override fun pairing() {
                shown += "pairing"
            }

            override fun paired() {
                shown += "paired"
            }

            override fun withdraw() {
                shown += "withdraw"
            }

            override fun replied() {
                shown += "replied"
            }

            override fun available(): Boolean = notificationsShow

            override fun askAgain(problem: PairingProblem?) {
                shown += "askAgain($problem)"
            }
        }

    /** The pairing under the last [flow]. */
    private lateinit var core: Pairing

    /** The search under the last [flow]. */
    private lateinit var search: PairingSearch

    /** How often a pairing succeeded, as the app's start of the helper launches counts it. */
    private var pairedCalls = 0

    /** The problems kept for the next process, in order. */
    private val kept = mutableListOf<PairingProblem?>()

    private fun TestScope.flow(): PairingFlow {
        lateinit var pairing: Pairing
        val ports = { announced.map { PortChange.Announced(it) } }
        search =
            PairingSearch(ports, backgroundScope, config, { testScheduler.currentTime }) {
                pairing.searchEnded()
                notices.withdraw()
            }
        val note =
            object : PairingNote {
                override fun read(): PairingProblem? = null

                override fun write(problem: PairingProblem?) {
                    kept += problem
                }
            }
        pairing =
            Pairing(
                { port, code ->
                    paired += "$port ${code.digits}"
                    answer()
                },
                search,
                note,
                paired = { pairedCalls++ },
            )
        core = pairing
        return PairingFlow(pairing, notices, backgroundScope, BUDGET_MS)
    }

    /** [flow] started, with a port announced. */
    private suspend fun TestScope.started(): PairingFlow {
        val flow = flow()
        flow.start()
        runCurrent()
        announced.emit(40_001)
        runCurrent()
        shown.clear()
        return flow
    }

    @Test(timeout = TIMEOUT_MS)
    fun `going to pair asks for the code`() =
        runTest {
            flow().start()
            runCurrent()
            assertEquals(listOf("ask(null, false)"), shown)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a reply that is no code is asked for again, and nothing is paired`() =
        runTest {
            val flow = started()
            var done = 0
            flow.reply("48291") { done++ }
            runCurrent()
            assertEquals(listOf("replied", "ask(null, true)"), shown)
            assertEquals(emptyList<String>(), paired)
            assertEquals(1, done)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a code replaces the notification before it pairs, then says it paired`() =
        runTest {
            val flow = started()
            var done = 0
            flow.reply(" 482-913 ") { done++ }
            runCurrent()
            assertEquals(listOf("40001 482913"), paired)
            // The search ended with the pairing, which withdraws the asking notification first.
            assertEquals(listOf("replied", "pairing", "withdraw", "paired"), shown)
            assertEquals(1, done)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a code that does not pair asks again with why`() =
        runTest {
            val flow = started()
            answer = { PairingOutcome.WRONG_CODE }
            flow.reply("482913") {}
            runCurrent()
            assertEquals(listOf("replied", "pairing", "ask(WRONG_CODE, false)"), shown)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a cancelled reply asks for the code again without a problem`() =
        runTest {
            val flow = started()
            val submitting = CompletableDeferred<Job>()
            answer = {
                submitting.complete(currentCoroutineContext().job)
                awaitCancellation()
            }
            var done = 0
            flow.reply("482913") { done++ }
            runCurrent()
            assertEquals(listOf("replied", "pairing"), shown)
            assertTrue("the client started pairing", submitting.isCompleted)
            submitting.getCompleted().cancel()
            runCurrent()

            assertEquals(listOf("replied", "pairing", "ask(null, false)"), shown)
            assertEquals(PairingState(PairingStage.SEARCHING, null), core.state.value)
            assertEquals(listOf<PairingProblem?>(null), kept)
            assertEquals(1, done)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `every outcome of a reply shows two notices at most, the last one saying how it ended`() =
        runTest {
            val rows =
                PairingOutcome.entries.map { outcome ->
                    val flow = started()
                    answer = { outcome }
                    flow.reply("482913") {}
                    runCurrent()
                    val ending = problemOf(outcome)?.let { listOf("ask($it, false)") } ?: listOf("withdraw", "paired")
                    Triple(outcome.name, shown.toList(), listOf("replied", "pairing") + ending)
                }
            assertRows(rows)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `the receiver is let go after the budget, and the pairing goes on`() =
        runTest {
            val flow = started()
            val answered = CompletableDeferred<PairingOutcome>()
            answer = { answered.await() }
            var done = 0
            flow.reply("482913") { done++ }
            advanceTimeBy(BUDGET_MS - 1)
            runCurrent()
            assertEquals(0, done)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(1, done)
            assertEquals(listOf("replied", "pairing"), shown)
            answered.complete(PairingOutcome.PAIRED)
            runCurrent()
            assertEquals(listOf("replied", "pairing", "withdraw", "paired"), shown)
            assertEquals(1, done)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a code typed in the app pairs without the notification saying so`() =
        runTest {
            val flow = started()
            flow.submit(checkNotNull(PairingInput.code("482913")), port = 37_000)
            runCurrent()
            assertEquals(listOf("37000 482913"), paired)
            assertEquals("only the search's end withdraws it", listOf("withdraw"), shown)
        }

    /** Where it stands once a pairing paired: nothing under way, nothing searched, no problem kept. */
    private fun assertPairedOnce() {
        assertEquals(PairingState.IDLE, core.state.value)
        assertEquals("searching", false, search.searching)
        assertEquals(1, pairedCalls)
        assertEquals("problems kept", emptyList<PairingProblem>(), kept.filterNotNull())
    }

    @Test(timeout = TIMEOUT_MS)
    fun `a reply sent while a code typed in the app pairs is not paired once that paired`() =
        runTest {
            // Pairing the reply after the code typed in the app paired would search again, keep NO_SERVICE
            // and ask for a code once more.
            val flow = started()
            val answered = CompletableDeferred<PairingOutcome>()
            answer = { answered.await() }
            flow.submit(checkNotNull(PairingInput.code("482913")), port = null)
            runCurrent()
            flow.reply("482913") {}
            runCurrent()
            answered.complete(PairingOutcome.PAIRED)
            advanceTimeBy(WAIT_MS + 1)
            runCurrent()
            assertEquals(listOf("40001 482913"), paired)
            assertPairedOnce()
            // The reply posts nothing more: the search's end took the notification back.
            assertEquals(listOf("replied", "withdraw"), shown)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a code typed in the app while a reply pairs is not paired once that paired`() =
        runTest {
            val flow = started()
            val answered = CompletableDeferred<PairingOutcome>()
            answer = { answered.await() }
            flow.reply("482913") {}
            runCurrent()
            flow.submit(checkNotNull(PairingInput.code("482913")), port = null)
            runCurrent()
            answered.complete(PairingOutcome.PAIRED)
            advanceTimeBy(WAIT_MS + 1)
            runCurrent()
            assertEquals(listOf("40001 482913"), paired)
            assertPairedOnce()
            assertEquals(listOf("replied", "pairing", "withdraw", "paired"), shown)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a code sent while one that does not pair is under way is paired as usual`() =
        runTest {
            // The user tries again after a failure; only a pairing that paired ends the round.
            val flow = started()
            val answered = CompletableDeferred<PairingOutcome>()
            answer = { answered.await() }
            flow.reply("111111") {}
            runCurrent()
            flow.submit(checkNotNull(PairingInput.code("482913")), port = null)
            runCurrent()
            answer = { PairingOutcome.PAIRED }
            answered.complete(PairingOutcome.WRONG_CODE)
            runCurrent()
            assertEquals(listOf("40001 111111", "40001 482913"), paired)
            assertEquals(PairingState.IDLE, core.state.value)
            assertEquals(1, pairedCalls)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a code sent after a pairing paired is paired as usual`() =
        runTest {
            // Pairing again later is the user's own new round.
            val flow = started()
            flow.reply("111111") {}
            runCurrent()
            flow.start()
            runCurrent()
            announced.emit(40_002)
            runCurrent()
            flow.submit(checkNotNull(PairingInput.code("482913")), port = null)
            runCurrent()
            assertEquals(listOf("40001 111111", "40002 482913"), paired)
            assertEquals(2, pairedCalls)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `going to pair without the notification searches nothing and posts nothing`() =
        runTest {
            notificationsShow = false
            val flow = flow()
            flow.withoutNotifications()
            runCurrent()
            assertEquals(emptyList<String>(), shown)
            assertEquals(PairingState(PairingStage.IDLE, null, withoutNotifications = true), core.state.value)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `back while the notification still cannot show, nothing changes`() =
        runTest {
            notificationsShow = false
            val flow = flow()
            flow.withoutNotifications()
            flow.start()
            runCurrent()
            shown.clear()
            flow.touch()
            runCurrent()
            assertEquals(emptyList<String>(), shown)
            assertEquals(PairingState(PairingStage.SEARCHING, null, withoutNotifications = true), core.state.value)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `back once it can show, while a search runs, the notification asks again with the last problem`() =
        runTest {
            notificationsShow = false
            val flow = flow()
            flow.withoutNotifications()
            // "Open wireless debugging": the search runs, the code typed here does not pair.
            flow.start()
            runCurrent()
            announced.emit(40_001)
            answer = { PairingOutcome.WRONG_CODE }
            flow.submit(checkNotNull(PairingInput.code("482913")), port = null)
            runCurrent()
            shown.clear()
            notificationsShow = true
            flow.touch()
            runCurrent()
            assertEquals(listOf("askAgain(WRONG_CODE)"), shown)
            assertEquals(PairingState(PairingStage.SEARCHING, PairingProblem.WRONG_CODE), core.state.value)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `back while a code pairs, nothing is asked for`() =
        runTest {
            val flow = started()
            answer = { CompletableDeferred<PairingOutcome>().await() }
            flow.submit(checkNotNull(PairingInput.code("482913")), port = null)
            runCurrent()
            flow.touch()
            runCurrent()
            assertEquals(emptyList<String>(), shown)
            assertEquals(PairingStage.PAIRING, core.state.value.stage)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `back once it can show, with no search, the pairing goes as usual again and nothing is posted`() =
        runTest {
            notificationsShow = false
            val flow = flow()
            flow.withoutNotifications()
            runCurrent()
            notificationsShow = true
            flow.touch()
            runCurrent()
            assertEquals(emptyList<String>(), shown)
            assertEquals(PairingState.IDLE, core.state.value)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a search whose discovery ends as pair starts it is not shown as under way, and no code is asked for`() {
        val discoveryEnds = CompletableDeferred<Unit>()
        val tapped =
            pairTapped({ flow { discoveryEnds.await() } }) { _, search ->
                discoveryEnds.complete(Unit)
                waitFor("the search's end") { !search.searching }
            }
        assertEquals(listOf(PairingState.IDLE, listOf("withdraw"), 0), tapped)
    }

    @Test(timeout = TIMEOUT_MS)
    fun `a reply that pairs as pair starts the search leaves no search shown, and no code is asked for`() {
        val ports: () -> Flow<PortChange> = {
            flow {
                emit(PortChange.Announced(40_001))
                awaitCancellation()
            }
        }
        val tapped =
            pairTapped(ports) { tappedFlow, _ ->
                val over = CountDownLatch(1)
                tappedFlow.reply("482913") { over.countDown() }
                check(over.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "the reply was not over" }
            }
        assertEquals(listOf(PairingState.IDLE, listOf("replied", "pairing", "withdraw", "paired"), 1), tapped)
    }

    @Test(timeout = TIMEOUT_MS)
    fun `a search that ends as pair writes its stage ends after it, and takes back the code asked for`() {
        val tapped = pairTapped({ flow { awaitCancellation() } }, stopAsWritten = true)
        assertEquals(listOf(PairingState.IDLE, listOf("ask(null, false)", "withdraw"), 0), tapped)
    }

    /**
     * A flow on real threads, its search's discovery [ports]: Pair is tapped, and as the search
     * started and the stage is not written (as the last problem is forgotten), [meanwhile] runs and
     * returns once it is over; then Pair goes on. With [stopAsWritten], as Pair has read the search
     * for its stage and not written it, the search is stopped on another thread, waited for until
     * it ended or waits for a lock. Once all that is over: the state, the notices and how often it
     * paired.
     */
    private fun pairTapped(
        ports: () -> Flow<PortChange>,
        stopAsWritten: Boolean = false,
        meanwhile: (PairingFlow, PairingSearch) -> Unit = { _, _ -> },
    ): List<Any> {
        val threads = Executors.newFixedThreadPool(THREADS)
        val dispatcher = threads.asCoroutineDispatcher()
        val searches = CoroutineScope(SupervisorJob() + dispatcher)
        val flows = SupervisorJob()
        try {
            lateinit var flow: PairingFlow
            lateinit var pairing: Pairing
            val clock = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
            val search =
                PairingSearch(ports, searches, config, clock) {
                    pairing.searchEnded()
                    notices.withdraw()
                }
            val writes = AtomicInteger()
            val note =
                object : PairingNote {
                    override fun read(): PairingProblem? = null

                    override fun write(problem: PairingProblem?) {
                        if (writes.getAndIncrement() == 0) meanwhile(flow, search)
                    }
                }
            val stops = mutableListOf<Thread>()
            pairing =
                Pairing({ _, _ -> answer() }, search, note, paired = { pairedCalls++ }) {
                    if (stopAsWritten) stops += stopping(search)
                }
            flow = PairingFlow(pairing, notices, CoroutineScope(flows + dispatcher), BUDGET_MS)
            flow.start()
            val starting = flows.children.toList()
            runBlocking { withTimeout(TIMEOUT_MS) { starting.joinAll() } }
            stops.forEach { it.join(TIMEOUT_MS) }
            return listOf(pairing.state.value, shown.toList(), pairedCalls)
        } finally {
            searches.cancel()
            flows.cancel()
            threads.shutdown()
        }
    }

    /** A stop of [search] on another thread, once it ended or waits for a lock. */
    private fun stopping(search: PairingSearch): Thread {
        val stop = thread { search.stop() }
        waitFor("the stop's end or wait") { stop.state in setOf(Thread.State.BLOCKED, Thread.State.TERMINATED) }
        return stop
    }

    private fun waitFor(
        what: String,
        done: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS)
        while (!done()) {
            check(System.nanoTime() < deadline) { "$what did not come" }
            Thread.sleep(1)
        }
    }

    private companion object {
        const val THREADS = 4
        const val TIMEOUT_MS = 30_000L
        const val WINDOW_MS = 600_000L
        const val WAIT_MS = 5_000L
        const val BUDGET_MS = 8_000L
    }
}
