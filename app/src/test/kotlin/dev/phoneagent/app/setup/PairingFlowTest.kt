package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.PairingOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** [PairingFlow]: what the notification shows around a pairing, over fakes, in virtual time. */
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
    private val shown = mutableListOf<String>()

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

    private fun TestScope.flow(): PairingFlow {
        lateinit var pairing: Pairing
        val search =
            PairingSearch({ announced }, backgroundScope, config, { testScheduler.currentTime }) {
                pairing.searchEnded()
                notices.withdraw()
            }
        val note =
            object : PairingNote {
                override fun read(): PairingProblem? = null

                override fun write(problem: PairingProblem?) = Unit
            }
        pairing =
            Pairing(
                { port, code ->
                    paired += "$port ${code.digits}"
                    answer()
                },
                search,
                note,
                paired = {},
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

    private companion object {
        const val TIMEOUT_MS = 30_000L
        const val WINDOW_MS = 600_000L
        const val WAIT_MS = 5_000L
        const val BUDGET_MS = 8_000L
    }
}
