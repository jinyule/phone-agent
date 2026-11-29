package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.PairingOutcome
import dev.phoneagent.app.adb.PortChange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.coroutines.CoroutineContext

/**
 * [PairingFlow] with two codes sent at once, one replied to the notification and one typed in the
 * app, where the one sent last starts its work only after the first one paired: it was sent before
 * that pairing, so it is not paired, and it posts nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PairingRepliesTest {
    private val config = SetupConfig(pairingSearchMs = WINDOW_MS, pairingPortWaitMs = WAIT_MS)

    /** The notices in order, as `ask(problem, invalid)`, `pairing`, `paired`, `withdraw`, `replied`. */
    private val shown = mutableListOf<String>()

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

            override fun available(): Boolean = true

            override fun askAgain(problem: PairingProblem?) {
                shown += "askAgain($problem)"
            }
        }

    /** The work of the flow on [late]: it runs only when [runLate] runs it. */
    private val scheduled = ArrayDeque<Runnable>()

    private val late =
        CoroutineScope(
            SupervisorJob() +
                object : CoroutineDispatcher() {
                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        scheduled.addLast(block)
                    }
                },
        )

    /** Releases the first try, which pairs; any later one does not. */
    private val release = CompletableDeferred<Unit>()

    /** The codes tried, in order. */
    private val tried = mutableListOf<String>()

    private var pairedCalls = 0

    private lateinit var pairing: Pairing
    private lateinit var search: PairingSearch

    /** One flow on the test's scope and one on [late], over the same pairing. */
    private fun TestScope.flows(): Pair<PairingFlow, PairingFlow> {
        search =
            PairingSearch(
                {
                    flow {
                        emit(PortChange.Announced(PORT))
                        awaitCancellation()
                    }
                },
                backgroundScope,
                config,
                { testScheduler.currentTime },
            ) {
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
                { _, code ->
                    tried += code.digits
                    if (tried.size == 1) {
                        release.await()
                        PairingOutcome.PAIRED
                    } else {
                        PairingOutcome.UNREACHABLE
                    }
                },
                search,
                note,
                paired = { pairedCalls++ },
            )
        val now = PairingFlow(pairing, notices, backgroundScope, BUDGET_MS)
        return now to PairingFlow(pairing, notices, late, BUDGET_MS)
    }

    /** Runs what the flow on [late] has to do, as far as it goes without the test's scheduler. */
    private fun runLate() {
        repeat(LATE_STEPS) { scheduled.removeFirstOrNull()?.run() }
        assertEquals("work left on the late flow", 0, scheduled.size)
    }

    /** Lets the first try pair, then runs the late flow's work, with the test's in between. */
    private fun TestScope.firstPairsThenLateRuns() {
        release.complete(Unit)
        runCurrent()
        runLate()
        runCurrent()
        runLate()
    }

    /** Where it stands once the first code paired: tried alone, nothing searched, nothing under way. */
    private fun observed(): List<Any> = listOf(tried.toList(), pairedCalls, pairing.state.value, search.searching)

    @Test(timeout = TIMEOUT_MS)
    fun `a reply sent while a code typed in the app pairs, started after it paired, is not paired and posts nothing`() =
        runTest {
            val (app, replies) = flows()
            app.start()
            runCurrent()
            app.submit(checkNotNull(PairingInput.code("111222")), PORT)
            runCurrent()
            shown.clear()
            var done = 0
            replies.reply("333444") { done++ }
            firstPairsThenLateRuns()
            assertEquals(listOf(listOf("111222"), 1, PairingState.IDLE, false), observed())
            assertEquals("the search's end took the notification back", listOf("withdraw", "replied"), shown)
            assertEquals(1, done)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a code typed in the app while a reply pairs, started after it paired, is not paired`() =
        runTest {
            val (replies, app) = flows()
            replies.start()
            runCurrent()
            replies.reply("111222") {}
            runCurrent()
            app.submit(checkNotNull(PairingInput.code("333444")), PORT)
            firstPairsThenLateRuns()
            assertEquals(listOf(listOf("111222"), 1, PairingState.IDLE, false), observed())
            assertEquals(listOf("ask(null, false)", "replied", "pairing", "withdraw", "paired"), shown)
        }

    private companion object {
        const val PORT = 37_000
        const val LATE_STEPS = 10
        const val TIMEOUT_MS = 30_000L
        const val WINDOW_MS = 600_000L
        const val WAIT_MS = 5_000L
        const val BUDGET_MS = 8_000L
    }
}
